package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.Embedder
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `remember` does not store again, restated or nearly so, a memory a person declined. */
class DeclinedMemoryTest {

    private class Fixture(embedder: Embedder = NoneEmbedder, requireReview: Boolean = true) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-declined-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), embedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index,
            AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), requireReview = requireReview,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        suspend fun remember(
            content: String, type: String = "fact", subject: String? = null,
            into: String? = null, supersedes: String? = null,
        ): ToolResult {
            val r = tools.remember(write, content, type, subject, null, null, null, into, supersedes)
            index.waitIdle()
            return r
        }

        suspend fun review(path: String, action: MemoryReview.Action) {
            val o = MemoryReview.apply(engine, path, action, null, write.author)
            assertTrue(o is MemoryReview.ReviewOutcome.Written, o.toString())
            index.waitIdle()
        }

        /** Remember [content] and have a person decline it; returns its path. */
        suspend fun declined(content: String, type: String = "fact", subject: String? = null): String {
            val path = remember(content, type, subject).data["path"]!!.jsonPrimitive.content
            review(path, MemoryReview.Action.DECLINE)
            return path
        }

        suspend fun put(path: String, frontmatter: String, body: String) {
            engine.write(path, "---\n$frontmatter\n---\n$body\n", null, write.author)
            index.waitIdle()
        }

        suspend fun notes() = engine.list().filter { it.startsWith("memory/") }

        override fun close() { index.close(); engine.close() }
    }

    /** Hand-scripted vectors; [failing] makes passage embedding throw once the notes are indexed. */
    private class ScriptedEmbedder(private val vectors: Map<String, FloatArray>) : Embedder {
        var failing = false
        override val model = "scripted-test"
        override val dim = 3
        private fun vector(text: String) = vectors[text.trim()] ?: floatArrayOf(0f, 0f, 1f)
        override fun embedPassages(texts: List<String>): List<FloatArray> {
            check(!failing) { "embedder is down" }
            return texts.map(::vector)
        }
        override fun embedQuery(text: String): FloatArray = vector(text)
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private val base = "The nightly backup job on the storage cluster writes its archive to the cold tier"
    private val near = "The nightly backup job on the storage cluster writes its encrypted archive to the cold tier"

    private val original = "Prod DB lives in us-east-1."
    private val paraphrase = "The production database is hosted in us-east-1."
    private val same = floatArrayOf(1f, 0f, 0f)
    private val close = floatArrayOf(0.99f, 0.141f, 0f)

    private fun assertRefused(r: ToolResult, declinedPath: String) {
        assertEquals("deduped", str(r, "status"), r.data.toString())
        assertEquals("true", str(r, "declined"), r.data.toString())
        assertEquals("revoked", str(r, "memoryStatus"))
        assertEquals("DUPLICATE", str(r, "classification"))
        assertEquals(declinedPath, str(r, "relatedNote"))
        assertTrue("declined this memory" in str(r, "message")!!, r.data.toString())
    }

    private fun assertWritten(r: ToolResult) {
        assertEquals("written", str(r, "status"), r.data.toString())
        assertNull(r.data["declined"])
    }

    @Test
    fun `a near-identical rewording of a declined memory is not written`(): Unit = runBlocking {
        for (requireReview in listOf(true, false)) {
            Fixture(requireReview = requireReview).use { fx ->
                val path = fx.declined(base)
                val r = fx.remember(near)
                assertRefused(r, path)
                assertEquals(path, str(r, "path"))
                assertEquals(listOf(path), fx.notes())
            }
        }
    }

    @Test
    fun `a paraphrase is refused at cosine 097 and written below it`(): Unit = runBlocking {
        val other = "Our main datastore sits in the Virginia region."
        val embedder = ScriptedEmbedder(
            mapOf(original to same, paraphrase to close, other to floatArrayOf(0.9f, 0.436f, 0f)),
        )
        Fixture(embedder).use { fx ->
            val path = fx.declined(original)
            assertRefused(fx.remember(paraphrase), path)
            assertWritten(fx.remember(other))
        }
    }

    @Test
    fun `a failing embedder falls back to word overlap`(): Unit = runBlocking {
        val embedder = ScriptedEmbedder(emptyMap())
        Fixture(embedder).use { fx ->
            val path = fx.declined(base)
            embedder.failing = true
            assertRefused(fx.remember(near), path)
            assertEquals(listOf(path), fx.notes())
        }
    }

    @Test
    fun `exact and case or punctuation restatements say the memory was declined`(): Unit = runBlocking {
        Fixture().use { fx ->
            val path = fx.declined(base)
            assertRefused(fx.remember(base), path)
            assertRefused(fx.remember("  ${base.uppercase()}!  "), path)
            assertEquals(listOf(path), fx.notes())
        }
    }

    @Test
    fun `a declared supersedes does not get a declined memory back in`(): Unit = runBlocking {
        Fixture().use { fx ->
            val path = fx.declined(base)
            fx.put("memory/fact/live.md", "type: fact\nstatus: active", "The office opens early on Fridays.")
            val before = fx.engine.read("memory/fact/live.md")!!.revision

            assertRefused(fx.remember(near, supersedes = "memory/fact/live.md"), path)
            assertEquals(before, fx.engine.read("memory/fact/live.md")!!.revision, "the live note is not revoked")
            assertEquals(2, fx.notes().size)
        }
    }

    @Test
    fun `a changed number, an added negation or another subject still goes through`(): Unit = runBlocking {
        val kept = "Backups are kept for 30 days."
        val number = "Backups are kept for 90 days."
        val negated = "Backups are not kept for 30 days."
        val reworded = "Backups are retained for 30 days."
        val embedder = ScriptedEmbedder(mapOf(kept to same, number to close, negated to close, reworded to close))
        // One fixture each: a written correction is live and would dedupe the next one.
        for ((text, subject) in listOf(number to "backups", negated to "backups", reworded to "archives")) {
            Fixture(embedder).use { fx ->
                fx.declined(kept, subject = "backups")
                assertWritten(fx.remember(text, subject = subject))
            }
        }
        // The control: with none of those differences the same vectors are refused.
        Fixture(embedder).use { fx ->
            val path = fx.declined(kept, subject = "backups")
            assertRefused(fx.remember(reworded, subject = "backups"), path)
        }
    }

    @Test
    fun `a revised procedure goes through, an exact restatement of a declined one does not`(): Unit = runBlocking {
        val v1 = "Run the unit tests, build the image, push the image to the registry and restart the api pods"
        val v2 = "Run the unit tests, build the image, push the image to the registry and then restart the api pods"
        Fixture().use { fx ->
            val path = fx.declined(v1, "procedure", "deploy-api")
            assertRefused(fx.remember(v1.uppercase(), "procedure", "deploy-api"), path)
            assertWritten(fx.remember(v2, "procedure", "deploy-api"))
        }
    }

    @Test
    fun `dropping or adding a subject does not get a declined memory back in`(): Unit = runBlocking {
        Fixture().use { fx ->
            val path = fx.declined(base, subject = "backups")
            assertRefused(fx.remember(near), path)
        }
        Fixture().use { fx ->
            val path = fx.declined(base)
            assertRefused(fx.remember(near, subject = "backups"), path)
        }
    }

    @Test
    fun `revoked notes that are not declines do not block`(): Unit = runBlocking {
        Fixture().use { fx ->
            fx.put(
                "memory/fact/replaced.md",
                "type: fact\nstatus: revoked\nreviewed_at: '2026-01-01T00:00:00Z'\nsuperseded_by: memory/fact/x.md", base,
            )
            assertWritten(fx.remember(near))
        }
        Fixture().use { fx ->
            fx.put("memory/fact/revoked.md", "type: fact\nstatus: revoked", base)
            assertWritten(fx.remember(near))
        }
        Fixture().use { fx ->
            val path = fx.declined(base)
            fx.review(path, MemoryReview.Action.REOPEN)
            val r = fx.remember(near)
            assertEquals("deduped", str(r, "status"), r.data.toString())
            assertEquals(path, str(r, "relatedNote"))
            assertNull(r.data["declined"])
        }
    }

    @Test
    fun `a duplicate of a live memory is reported as such even when a declined one is close`(): Unit = runBlocking {
        Fixture().use { fx ->
            fx.declined(base)
            fx.put("memory/fact/live.md", "type: fact\nstatus: active", near)

            val r = fx.remember("$near.")
            assertEquals("deduped", str(r, "status"), r.data.toString())
            assertEquals("memory/fact/live.md", str(r, "relatedNote"))
            assertNull(r.data["declined"])
            assertEquals("active", MarkdownChunker.parse(fx.engine.read("memory/fact/live.md")!!.text).status)
        }
    }
}
