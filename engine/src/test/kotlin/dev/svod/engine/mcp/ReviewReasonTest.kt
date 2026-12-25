package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reviewer's reason comes back to an agent that reads the note or restates it exactly. */
class ReviewReasonTest {

    private class Fixture : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-review-reason-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(), null, requireReview = true,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun remember(content: String): ToolResult = runBlocking {
            index.waitIdle()
            tools.remember(agent, content, "fact", "infra", null, null, null, null, null)
        }

        fun review(path: String, action: MemoryReview.Action, reason: String?) = runBlocking {
            val r = MemoryReview.apply(engine, path, action, null, Author("Person", "person@example.test"), reason)
            assertTrue(r is MemoryReview.ReviewOutcome.Written && r.outcome is WriteOutcome.Success, "$r")
        }

        fun read(path: String): ToolResult = runBlocking { tools.read(agent, path) }

        fun write(path: String, text: String) = runBlocking {
            assertTrue(engine.write(path, text, null, Author("Person", "person@example.test")) is WriteOutcome.Success)
        }

        override fun close() { index.close(); engine.close(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    private fun ToolResult.str(k: String) = data[k]?.jsonPrimitive?.content
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    @Test
    fun `read returns the review of a declined note with a reason`() {
        Fixture().use { fx ->
            val path = fx.remember("The database is in us-east-1.").str("path")!!
            fx.review(path, MemoryReview.Action.DECLINE, "It moved to eu-west-1")

            val review = fx.read(path).data["review"]!!.jsonObject
            assertEquals("It moved to eu-west-1", review.str("reason"))
            assertEquals("Person", review.str("by"))
            assertTrue(review.str("at")!!.startsWith("20"), review.toString())
        }
    }

    @Test
    fun `read omits the review without a reason`() {
        Fixture().use { fx ->
            val path = fx.remember("The database is in us-east-1.").str("path")!!
            fx.review(path, MemoryReview.Action.DECLINE, null)
            assertNull(fx.read(path).data["review"])
        }
    }

    @Test
    fun `read omits the review without reviewed_at or when superseded`() {
        Fixture().use { fx ->
            fx.write("memory/fact/hand.md", "---\ntype: fact\nreview_reason: typed by hand\n---\nA.\n")
            fx.write(
                "memory/fact/old.md",
                "---\ntype: fact\nstatus: revoked\nreview_reason: looked right\nreviewed_at: '2026-01-01T00:00:00Z'\n" +
                    "superseded_by: memory/fact/hand.md\n---\nB.\n",
            )
            assertNull(fx.read("memory/fact/hand.md").data["review"])
            assertNull(fx.read("memory/fact/old.md").data["review"])
        }
    }

    @Test
    fun `a private tag in a reason does not hide the approved note from recall`() {
        Fixture().use { fx ->
            val path = fx.remember("The database is in us-east-1.").str("path")!!
            fx.review(path, MemoryReview.Action.APPROVE, "fine, but wrap phone numbers in <Private> or [<private>]")

            assertEquals(
                "fine, but wrap phone numbers in [Private] or [private]",
                fx.read(path).data["review"]!!.jsonObject.str("reason"),
            )
            val found = runBlocking { fx.tools.grep(fx.agent, "us-east-1", null, literal = true, ignoreCase = false, limit = 10) }
            assertTrue(found.data["hits"].toString().contains(path), found.data.toString())
        }
    }

    @Test
    fun `an exact restatement of declined content is deduped with the reason, not written to the audit log`() {
        Fixture().use { fx ->
            val content = "The database is in us-east-1."
            val path = fx.remember(content).str("path")!!
            fx.review(path, MemoryReview.Action.DECLINE, "zebra-reason")

            val again = fx.remember(content)
            assertEquals("deduped", again.str("status"), again.data.toString())
            assertEquals("revoked", again.str("memoryStatus"))
            assertEquals("zebra-reason", again.data["review"]!!.jsonObject.str("reason"))
            fx.read(path)
            assertTrue("zebra-reason" !in Files.readString(fx.auditPath))
        }
    }
}
