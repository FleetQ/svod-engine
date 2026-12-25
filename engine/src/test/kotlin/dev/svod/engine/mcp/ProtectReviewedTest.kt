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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `memory.protectReviewed`: an agent's write, edit, delete, move, promote or remember cannot change,
 * remove or retire a note a person approved or declined.
 */
class ProtectReviewedTest {

    private class Fixture(protect: Boolean = true) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-protect-reviewed-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(),
            requireReview = false, protectReviewed = protect,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        /** A note a person writes, then (unless [action] is null) reviews. */
        fun seed(
            path: String,
            action: MemoryReview.Action? = MemoryReview.Action.APPROVE,
            text: String = "---\ntype: fact\nstatus: provisional\n---\nThe database is in us-east-1.\n",
        ): String = runBlocking {
            assertTrue(engine.write(path, text, null, PERSON) is WriteOutcome.Success)
            if (action != null) review(path, action)
            revision(path)
        }

        fun review(path: String, action: MemoryReview.Action) = runBlocking {
            val r = MemoryReview.apply(engine, path, action, null, PERSON)
            assertTrue(r is MemoryReview.ReviewOutcome.Written && r.outcome is WriteOutcome.Success, "$r")
        }

        fun revision(path: String): String = runBlocking { engine.read(path)!!.revision }
        fun read(path: String): String? = runBlocking { engine.read(path)?.text }
        fun text(path: String): String = read(path)!!
        fun status(path: String): String? = MarkdownChunker.parse(text(path)).status
        fun head(): String? = runBlocking { engine.head() }
        fun paths(): List<String> = runBlocking { engine.list() }
        fun audit(): String = if (Files.exists(auditPath)) Files.readString(auditPath) else ""

        fun remember(content: String, type: String = "fact", status: String? = null, supersedes: String? = null): ToolResult =
            runBlocking {
                index.waitIdle()
                tools.remember(agent, content, type, "infra", null, null, status, null, supersedes)
            }

