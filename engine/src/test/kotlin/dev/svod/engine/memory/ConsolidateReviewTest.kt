package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.mcp.AgentIdentity
import dev.svod.engine.mcp.AgentRegistry
import dev.svod.engine.mcp.AuditLog
import dev.svod.engine.mcp.RateLimiter
import dev.svod.engine.mcp.SvodTools
import dev.svod.engine.mcp.ToolResult
import dev.svod.engine.mcp.WRITE_AGENT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An agent may propose one merged memory in place of several repeats (`remember` with `consolidates`).
 * The proposal always waits for a person; approving it retires the listed notes in the same commit.
 */
class ConsolidateReviewTest {

    private class Fixture : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-consolidate-review-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        // Review is off: a consolidation must still wait for a person.
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), null, requireReview = false,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun doc(path: String) = runBlocking { MarkdownChunker.parse(engine.read(path)!!.text) }
        fun text(path: String) = runBlocking { engine.read(path)?.text }

        fun note(path: String, frontmatter: String, body: String) = runBlocking {
            val w = engine.write(path, "---\n$frontmatter\n---\n$body\n", engine.read(path)?.revision, reviewer)
            assertTrue(w is WriteOutcome.Success, w.toString())
            index.waitIdle()
        }

        fun files(): Set<String> = Files.walk(root).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".md") && !root.relativize(it).startsWith(".svod") }
                .map { root.relativize(it).toString().replace('\\', '/') }.toList().toSet()
        }

        override fun close() { index.close(); engine.close() }
    }

    private companion object {
        val reviewer = Author("reviewer", "reviewer@svod.local")
        const val A = "memory/fact/a.md"
        const val B = "memory/fact/b.md"
        const val C = "memory/fact/c.md"
        const val MERGED = "The billing API listens on port 8080 behind the internal gateway."
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private fun seed(fx: Fixture) {
        fx.note(A, "type: fact\nstatus: active\nsubject: billing-port", "The billing API listens on port 8080.")
        fx.note(B, "type: fact\nstatus: active\nsubject: billing-gateway", "Billing traffic goes through the internal gateway.")
    }

    private fun propose(fx: Fixture, consolidates: String, status: String? = null, content: String = MERGED): ToolResult = runBlocking {
        fx.tools.remember(fx.write, content, "fact", "billing", null, null, status, null, null, null, consolidates)
    }

    @Test
    fun `a consolidation is stored provisional with its sources listed and leaves them live`() {
        Fixture().use { fx ->
            seed(fx)
            val aBefore = fx.text(A)
            val bBefore = fx.text(B)
            val r = propose(fx, " $A, $B ,$A,", status = "active")
            assertTrue(!r.isError, r.data.toString())
            assertEquals("written", str(r, "status"))
            assertEquals("provisional", str(r, "memoryStatus"), "a caller's status never skips review")
            assertEquals(listOf(A, B), r.data["pendingConsolidate"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertNull(r.data["superseded"])
            val merged = str(r, "path")!!
            val d = fx.doc(merged)
            assertEquals("provisional", d.status)
            assertEquals(listOf(A, B), d.frontmatter["consolidates"])
            assertEquals(aBefore, fx.text(A))
            assertEquals(bBefore, fx.text(B))
            val queued = runBlocking { fx.index.waitIdle(); MemoryReview.list(fx.engine, fx.index, MemoryReview.MAX_LIMIT).first }
            assertEquals(listOf(A, B), queued.single { it.path == merged }.consolidates)
        }
    }

    @Test
    fun `approving a consolidation activates it and retires every source in one commit`() {
        Fixture().use { fx ->
            seed(fx)
            val merged = str(propose(fx, "$A,$B"), "path")!!
            val outcome = runBlocking { MemoryReview.apply(fx.engine, merged, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written, outcome.toString())
            val written = outcome.outcome
            assertTrue(written is WriteOutcome.Success, written.toString())
            assertEquals("active", fx.doc(merged).status)
            for (p in listOf(A, B)) {
                assertEquals("revoked", fx.doc(p).status)
                assertEquals(merged, fx.doc(p).supersededBy)
            }
            assertEquals("The billing API listens on port 8080.", fx.doc(A).body.trim(), "the old text is kept")
            val commits = runBlocking { listOf(merged, A, B).map { fx.engine.history(it).first() } }
            assertEquals(setOf(written.commit), commits.map { it.commit }.toSet(), "one commit for all three")
            assertTrue(commits.first().message.contains("consolidates 2"), commits.first().message)
            assertEquals("reviewer", commits.first().authorName)
        }
    }

    @Test
    fun `declining a consolidation revokes only the proposal`() {
        Fixture().use { fx ->
            seed(fx)
            val merged = str(propose(fx, "$A,$B"), "path")!!
            val aBefore = fx.text(A)
            val bBefore = fx.text(B)
            val outcome = runBlocking { MemoryReview.apply(fx.engine, merged, MemoryReview.Action.DECLINE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("revoked", fx.doc(merged).status)
            assertEquals(aBefore, fx.text(A))
            assertEquals(bBefore, fx.text(B))
        }
    }

    @Test
    fun `approval skips sources already retired or missing and still retires edited ones`() {
        Fixture().use { fx ->
            seed(fx)
            fx.note(C, "type: fact\nstatus: active", "The billing API runs in one region.")
            val d = "memory/fact/d.md"
            fx.note(d, "type: fact\nstatus: active", "Billing deploys on Tuesdays.")
            val merged = str(propose(fx, "$A,$B,$C,$d"), "path")!!

            fx.note(B, "type: fact\nstatus: revoked\nsubject: billing-gateway", "Billing traffic goes through the internal gateway.")
            fx.note(C, "type: fact\nstatus: active\nsuperseded_by: memory/fact/other.md", "The billing API runs in one region.")
            // A is edited after the proposal: approval reads it at its current revision.
            fx.note(A, "type: fact\nstatus: active\nsubject: billing-port", "The billing API listens on port 8080 (TCP).")
            runBlocking {
                val w = fx.engine.delete(d, fx.engine.read(d)!!.revision, reviewer)
                assertTrue(w is WriteOutcome.Success, w.toString())
            }
            val bBefore = fx.text(B)
            val cBefore = fx.text(C)

            val outcome = runBlocking { MemoryReview.apply(fx.engine, merged, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("active", fx.doc(merged).status)
            assertEquals("revoked", fx.doc(A).status)
            assertEquals(merged, fx.doc(A).supersededBy)
            assertEquals(bBefore, fx.text(B))
            assertEquals(cBefore, fx.text(C))
            assertNull(fx.text(d))
        }
    }

    @Test
    fun `approval never retires a page that is not a memory or a session spelled with a leading slash`() {
        Fixture().use { fx ->
            seed(fx)
            val page = "docs/readme.md"
            fx.note(page, "title: Readme", "Not a memory.")
            val session = "messy/sessions/s1.md"
            fx.note(session, "type: episode\nstatus: active", "A session.")
            val merged = "memory/fact/merged.md"
            fx.note(merged, "type: fact\nstatus: provisional\nconsolidates:\n- /$A\n- $page\n- /$session", MERGED)
            val pageBefore = fx.text(page)
            val sessionBefore = fx.text(session)

            val outcome = runBlocking { MemoryReview.apply(fx.engine, merged, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("revoked", fx.doc(A).status)
            assertEquals(merged, fx.doc(A).supersededBy)
            assertEquals(pageBefore, fx.text(page))
            assertEquals(sessionBefore, fx.text(session))
        }
    }

    @Test
    fun `invalid consolidations are refused and write nothing`() {
        Fixture().use { fx ->
            seed(fx)
            fx.note(C, "type: fact\nstatus: revoked", "An old note.")
            val superseded = "memory/fact/s.md"
            fx.note(superseded, "type: fact\nstatus: active\nsuperseded_by: $A", "A replaced note.")
            val session = "messy/sessions/s1.md"
            fx.note(session, "type: episode\nstatus: active", "A session.")
            val page = "docs/readme.md"
            fx.note(page, "title: Readme", "Not a memory.")
            val selfPath = "memory/fact/" + dev.svod.engine.index.sha256Hex("fact\n$MERGED").take(12) + ".md"
            fx.note(selfPath, "type: fact\nstatus: active", "Something else entirely at that path.")
            val many = (1..21).map { "memory/fact/m$it.md" }
            many.forEach { fx.note(it, "type: fact\nstatus: active", "Note $it.") }
            val before = fx.files().associateWith { fx.text(it) }

            val cases = listOf(
                "$A" to "bad_request",
                "$A, $A" to "bad_request",
                many.joinToString(",") to "bad_request",
                "$A,memory/fact/missing.md" to "not_found",
                "$A,$C" to "bad_request",
                "$A,$superseded" to "bad_request",
                "$A,$selfPath" to "bad_request",
                "$A,$session" to "bad_request",
                "$A,/$session" to "bad_request",
                "$A,/$A" to "bad_request",
                "$A,$page" to "bad_request",
                "$A,../$B" to "bad_request",
            )
            for ((list, expected) in cases) {
                val r = propose(fx, list)
                assertEquals(expected, r.status, "$list: ${r.data}")
            }
            val withSupersedes = runBlocking {
                fx.tools.remember(fx.write, MERGED, "fact", "billing", null, null, null, null, A, null, "$A,$B")
            }
            assertEquals("bad_request", withSupersedes.status, withSupersedes.data.toString())
            assertEquals(before, fx.files().associateWith { fx.text(it) })
        }
    }
}
