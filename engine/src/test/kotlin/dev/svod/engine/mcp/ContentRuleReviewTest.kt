package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.security.ContentRuleScanner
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `contentRules`: an operator's regex rules on an agent's write/edit/remember. `reject` refuses the
 * write, `review` stores it `provisional` in the Memory review queue; results name rule and line only.
 */
class ContentRuleReviewTest {

    private class Fixture(rules: List<SvodConfig.ContentRuleSettings> = RULES) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-content-rules-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(),
            requireReview = false, contentRuleScanner = ContentRuleScanner.from(rules),
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun read(path: String): String? = runBlocking { engine.read(path)?.text }
        fun text(path: String): String = read(path)!!
        fun status(path: String): String? = MarkdownChunker.parse(text(path)).status
        fun queued(): Set<String> = runBlocking {
            index.waitIdle()
            MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }.toSet()
        }
        fun audit(): String = if (Files.exists(auditPath)) Files.readString(auditPath) else ""

        override fun close() { index.close(); engine.close() }
    }

    private companion object {
        val RULES = listOf(
            SvodConfig.ContentRuleSettings("codename", "(?i)project\\s+falcon", "reject"),
            SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "review"),
            SvodConfig.ContentRuleSettings("acme-only", "ACME-SECRET-PLAN", "reject", listOf("customers/")),
        )
        const val CODENAME = "Project Falcon"
        const val CUSTOMER = "CUST-4711"
    }

    private fun list(r: ToolResult, key: String): List<String> =
        r.data[key]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()

    private fun assertNoValues(where: String, vararg values: String) {
        values.forEach { v -> assertFalse(v.lowercase() in where.lowercase(), "a matched value leaked: $where") }
    }

    @Test
    fun `a reject rule refuses a write and nothing is created`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/plan.md", "# Plan\nStart $CODENAME.\n", null) }
            assertEquals("blocked", r.status)
            assertTrue(r.isError)
            assertEquals(listOf("codename (line 2)"), list(r, "findings"))
            assertEquals("write refused: content rule(s) matched", r.data["message"]?.jsonPrimitive?.content)
            assertNoValues(r.data.toString(), CODENAME)
            assertNull(fx.read("notes/plan.md"))
            assertTrue("content rules: codename" in fx.audit(), fx.audit())
            assertNoValues(fx.audit(), CODENAME)
        }
    }

    @Test
    fun `a reject rule refuses an edit and the note is unchanged`() {
        Fixture().use { fx ->
            val w = runBlocking { fx.engine.write("notes/plan.md", "Status: draft\n", null, Author("Person", "p@x")) }
            assertTrue(w is WriteOutcome.Success)
            val r = runBlocking { fx.tools.edit(fx.agent, "notes/plan.md", "draft", "draft for $CODENAME", false, null) }
            assertEquals("blocked", r.status)
            assertEquals(listOf("codename (line 1)"), list(r, "findings"))
            assertNoValues(r.data.toString(), CODENAME)
            assertEquals("Status: draft\n", fx.text("notes/plan.md"))
            assertTrue("content rules: codename" in fx.audit(), fx.audit())
        }
    }

    @Test
    fun `a reject rule refuses remember and checks subject and source`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.remember(fx.agent, "Kickoff is $CODENAME", "fact", null, null, null, null, null, null) }
            assertEquals("blocked", r.status)
            assertEquals(listOf("codename (line 1)"), list(r, "findings"))
            assertNoValues(r.data.toString(), CODENAME)
            assertTrue(fx.engine.let { runBlocking { it.list() } }.none { it.startsWith("memory/") })
            assertTrue("content rules: codename" in fx.audit(), fx.audit())

            val bySubject = runBlocking { fx.tools.remember(fx.agent, "Kickoff is Monday", "fact", CODENAME, null, null, null, null, null) }
            assertEquals("blocked", bySubject.status)
            assertEquals(listOf("codename (line 2)"), list(bySubject, "findings"))
        }
    }

    @Test
    fun `a review rule stores a write provisional and queues it`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/ticket.md", "# Ticket\nFor $CUSTOMER.\n", null) }
            assertEquals("ok", r.status)
            assertEquals(listOf("customer-ref (line 2)"), list(r, "contentRules"))
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            assertNoValues(r.data.toString(), CUSTOMER)
            assertEquals("provisional", fx.status("notes/ticket.md"))
            assertEquals(setOf("notes/ticket.md"), fx.queued())
            assertTrue("content rules: customer-ref" in fx.audit(), fx.audit())
            assertNoValues(fx.audit(), CUSTOMER)
        }
    }

    @Test
    fun `a review rule makes an edit provisional`() {
        Fixture().use { fx ->
            runBlocking { fx.engine.write("notes/ticket.md", "Owner: team\n", null, Author("Person", "p@x")) }
            val r = runBlocking { fx.tools.edit(fx.agent, "notes/ticket.md", "team", "team, $CUSTOMER", false, null) }
            assertEquals("ok", r.status)
            assertEquals(listOf("customer-ref (line 1)"), list(r, "contentRules"))
            assertEquals("provisional", fx.status("notes/ticket.md"))
        }
    }

    @Test
    fun `a review rule forces remember provisional whatever status was asked`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.remember(fx.agent, "Escalations go via $CUSTOMER", "preference", null, null, null, "active", null, null) }
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            assertEquals(listOf("customer-ref (line 1)"), list(r, "contentRules"))
            assertNoValues(r.data.toString(), CUSTOMER)
            val path = r.data["path"]!!.jsonPrimitive.content
            assertEquals("provisional", fx.status(path))
            assertEquals(setOf(path), fx.queued())
            assertTrue("content rules: customer-ref" in fx.audit(), fx.audit())
        }
    }

    @Test
    fun `a held remember does not revoke the active fact it supersedes`() {
        Fixture().use { fx ->
            val old = runBlocking { fx.tools.remember(fx.agent, "Escalations go via chat", "fact", null, null, null, null, null, null) }
            val oldPath = old.data["path"]!!.jsonPrimitive.content
            val before = fx.text(oldPath)
            val r = runBlocking {
                fx.tools.remember(fx.agent, "Escalations go via $CUSTOMER", "fact", null, null, null, null, null, oldPath)
            }
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content, r.data.toString())
            assertEquals(oldPath, r.data["pendingSupersede"]?.jsonPrimitive?.content, r.data.toString())
            assertNull(r.data["superseded"])
            assertEquals(before, fx.text(oldPath))
        }
    }

    @Test
    fun `only matches a call adds count`() {
        Fixture().use { fx ->
            runBlocking { fx.engine.write("notes/old.md", "About $CODENAME and $CUSTOMER\nStatus: draft\n", null, Author("Person", "p@x")) }
            val r = runBlocking { fx.tools.edit(fx.agent, "notes/old.md", "draft", "final", false, null) }
            assertEquals("ok", r.status)
            assertNull(r.data["contentRules"])
            assertNull(fx.status("notes/old.md"))
            assertTrue("Status: final" in fx.text("notes/old.md"))
        }
    }

    @Test
    fun `a rule with paths applies only under them`() {
        Fixture().use { fx ->
            val elsewhere = runBlocking { fx.tools.write(fx.agent, "notes/a.md", "ACME-SECRET-PLAN\n", null) }
            assertEquals("ok", elsewhere.status)
            val inside = runBlocking { fx.tools.write(fx.agent, "customers/acme.md", "ACME-SECRET-PLAN\n", null) }
            assertEquals("blocked", inside.status)
            assertEquals(listOf("acme-only (line 1)"), list(inside, "findings"))
            assertNull(fx.read("customers/acme.md"))
        }
    }

    @Test
    fun `a path rule cannot be bypassed with backslashes`() {
        Fixture().use { fx ->
            val w = runBlocking { fx.tools.write(fx.agent, "customers\\acme.md", "ACME-SECRET-PLAN\n", null) }
            assertEquals("blocked", w.status)
            assertEquals(listOf("acme-only (line 1)"), list(w, "findings"))
            assertNull(fx.read("customers/acme.md"))

            runBlocking { fx.engine.write("customers/beta.md", "Status: draft\n", null, Author("Person", "p@x")) }
            val e = runBlocking { fx.tools.edit(fx.agent, "customers\\beta.md", "draft", "ACME-SECRET-PLAN", false, null) }
            assertEquals("blocked", e.status)
            assertEquals("Status: draft\n", fx.text("customers/beta.md"))

            val r = runBlocking { fx.tools.remember(fx.agent, "Next: ACME-SECRET-PLAN", "fact", null, null, null, null, "customers\\x", null) }
            assertEquals("blocked", r.status)
            assertTrue(runBlocking { fx.engine.list() }.none { it.startsWith("customers/x/") })
        }
    }

    @Test
    fun `no rules - writes are stored as written`() {
        Fixture(rules = emptyList()).use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/plan.md", "$CODENAME $CUSTOMER\n", null) }
            assertEquals("ok", r.status)
            assertNull(r.data["contentRules"])
            assertEquals("$CODENAME $CUSTOMER\n", fx.text("notes/plan.md"))
        }
    }
}