        override fun close() { index.close(); engine.close(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    private companion object {
        val PERSON = Author("Person", "person@example.test")
        const val NOTE = "memory/fact/db.md"
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private fun assertDenied(r: ToolResult) {
        assertEquals("denied", r.status, r.data.toString())
        assertTrue(r.isError)
    }

    @Test
    fun `setting off - an agent can still change an approved note`() {
        Fixture(protect = false).use { fx ->
            val rev = fx.seed(NOTE)
            runBlocking {
                assertEquals("ok", fx.tools.write(fx.agent, NOTE, fx.text(NOTE) + "more\n", rev).status)
                assertEquals("ok", fx.tools.edit(fx.agent, NOTE, "us-east-1", "eu-west-1", false, fx.revision(NOTE)).status)
                assertEquals("ok", fx.tools.move(fx.agent, NOTE, "memory/fact/moved.md", fx.revision(NOTE)).status)
                assertEquals("ok", fx.tools.delete(fx.agent, "memory/fact/moved.md", fx.revision("memory/fact/moved.md")).status)
            }
        }
    }

    @Test
    fun `write edit delete and move of an approved note are denied and audited`() {
        Fixture().use { fx ->
            val rev = fx.seed(NOTE)
            val before = fx.text(NOTE)
            val head = fx.head()
            val results = runBlocking {
                listOf(
                    fx.tools.write(fx.agent, NOTE, "replaced\n", rev),
                    fx.tools.edit(fx.agent, NOTE, "us-east-1", "eu-west-1", false, rev),
                    fx.tools.delete(fx.agent, NOTE, rev),
                    fx.tools.move(fx.agent, NOTE, "memory/fact/moved.md", rev),
                )
            }
            results.forEach(::assertDenied)
            results.forEach { assertFalse("us-east-1" in it.data.toString(), "note text leaked: ${it.data}") }
            assertEquals(before, fx.text(NOTE))
            assertNull(fx.read("memory/fact/moved.md"))
            assertEquals(head, fx.head())
            val denied = fx.audit().lines().filter { "\"denied\"" in it && "reviewed note" in it }
            assertEquals(4, denied.size, fx.audit())
        }
    }

    @Test
    fun `the review marks cannot be removed and the path cannot be respelled`() {
        Fixture().use { fx ->
            val rev = fx.seed(NOTE)
            val before = fx.text(NOTE)
            val reviewedAt = before.lines().first { it.startsWith("reviewed_at:") }
            runBlocking {
                assertDenied(fx.tools.edit(fx.agent, NOTE, "$reviewedAt\n", "", false, rev))
                assertDenied(fx.tools.edit(fx.agent, NOTE, "status: active", "status: provisional", false, rev))
                assertDenied(fx.tools.write(fx.agent, "/$NOTE", "replaced\n", rev))
                assertDenied(fx.tools.write(fx.agent, NOTE.replace('/', '\\'), "replaced\n", rev))
            }
            assertEquals(before, fx.text(NOTE))
        }
    }

    @Test
    fun `a declined note stays declined while unreviewed and reopened notes stay writable`() {
        Fixture().use { fx ->
            val declined = fx.seed("memory/fact/no.md", MemoryReview.Action.DECLINE)
            runBlocking {
                assertDenied(fx.tools.edit(fx.agent, "memory/fact/no.md", "status: revoked", "status: active", false, declined))
            }
            assertEquals("revoked", fx.status("memory/fact/no.md"))

            fx.seed("memory/fact/reopened.md")
            fx.review("memory/fact/reopened.md", MemoryReview.Action.REOPEN)
            val never = fx.seed("memory/fact/never.md", action = null)
            runBlocking {
                val reopened = fx.revision("memory/fact/reopened.md")
                assertEquals("ok", fx.tools.write(fx.agent, "memory/fact/reopened.md", "new text\n", reopened).status)
                assertEquals("ok", fx.tools.write(fx.agent, "memory/fact/never.md", "new text\n", never).status)
                assertEquals("ok", fx.tools.write(fx.agent, "memory/fact/brand-new.md", "new text\n", null).status)
            }
        }
    }

    @Test
    fun `remember cannot supersede an approved fact but a provisional procedure can name its predecessor`() {
        Fixture().use { fx ->
            val fact = str(fx.remember("The database is in us-east-1."), "path")!!
            fx.review(fact, MemoryReview.Action.APPROVE)
            val head = fx.head()
            val paths = fx.paths()
            assertDenied(fx.remember("The database is in eu-west-1.", supersedes = fact))
            assertEquals("active", fx.status(fact))
            assertEquals(paths, fx.paths())
            assertEquals(head, fx.head())

            val old = str(fx.remember("1. Build\n2. Ship", "procedure"), "path")!!
            fx.review(old, MemoryReview.Action.APPROVE)
            val before = fx.text(old)
            val next = fx.remember("1. Build\n2. Test\n3. Ship", "procedure", status = "provisional", supersedes = old)
            assertEquals("ok", next.status, next.data.toString())
            assertEquals(old, str(next, "pendingSupersede"))
            assertEquals(before, fx.text(old))
        }
    }

    @Test
    fun `remember cannot overwrite a reviewed note at its target path but an exact restatement dedupes`() {
        Fixture().use { fx ->
            val content = "The database is in us-east-1."
            val path = str(fx.remember(content), "path")!!
            fx.review(path, MemoryReview.Action.APPROVE)
            assertEquals("deduped", str(fx.remember(content), "status"))

            runBlocking {
                val changed = fx.text(path).replace("us-east-1", "ap-south-1")
                assertTrue(fx.engine.write(path, changed, fx.revision(path), PERSON) is WriteOutcome.Success)
            }
            val before = fx.text(path)
            assertDenied(fx.remember(content))
            assertEquals(before, fx.text(path))
        }
    }

    @Test
    fun `promote and a cross-vault move of a reviewed note are denied`() {
        Fixture().use { fx ->
            Fixture().use { other ->
                val messy = fx.seed("messy/db.md")
                val rev = fx.seed(NOTE)
                val head = fx.head()
                val otherPaths = other.paths()
                runBlocking {
                    assertDenied(fx.tools.promote(fx.agent, "messy/db.md", "notes/db.md", messy))
                    assertDenied(fx.tools.moveToVault(fx.agent, NOTE, NOTE, rev, "personal", other.tools, "work"))
                    val invalid = fx.tools.promote(fx.agent, "notes/none.md", "notes/db.md", null)
                    assertEquals("bad_request", invalid.status)
                }
                assertEquals(head, fx.head())
                assertEquals(otherPaths, other.paths())
                assertNull(other.read(NOTE))
            }
        }
    }

    @Test
    fun `a person can still write and review an approved note`() {
        Fixture().use { fx ->
            val rev = fx.seed(NOTE)
            runBlocking {
                assertTrue(fx.engine.write(NOTE, fx.text(NOTE) + "by hand\n", rev, PERSON) is WriteOutcome.Success)
            }
            fx.review(NOTE, MemoryReview.Action.DECLINE)
            assertEquals("revoked", fx.status(NOTE))
            fx.review(NOTE, MemoryReview.Action.REOPEN)
            assertEquals("provisional", fx.status(NOTE))
        }
    }

    @Test
    fun `moving a linked unreviewed note rewrites only the link in an approved note`() {
        Fixture().use { fx ->
            val target = fx.seed("notes/target.md", action = null, text = "target\n")
            fx.seed(NOTE, text = "---\ntype: fact\nstatus: provisional\n---\nSee [[target]].\n")
            val before = fx.text(NOTE)
            val r = runBlocking { fx.tools.move(fx.agent, "notes/target.md", "notes/renamed.md", target) }
            assertEquals("ok", r.status, r.data.toString())
            assertEquals(before.replace("[[target]]", "[[renamed]]"), fx.text(NOTE))
        }
    }

    @Test
    fun `a reviewed note whose frontmatter stops parsing stays protected`() {
        Fixture().use { fx ->
            val target = fx.seed("notes/target.md", action = null, text = "target\n")
            fx.seed(NOTE, text = "---\ntype: fact\nstatus: provisional\nsource: \"[[target]]\"\n---\nBody.\n")
            // The rewritten link puts a bare quote inside the quoted value, so the YAML is invalid.
            runBlocking { assertEquals("ok", fx.tools.move(fx.agent, "notes/target.md", "notes/a\"b.md", target).status) }
            assertTrue(MarkdownChunker.parse(fx.text(NOTE)).frontmatter.isEmpty(), fx.text(NOTE))
            runBlocking { assertDenied(fx.tools.delete(fx.agent, NOTE, fx.revision(NOTE))) }
        }
    }

    @Test
    fun `a line break in a move target cannot rewrite the status of a reviewed note`() {
        Fixture().use { fx ->
            Fixture().use { other ->
                val target = fx.seed("notes/target.md", action = null, text = "target\n")
                fx.seed(NOTE, text = "---\ntype: fact\nstatus: provisional\nsource: \"[[target]]\"\n---\nBody.\n")
                val before = fx.text(NOTE)
                runBlocking {
                    for (br in listOf("\n", "\r", "\u0085", "\u2028")) {
                        val to = "notes/x\"${br}status: provisional${br}z: \"y.md"
                        assertEquals("bad_request", fx.tools.move(fx.agent, "notes/target.md", to, target).status)
                        assertEquals("bad_request", fx.tools.moveToVault(fx.agent, "notes/target.md", to, target, "personal", other.tools, "work").status)
                    }
                    assertEquals(before, fx.text(NOTE))
                    assertDenied(fx.tools.delete(fx.agent, NOTE, fx.revision(NOTE)))
                }
            }
        }
    }

    @Test
    fun `the denial of a declined note gives the reviewer's reason and no note body`() {
        Fixture().use { fx ->
            fx.seed(NOTE, action = null)
            fx.seed("memory/fact/plain.md", MemoryReview.Action.DECLINE)
            runBlocking {
                MemoryReview.apply(fx.engine, NOTE, MemoryReview.Action.DECLINE, null, PERSON, "moved to eu-west-1")
                val denied = fx.tools.write(fx.agent, NOTE, "x", fx.revision(NOTE))
                assertDenied(denied)
                val message = str(denied, "message")!!
                assertTrue(message.contains("moved to eu-west-1"), message)
                assertFalse(denied.data.toString().contains("us-east-1"), denied.data.toString())

                val plain = fx.tools.write(fx.agent, "memory/fact/plain.md", "x", fx.revision("memory/fact/plain.md"))
                assertEquals(
                    "a person reviewed 'memory/fact/plain.md' and agent '${fx.agent.agentId}' may not change it; " +
                        "ask a person, or have them reopen it in Memory review",
                    str(plain, "message"),
                )
            }
            assertFalse(fx.audit().contains("moved to eu-west-1"), fx.audit())
        }
    }

    @Test
    fun `config defaults to off and reads memory protectReviewed`() {
        assertFalse(SvodConfig().memory.protectReviewed)
        val file = Files.createTempDirectory("svod-config-").resolve("on.json")
        Files.writeString(file, """{"vaultPath":"/tmp/v","memory":{"protectReviewed":true}}""")
        assertTrue(SvodConfig.load(file).memory.protectReviewed)
    }
}
