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
import dev.svod.engine.security.PersonalDataScanner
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
 * `personalDataScanning`: an agent's write/edit/remember that adds personal data is stored
 * `provisional` and waits in the Memory review queue; the tool result names rule and line only.
 */
class PersonalDataReviewTest {

    private class Fixture(scanning: Boolean = true) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-personal-data-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(),
            requireReview = false, personalDataScanner = PersonalDataScanner(scanning),
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun text(path: String): String = runBlocking { engine.read(path)!!.text }
        fun status(path: String): String? = MarkdownChunker.parse(text(path)).status
        fun queued(): Set<String> = runBlocking {
            index.waitIdle()
            MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }.toSet()
        }
        fun audit(): String = if (Files.exists(auditPath)) Files.readString(auditPath) else ""

        override fun close() { index.close(); engine.close() }
    }

    private val email = "jane.doe@example.org"
    private val iban = "GB82 WEST 1234 5698 7654 32"
    private val card = "4111 1111 1111 1111"
    private val phone = "+44 20 7946 0958"

    private fun personalData(r: ToolResult): List<String> =
        r.data["personalData"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()

    private fun assertNoValues(where: String, vararg values: String) {
        values.forEach { v -> assertFalse(v in where, "a matched value leaked: $where") }
    }

    @Test
    fun `a private note with unreadable frontmatter stays private when the engine writes a new header`() {
        Fixture().use { fx ->
            val note = "---\ntitle: a: b\nprivate: true\n---\n# Contact\nMail $email.\n"
            runBlocking { fx.tools.write(fx.agent, "notes/contact.md", note, null) }
            assertEquals("provisional", fx.status("notes/contact.md"))
            assertTrue(MarkdownChunker.isPrivateNote(fx.text("notes/contact.md")), fx.text("notes/contact.md"))
            assertTrue("notes/contact.md" !in fx.queued())

            runBlocking {
                fx.engine.write("memory/fact/old.md", "---\ntitle: a: b\nprivate: true\n---\nOld secret.\n", null, Author("me", "me@x"))
                fx.tools.remember(fx.agent, "The new value is four.", "fact", null, null, null, null, null, supersedes = "memory/fact/old.md")
            }
            assertEquals("revoked", fx.status("memory/fact/old.md"))
            assertTrue(MarkdownChunker.isPrivateNote(fx.text("memory/fact/old.md")), fx.text("memory/fact/old.md"))
        }
    }

    @Test
    fun `superseding a note keeps a block at its top that has no readable keys`() {
        Fixture().use { fx ->
            for ((i, block) in listOf("just a line", "- a", "title: a: b", "# Heading").withIndex()) {
                val path = "memory/fact/old$i.md"
                runBlocking {
                    fx.engine.write(path, "---\n$block\n---\nOld value $i.\n", null, Author("me", "me@x"))
                    fx.tools.remember(fx.agent, "The new value of item $i is four.", "fact", null, null, null, null, null, supersedes = path)
                }
                assertEquals("revoked", fx.status(path))
                // A heading is a YAML comment, so the new keys go into its own block; the others stay whole below a new one.
                val kept = if (block.startsWith("#")) "---\n$block\n" else "---\n$block\n---\nOld value $i."
                assertTrue(kept in fx.text(path) && "Old value $i." in fx.text(path), fx.text(path))
            }
        }
    }

    @Test
    fun `a write without frontmatter that adds an email is provisional and queued`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/contact.md", "# Contact\nMail $email.\n", null) }
            assertEquals("ok", r.status)
            assertEquals(listOf("email (line 2)"), personalData(r))
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            assertNoValues(r.data.toString(), email)
            assertEquals("provisional", fx.status("notes/contact.md"))
            assertTrue(fx.text("notes/contact.md").endsWith("# Contact\nMail $email.\n"), "body kept as written")
            assertEquals(setOf("notes/contact.md"), fx.queued())
            assertTrue("email" in fx.audit())
            assertNoValues(fx.audit(), email)
        }
    }

    @Test
    fun `a write with frontmatter keeps its keys and gains status provisional`() {
        Fixture().use { fx ->
            val content = "---\ntitle: Billing\ntags: [finance]\n---\nPay to $iban\n"
            val r = runBlocking { fx.tools.write(fx.agent, "notes/billing.md", content, null) }
            assertEquals(listOf("iban (line 5)"), personalData(r))
            val doc = MarkdownChunker.parse(fx.text("notes/billing.md"))
            assertEquals("provisional", doc.status)
            assertEquals("Billing", doc.frontmatter["title"])
            assertTrue("Pay to $iban" in doc.body)
        }
    }

    @Test
    fun `a clean write is unchanged and has no personalData`() {
        Fixture().use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/plain.md", "Version 1.35.0 shipped.\n", null) }
            assertNull(r.data["personalData"])
            assertEquals("Version 1.35.0 shipped.\n", fx.text("notes/plain.md"))
            assertTrue(fx.queued().isEmpty())
        }
    }

    @Test
    fun `scanning off - the same write is stored as written`() {
        Fixture(scanning = false).use { fx ->
            val r = runBlocking { fx.tools.write(fx.agent, "notes/contact.md", "Mail $email\n", null) }
            assertNull(r.data["personalData"])
            assertEquals("Mail $email\n", fx.text("notes/contact.md"))
            assertFalse(SvodConfig().personalDataScanning, "the setting is opt-in")
        }
    }

    @Test
    fun `an edit flags only personal data it adds`() {
        Fixture().use { fx ->
            // A person's own write is not scanned; the note already holds an email.
            val w = runBlocking { fx.engine.write("notes/team.md", "Lead: $email\nStatus: draft\n", null, Author("Person", "p@x")) }
            assertTrue(w is WriteOutcome.Success)
            val same = runBlocking { fx.tools.edit(fx.agent, "notes/team.md", "draft", "final", false, null) }
            assertEquals("ok", same.status)
            assertNull(same.data["personalData"], "the email was already there")
            assertNull(fx.status("notes/team.md"))

            val added = runBlocking { fx.tools.edit(fx.agent, "notes/team.md", "final", "final, call $phone", false, null) }
            assertEquals(listOf("phone (line 2)"), personalData(added))
            assertNoValues(added.data.toString(), phone, email)
            assertEquals("provisional", fx.status("notes/team.md"))
            assertEquals(setOf("notes/team.md"), fx.queued())
        }
    }

    @Test
    fun `remember with a card number is provisional whatever the status asked`() {
        Fixture().use { fx ->
            val r = runBlocking {
                fx.tools.remember(fx.agent, "Company card is $card", "preference", "billing", null, null, "active", null, null)
            }
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            assertEquals(listOf("payment-card (line 1)"), personalData(r))
            assertNoValues(r.data.toString(), card, card.replace(" ", ""))
            val path = r.data["path"]!!.jsonPrimitive.content
            assertEquals("provisional", fx.status(path))
            assertEquals(setOf(path), fx.queued())
        }
    }

    @Test
    fun `an agent cannot clear the review by rewriting or editing the status`() {
        Fixture().use { fx ->
            runBlocking { fx.tools.write(fx.agent, "notes/contact.md", "Mail $email\n", null) }
            assertEquals("provisional", fx.status("notes/contact.md"))

            val rev = runBlocking { fx.engine.read("notes/contact.md")!!.revision }
            val rewrite = runBlocking {
                fx.tools.write(fx.agent, "notes/contact.md", "---\nstatus: active\n---\nMail $email\n", rev)
            }
            assertEquals("ok", rewrite.status)
            assertEquals(listOf("email (line 4)"), personalData(rewrite))
            assertEquals("provisional", fx.status("notes/contact.md"))

            val edit = runBlocking { fx.tools.edit(fx.agent, "notes/contact.md", "status: provisional", "status: active", false, null) }
            assertEquals("ok", edit.status)
            assertEquals("provisional", fx.status("notes/contact.md"))
            assertEquals(setOf("notes/contact.md"), fx.queued())

            // Once the personal data is gone the agent's write stands as written.
            val cleared = runBlocking { fx.tools.edit(fx.agent, "notes/contact.md", "Mail $email", "Mail the team", false, null) }
            assertNull(cleared.data["personalData"])
        }
    }

    @Test
    fun `an agent cannot undo a decline while the personal data stays`() {
        Fixture().use { fx ->
            runBlocking { fx.tools.write(fx.agent, "notes/contact.md", "Mail $email\n", null) }
            val declined = runBlocking {
                MemoryReview.apply(fx.engine, "notes/contact.md", MemoryReview.Action.DECLINE, null, Author("Person", "p@x"))
            }
            assertTrue(declined is MemoryReview.ReviewOutcome.Written)
            assertEquals("revoked", fx.status("notes/contact.md"))

            // An edit that leaves it declined is not sent back for review.
            val kept = runBlocking { fx.tools.edit(fx.agent, "notes/contact.md", "Mail", "Write to", false, null) }
            assertNull(kept.data["personalData"])
            assertEquals("revoked", fx.status("notes/contact.md"))

            val revived = runBlocking { fx.tools.edit(fx.agent, "notes/contact.md", "status: revoked", "status: active", false, null) }
            assertTrue(personalData(revived).single().startsWith("email (line "))
            assertEquals("provisional", fx.status("notes/contact.md"))
        }
    }

    @Test
    fun `remember scans subject and source too`() {
        Fixture().use { fx ->
            val r = runBlocking {
                fx.tools.remember(fx.agent, "Prefers short replies", "preference", email, null, null, null, null, null)
            }
            assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            assertEquals(listOf("email (line 2)"), personalData(r))
        }
    }

    @Test
    fun `malformed frontmatter is kept, not dropped`() {
        Fixture().use { fx ->
            val content = "---\nfoo: [x\n---\nMail $email\n"
            val r = runBlocking { fx.tools.write(fx.agent, "notes/odd.md", content, null) }
            assertEquals("ok", r.status)
            assertEquals("provisional", fx.status("notes/odd.md"))
            assertTrue(fx.text("notes/odd.md").endsWith(content), "the original text, malformed header included, is kept")
        }
    }

    @Test
    fun `approving a flagged note does not flag it again`() {
        Fixture().use { fx ->
            runBlocking { fx.tools.write(fx.agent, "notes/contact.md", "Mail $email\n", null) }
            val outcome = runBlocking {
                MemoryReview.apply(fx.engine, "notes/contact.md", MemoryReview.Action.APPROVE, null, Author("Person", "p@x"))
            }
            assertTrue(outcome is MemoryReview.ReviewOutcome.Written)
            assertEquals("active", fx.status("notes/contact.md"))
            assertTrue(fx.queued().isEmpty())
            // An agent edit after approval that adds nothing new is not sent back for review.
            val later = runBlocking { fx.tools.edit(fx.agent, "notes/contact.md", "Mail", "Write to", false, null) }
            assertNull(later.data["personalData"])
            assertEquals("active", fx.status("notes/contact.md"))
        }
    }
}
