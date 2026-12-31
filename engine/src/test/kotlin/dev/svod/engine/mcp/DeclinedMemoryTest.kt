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
            into: String? = null, supersedes: String? = null, outcome: String? = null, files: List<String>? = null,
        ): ToolResult {
            val r = tools.remember(
                write, content, type, subject, null, null, null, into, supersedes, outcome = outcome, files = files,
            )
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

    /** Hand-scripted vectors; [failing] makes passage and query embedding throw once the notes are indexed. */
    private class ScriptedEmbedder(private val vectors: Map<String, FloatArray>) : Embedder {
        var failing = false
        override val model = "scripted-test"
        override val dim = 3
        private fun vector(text: String) = vectors[text.trim()] ?: floatArrayOf(0f, 0f, 1f)
        override fun embedPassages(texts: List<String>): List<FloatArray> {
            check(!failing) { "embedder is down" }
            return texts.map(::vector)
        }
        override fun embedQuery(text: String): FloatArray {
            check(!failing) { "embedder is down" }
            return vector(text)
        }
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
    fun `a memory that was active at once and then declined is not stored again`(): Unit = runBlocking {
        Fixture(requireReview = false).use { fx ->
            val written = fx.remember(base)
            assertEquals("active", str(written, "memoryStatus"), written.data.toString())
            val path = str(written, "path")!!
            fx.review(path, MemoryReview.Action.DECLINE)
            assertRefused(fx.remember(base), path)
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
    fun `cannot, contractions and other negations count as a changed negation`(): Unit = runBlocking {
        // 21 distinct words, so one swapped or added word still reaches the 0.90 overlap.
        val can = "Release managers can deploy hotfix builds from laptops during weekend maintenance windows " +
            "after checking dashboards alerts logs backups quotas and certificates"
        val corrections = listOf(
            can.replace(" can ", " cannot "),
            can.replace(" can ", " can't "),
            can.replace(" can ", " can’t "),
            can.replace(" can ", " cant "),
            can.replace(" can ", " can never "),
            can.replace("during", "but nothing during"),
        )
        for (text in corrections) {
            Fixture().use { fx ->
                fx.declined(can)
                assertWritten(fx.remember(text))
            }
        }
        // Removing the negation is a correction too.
        Fixture().use { fx ->
            fx.declined(can.replace(" can ", " cannot "))
            assertWritten(fx.remember(can))
        }
        // The same negation spelled another way is not.
        Fixture().use { fx ->
            val path = fx.declined(can.replace(" can ", " can't "))
            assertRefused(fx.remember(can.replace(" can ", " can not ")), path)
        }
    }

    @Test
    fun `short texts with a contraction or a second negation go through at a high cosine`(): Unit = runBlocking {
        val declined = "Agents do not push to main and they force push to forks."
        val second = "Agents do not push to main and they do not force push to forks."
        val plain = "We deploy on Fridays."
        val contracted = "We don't deploy on Fridays."
        val embedder = ScriptedEmbedder(mapOf(declined to same, second to close, plain to same, contracted to close))
        for ((old, new) in listOf(declined to second, plain to contracted)) {
            Fixture(embedder).use { fx ->
                fx.declined(old)
                assertWritten(fx.remember(new))
            }
        }
    }

    @Test
    fun `query operators in the text do not hide the declined memory`(): Unit = runBlocking {
        val tail = "release branches directly to the shared main repository during quarterly infrastructure freeze windows"
        for (text in listOf("Agents must NOT push $tail", "Agents may -force push $tail", "Agents should !push $tail")) {
            Fixture().use { fx ->
                val path = fx.declined(text)
                assertRefused(fx.remember("$text again"), path)
                assertRefused(fx.remember("$text!"), path)
                assertEquals(listOf(path), fx.notes())
            }
        }
    }

    @Test
    fun `a long text with a declared supersedes is checked too`(): Unit = runBlocking {
        // More words than one index query may hold; a declared supersedes skips the classification search.
        val long = (1..700).joinToString(" ") { "word$it" }
        val live = "memory/fact/live.md"
        Fixture().use { fx ->
            fx.put(live, "type: fact\nstatus: active", "The office opens early on Fridays.")
            assertWritten(fx.remember("$long unrelated", supersedes = live))
        }
        Fixture().use { fx ->
            val path = "memory/fact/declined.md"
            fx.put(path, "type: fact\nstatus: revoked\nreviewed_at: '2026-01-01T00:00:00Z'", long)
            fx.put(live, "type: fact\nstatus: active", "The office opens early on Fridays.")
            assertRefused(fx.remember("$long again", supersedes = live), path)
        }
    }

    @Test
    fun `a long text in a script without spaces between words is checked too`(): Unit = runBlocking {
        // The index makes one term of each of these characters, so 70 groups of 10 are 700 query terms.
        val long = (0 until 700).chunked(10).joinToString("，") { g -> g.joinToString("") { (0x4E00 + it).toChar().toString() } }
        val live = "memory/fact/live.md"
        Fixture().use { fx ->
            val path = "memory/fact/declined.md"
            fx.put(path, "type: fact\nstatus: revoked\nreviewed_at: '2026-01-01T00:00:00Z'", long)
            fx.put(live, "type: fact\nstatus: active", "The office opens early on Fridays.")
            assertRefused(fx.remember("$long。", supersedes = live), path)
            // An added number is a correction, so this one is stored rather than failing on the query size.
            assertWritten(fx.remember("$long 30", supersedes = live))
        }
    }

    @Test
    fun `declining the extra copy of a kept memory does not block an update of the kept one`(): Unit = runBlocking {
        val live = "memory/fact/live.md"
        val copy = "memory/fact/copy.md"
        for (status in listOf("active", "provisional")) {
            Fixture().use { fx ->
                fx.put(live, "type: fact\nstatus: $status", base)
                fx.put(copy, "type: fact\nstatus: provisional", base)
                fx.review(copy, MemoryReview.Action.DECLINE)
                val r = fx.remember(near, supersedes = live)
                // A waiting note was not kept by a person, so it does not lift the refusal.
                if (status == "active") assertWritten(r) else assertRefused(r, copy)
            }
        }
    }

    @Test
    fun `superseded notes with the same words do not crowd out the declined one`(): Unit = runBlocking {
        Fixture().use { fx ->
            val path = fx.declined(base)
            for (i in 1..25) {
                fx.put("memory/fact/old$i.md", "type: fact\nstatus: revoked\nsuperseded_by: memory/fact/x.md", near)
            }
            assertRefused(fx.remember(near), path)
        }
    }

    @Test
    fun `private spans are not sent to the embedder`(): Unit = runBlocking {
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        val embedder = object : Embedder {
            override val model = "recording-test"
            override val dim = 3
            override fun embedPassages(texts: List<String>) = texts.map { sent += it; floatArrayOf(1f, 0f, 0f) }
            override fun embedQuery(text: String): FloatArray { sent += text; return floatArrayOf(1f, 0f, 0f) }
        }
        val live = "memory/fact/live.md"
        Fixture(embedder).use { fx ->
            fx.put(
                "memory/fact/declined.md", "type: fact\nstatus: revoked\nreviewed_at: '2026-01-01T00:00:00Z'",
                "The archive key is kept by <private>storedneedle</private> in the office.",
            )
            fx.put(live, "type: fact\nstatus: active", "The office opens early on Fridays.")
            // A declared supersedes skips the classification search, so only the declined check could send these.
            assertWritten(fx.remember("The archive label is printed at the office.", supersedes = live))
            assertWritten(fx.remember("The archive shelf is near <private>incomingneedle</private> the door.", supersedes = live))
            assertTrue(sent.isNotEmpty())
            assertEquals(emptyList(), sent.filter { "needle" in it })
        }
    }

    @Test
    fun `swapped numbers are a correction`(): Unit = runBlocking {
        val corrections = listOf(
            "Staging runs 2 replicas and production runs 3 replicas" to "Staging runs 3 replicas and production runs 2 replicas",
            "The request timeout is 1.5 seconds" to "The request timeout is 5.1 seconds",
        )
        for ((old, new) in corrections) {
            Fixture().use { fx ->
                fx.declined(old)
                assertWritten(fx.remember(new))
            }
        }
    }

    @Test
    fun `another outcome or other files is another memory`(): Unit = runBlocking {
        val file = listOf("src/backup.sh")
        suspend fun Fixture.declinedAttempt(): String {
            val r = remember(base, "episode", outcome = "failed", files = file)
            return str(r, "path")!!.also { review(it, MemoryReview.Action.DECLINE) }
        }
        for (text in listOf(base, near)) {
            Fixture().use { fx ->
                fx.declinedAttempt()
                assertWritten(fx.remember(text, "episode", outcome = "succeeded", files = file))
            }
            Fixture().use { fx ->
                fx.declinedAttempt()
                assertWritten(fx.remember(text, "episode", outcome = "failed", files = listOf("src/restore.sh")))
            }
            Fixture().use { fx ->
                val path = fx.declinedAttempt()
                assertRefused(fx.remember(text, "episode", outcome = "failed", files = file), path)
                // Leaving the fields out does not get it back in, as with a subject.
                assertRefused(fx.remember(text, "episode"), path)
            }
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
