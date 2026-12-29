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
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A procedure written by an agent that reviews memory waits for a person: it is stored `provisional`,
 * names the active version it would replace, and replaces it only when a person approves it.
 */
class ProcedureReviewTest {

    private class Fixture : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-procedure-review-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), null, requireReview = true,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun doc(path: String) = runBlocking { MarkdownChunker.parse(engine.read(path)!!.text) }

        fun queued(): Set<String> = runBlocking {
            index.waitIdle()
            MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }.toSet()
        }

        override fun close() { index.close(); engine.close() }
    }

    private val reviewer = Author("reviewer", "reviewer@svod.local")
    private val V1 = "1. Run the unit tests\n2. Build the docker image\n3. Push the image to the registry"
    private val V2 = "1. Run the unit tests\n2. Build the docker image with cache\n3. Push the image to the registry\n4. Restart the api pods"

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    /** An approved v1 (written active on purpose) and a reviewed agent's v2 for the same subject. */
    private fun seed(fx: Fixture): Pair<String, String> = runBlocking {
        val first = fx.tools.remember(fx.write.copy(requireReview = false), V1, "procedure", "deploy-api", null, null, "active", null, null)
        assertEquals("active", str(first, "memoryStatus"))
        fx.index.waitIdle()
        val second = fx.tools.remember(fx.write, V2, "procedure", "deploy-api", null, null, null, null, null)
        assertEquals("written", str(second, "status"))
        assertEquals("provisional", str(second, "memoryStatus"))
        assertEquals("UPDATE", str(second, "classification"))
        assertEquals(str(first, "path"), str(second, "pendingSupersede"))
        assertNull(second.data["superseded"], "nothing is replaced before a person approves")
        str(first, "path")!! to str(second, "path")!!
    }

    @Test
    fun `a reviewed agent's new procedure version waits and leaves the active one live`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            assertEquals("provisional", fx.doc(v2).status)
            assertEquals(v1, fx.doc(v2).frontmatter["supersedes"])
            assertEquals("active", fx.doc(v1).status)
            assertNull(fx.doc(v1).supersededBy)
            assertEquals(setOf(v2), fx.queued())
        }
    }

    @Test
    fun `approving the new version activates it and revokes the old one in one commit by the reviewer`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            val v1Commits = runBlocking { fx.engine.history(v1).size }

            val outcome = runBlocking { MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written, outcome.toString())
            val written = outcome.outcome
            assertTrue(written is WriteOutcome.Success, written.toString())
            assertEquals("active", outcome.status)

            assertEquals("active", fx.doc(v2).status)
            assertEquals("revoked", fx.doc(v1).status)
            assertEquals(v2, fx.doc(v1).supersededBy)
            assertEquals(V1, fx.doc(v1).body.trim(), "the old steps are kept")

            val history = runBlocking { fx.engine.history(v1) }
            assertEquals(v1Commits + 1, history.size)
            assertEquals(written.commit, history.first().commit, "the same commit retires the old version")
            assertEquals("reviewer", history.first().authorName)
            assertEquals(emptySet(), fx.queued())
        }
    }

    private val V3 = "1. Run the unit tests\n2. Build the docker image with cache\n3. Push the image to the registry\n4. Restart the api pods\n5. Check the health endpoint"

    private fun activeFor(fx: Fixture, vararg paths: String) = paths.filter { fx.doc(it).status == "active" && fx.doc(it).supersededBy == null }

    @Test
    fun `a second pending version names the reviewed version and its approval leaves the other pending one alone`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            fx.index.waitIdle()
            val third = runBlocking { fx.tools.remember(fx.write, V3, "procedure", "deploy-api", null, null, null, null, null) }
            val v3 = str(third, "path")!!
            assertEquals("provisional", str(third, "memoryStatus"))
            assertEquals(v1, str(third, "pendingSupersede"), "a pending version names the reviewed one, not another pending one")
            assertEquals(setOf(v2, v3), fx.queued())

            val first = runBlocking { MemoryReview.apply(fx.engine, v3, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(first is MemoryReview.ReviewOutcome.Written && first.outcome is WriteOutcome.Success, first.toString())
            assertEquals(v3, fx.doc(v1).supersededBy)
            assertEquals("provisional", fx.doc(v2).status, "an unreviewed version is not retired by another's approval")
            assertNull(fx.doc(v2).supersededBy)
            assertEquals(listOf(v3), activeFor(fx, v1, v2, v3))
            assertEquals(setOf(v2), fx.queued())

            // v2's target is already retired: approving it only activates v2 and never touches v3.
            val v3Before = runBlocking { fx.engine.read(v3)!! }
            val second = runBlocking { MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(second is MemoryReview.ReviewOutcome.Written && second.outcome is WriteOutcome.Success, second.toString())
            assertEquals("active", fx.doc(v2).status)
            assertEquals(v3Before, runBlocking { fx.engine.read(v3) }, "an approved version is never retired by a stale approval")
        }
    }

    @Test
    fun `an approval reason is stored on the approved version only`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            val outcome = runBlocking {
                MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer, "adds the restart step")
            }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("adds the restart step", fx.doc(v2).frontmatter["review_reason"])
            assertEquals("revoked", fx.doc(v1).status)
            assertNull(fx.doc(v1).frontmatter["review_reason"])
        }
    }

    @Test
    fun `declining the new version leaves the old one active`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            val outcome = runBlocking { MemoryReview.apply(fx.engine, v2, MemoryReview.Action.DECLINE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("revoked", fx.doc(v2).status)
            assertEquals("active", fx.doc(v1).status)
            assertNull(fx.doc(v1).supersededBy)
        }
    }

    @Test
    fun `approving when the old version is already retired only activates the new one`() {
        Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            runBlocking {
                val old = fx.engine.read(v1)!!
                fx.engine.write(v1, old.text.replace("status: active", "status: revoked"), old.revision, reviewer)
            }
            val before = runBlocking { fx.engine.read(v1)!! }
            val outcome = runBlocking { MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer) }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written && outcome.outcome is WriteOutcome.Success, outcome.toString())
            assertEquals("active", fx.doc(v2).status)
            assertEquals(before, runBlocking { fx.engine.read(v1) }, "an already retired version is left alone")
        }
    }

    @Test
    fun `approval retires the old version after it moved while the new one waited`() = Fixture().use { fx ->
        val (v1, v2) = seed(fx)
        runBlocking {
            val moved = fx.engine.moveWithLinks(v1, "archive/deploy.md", fx.engine.read(v1)!!.revision, reviewer)
            assertTrue(moved.outcome is WriteOutcome.Success)
            assertEquals("archive/deploy.md", MemoryReview.list(fx.engine, fx.index.also { it.waitIdle() }, 10).first.single { it.path == v2 }.supersedes)
            MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer)
        }
        assertEquals("active", fx.doc(v2).status)
        assertEquals("revoked", fx.doc("archive/deploy.md").status)
        assertEquals(v2, fx.doc("archive/deploy.md").supersededBy)
    }

    @Test
    fun `approval retires the old version whatever form names it`() {
        for (form in listOf("\"[[%s]]\"", "[[%s]]", "%s")) Fixture().use { fx ->
            val (v1, v2) = seed(fx)
            runBlocking {
                val cur = fx.engine.read(v2)!!
                val text = cur.text.replace(Regex("supersedes: .*"), "supersedes: " + form.format(v1.removeSuffix(".md")))
                assertTrue(fx.engine.write(v2, text, cur.revision, reviewer) is WriteOutcome.Success)
                fx.index.waitIdle()
                assertEquals(v1, MemoryReview.list(fx.engine, fx.index, 10).first.single { it.path == v2 }.supersedes)
                MemoryReview.apply(fx.engine, v2, MemoryReview.Action.APPROVE, null, reviewer)
            }
            assertEquals("revoked", fx.doc(v1).status, form)
        }
    }

    @Test
    fun `the review item gives every contradicted note as a path`() = Fixture().use { fx ->
        runBlocking {
            for (n in listOf("m/a", "m/b")) fx.engine.write("$n.md", "---\ntype: fact\n---\n$n\n", null, reviewer)
            fx.engine.write("w.md", "---\ntype: fact\nstatus: provisional\ncontradicts: [\"[[m/a]]\", b, gone.md]\n---\nx\n", null, reviewer)
            fx.index.waitIdle()
            assertEquals("[m/a.md, m/b.md, gone.md]", MemoryReview.list(fx.engine, fx.index, 10).first.single { it.path == "w.md" }.contradicts)
        }
    }

    @Test
    fun `approval never retires a note by its file name alone`() {
        for (named in listOf("deploy", "deploy.md", "\"[[deploy]]\"", "wrong\\deploy.md", "wrong/deploy.md")) Fixture().use { fx ->
            runBlocking {
                fx.engine.write("other/deploy.md", "---\ntype: procedure\nstatus: active\n---\nother\n", null, reviewer)
                fx.engine.write("new.md", "---\ntype: procedure\nstatus: provisional\nsupersedes: $named\n---\nnew\n", null, reviewer)
                MemoryReview.apply(fx.engine, "new.md", MemoryReview.Action.APPROVE, null, reviewer)
            }
            assertEquals("active", fx.doc("new.md").status, named)
            assertEquals("active", fx.doc("other/deploy.md").status, named)
        }
    }

    @Test
    fun `approval that has to rebuild the frontmatter keeps a field that holds itself`() = Fixture().use { fx ->
        val text = runBlocking {
            fx.engine.write("self.md", "---\ntype: fact\nstatus: provisional\nneeds-review: [true]\nx: &a [keepme, *a]\n---\nbody\n", null, reviewer)
            MemoryReview.apply(fx.engine, "self.md", MemoryReview.Action.APPROVE, null, reviewer)
            fx.engine.read("self.md")!!.text
        }
        assertEquals("active", MarkdownChunker.parse(text).status)
        assertTrue("keepme" in text && "body" in text, text)
    }
}
