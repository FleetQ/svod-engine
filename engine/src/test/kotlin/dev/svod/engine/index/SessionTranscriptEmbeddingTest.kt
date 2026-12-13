package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Notes whose frontmatter `type` is in `embedder.skipTypes` (default: `session`, the captured
 * transcripts that search and recall never return) stay in the keyword index but cost no embedder
 * calls and must not show up as a permanent vector backlog.
 */
class SessionTranscriptEmbeddingTest {

    private val session = "messy/sessions/2026-12-10-demo-abcd1234.md"
    private val sessionBody = "---\ntype: session\n---\n# Transcript\nraw transcript words"
    private val normal = "notes/normal.md"
    private val normalBody = "# Normal\nordinary note words"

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
                fx.seed(session, sessionBody)
                fx.seed(normal, normalBody)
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
                fx.seed(session, sessionBody)
                idx.waitIdle()
                assertTrue(session in idx.indexedPaths(), "the session note reaches the keyword index")
                assertEquals(0, emb.passageCalls.get(), "no embedder call for a session transcript")

                fx.seed(normal, normalBody)
                idx.waitIdle()
                assertEquals(1, emb.passageCalls.get(), "a normal note is still embedded")
            }
        }
    }

    @Test
    fun `restart and forced re-embed leave session transcripts alone`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, sessionBody)
                fx.seed(normal, normalBody)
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

    @Test
    fun `the skipped types are configurable and matched by type, not by path`() {
        IndexFixture.create().use { fx ->
            val journal = "journal/2026-12-13.md"
            runBlocking {
                fx.seed(session, sessionBody)
                fx.seed(journal, "---\ntype: Journal\n---\n# Day\njournal words")
                fx.seed(normal, normalBody)
            }
            val emb = FakeEmbedder("fake-v1")
            fx.newIndex(emb, skipEmbedTypes = setOf("journal")).use { idx ->
                assertEquals(setOf(session, journal, normal), idx.indexedPaths(), "every note is keyword-indexed")
                assertNull(idx.noteVector(journal), "a skipped type is not embedded, whatever its case in the note")
                assertNotNull(idx.noteVector(session), "a session is embedded once `session` is not in the list")
                assertNotNull(idx.noteVector(normal))
                assertEquals(2, emb.passageCalls.get())
                assertEquals(0, idx.embeddingStatus().total - idx.embeddingStatus().done, "the skipped note is not backlog")
            }
        }
    }

    @Test
    fun `an empty list embeds every note and a later restart picks up previously skipped ones`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, sessionBody)
                fx.seed(normal, normalBody)
            }
            fx.newIndex(FakeEmbedder("fake-v1")).close()

            val second = FakeEmbedder("fake-v1")
            fx.newIndex(second, skipEmbedTypes = emptySet()).use { idx ->
                await { idx.noteVector(session) != null && idx.embeddingStatus().state == IndexService.EmbeddingState.IDLE }
                assertEquals(1, second.passageCalls.get(), "only the session note, skipped before, is embedded now")
                assertNotNull(idx.noteVector(normal))
            }
        }
    }

    @Test
    fun `skipped notes are left out of the paths the theme graph places`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, sessionBody)
                fx.seed(normal, normalBody)
            }
            fx.newIndex(FakeEmbedder("fake-v1")).use { idx ->
                assertEquals(setOf(session, normal), idx.indexedPaths())
                assertEquals(setOf(normal), idx.embeddablePaths(), "a skipped note never gets a vector, so the graph must not wait for one")
            }
        }
    }

    @Test
    fun `a type added to the list loses its stored vectors on a forced re-embed`() {
        IndexFixture.create().use { fx ->
            runBlocking {
                fx.seed(session, sessionBody)
                fx.seed(normal, normalBody)
            }
            fx.newIndex(FakeEmbedder("fake-v1"), skipEmbedTypes = emptySet()).use { idx ->
                assertNotNull(idx.noteVector(session), "embedded while `session` is not skipped")
            }

            val second = FakeEmbedder("fake-v1")
            fx.newIndex(second, skipEmbedTypes = setOf("session")).use { idx ->
                assertNotNull(idx.noteVector(session), "a restart alone keeps the stored vectors")
                idx.reembed()
                await { second.passageCalls.get() >= 1 && idx.embeddingStatus().state == IndexService.EmbeddingState.IDLE }
                assertNull(idx.noteVector(session), "the forced re-embed drops the skipped note's vectors")
                assertNotNull(idx.noteVector(normal))
                assertEquals(1, second.passageCalls.get(), "only the normal note is re-embedded")
            }
        }
    }
}
