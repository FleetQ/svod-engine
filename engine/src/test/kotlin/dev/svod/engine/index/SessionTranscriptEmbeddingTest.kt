package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Captured session transcripts (`messy/sessions/`) are excluded from every search, so their vectors
 * are never read. They stay in the keyword index but must cost no embedder calls and must not show
 * up as a permanent vector backlog.
 */
class SessionTranscriptEmbeddingTest {

    private val session = "messy/sessions/2026-12-10-demo-abcd1234.md"
    private val normal = "notes/normal.md"

    private fun await(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(10)
        }
        error("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun `a session transcript is keyword-indexed with no embedding while a normal note is embedded`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, "# Transcript\nraw transcript words")
                fx.seed(normal, "# Normal\nordinary note words")
            }
            val emb = FakeEmbedder("fake-v1")
            fx.newIndex(emb).use { idx ->
                assertEquals(setOf(session, normal), idx.indexedPaths(), "both notes are indexed")
                assertEquals(1, emb.passageCalls.get(), "only the normal note's chunk is embedded")
                assertNull(idx.noteVector(session), "the session note has no vector")
                assertNotNull(idx.noteVector(normal), "the normal note has a vector")
                assertEquals(0, idx.embeddingStatus().total - idx.embeddingStatus().done, "no embedding backlog is left")
            }
        }
    }

    @Test
    fun `a session transcript committed later is indexed without an embedding call`() = runBlocking {
        IndexFixture.create().use { fx ->
            val emb = FakeEmbedder("fake-v1")
            fx.newIndex(emb).use { idx ->
                fx.engine.onCommit { idx.onCommit(it) }
                fx.seed(session, "# Transcript\nraw transcript words")
                idx.waitIdle()
                assertTrue(session in idx.indexedPaths(), "the session note reaches the keyword index")
                assertEquals(0, emb.passageCalls.get(), "no embedder call for a session transcript")

                fx.seed(normal, "# Normal\nordinary note words")
                idx.waitIdle()
                assertEquals(1, emb.passageCalls.get(), "a normal note is still embedded")
            }
        }
    }

    @Test
    fun `restart and forced re-embed leave session transcripts alone`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, "# Transcript\nraw transcript words")
                fx.seed(normal, "# Normal\nordinary note words")
            }
            fx.newIndex(FakeEmbedder("fake-v1")).close()

            // Same model and dim: nothing to resume, and the session path is not reported as backlog.
            val second = FakeEmbedder("fake-v1")
            fx.newIndex(second).use { idx ->
                assertEquals(0, second.passageCalls.get(), "restart embeds nothing")
                assertEquals(IndexService.EmbeddingState.IDLE, idx.embeddingStatus().state)

                idx.reembed()
                await { second.passageCalls.get() >= 1 && idx.embeddingStatus().state == IndexService.EmbeddingState.IDLE }
                assertEquals(1, second.passageCalls.get(), "a forced re-embed covers the normal note only")
                assertNull(idx.noteVector(session))
            }
        }
    }
}
