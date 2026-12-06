package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `locked: true` in a note's frontmatter: agents cannot change, move, delete or supersede it; people can. */
class LockedNotesTest {

    private class Fixture : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-locked-notes-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(), requireReview = false)

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun read(path: String): String? = runBlocking { engine.read(path)?.text }
        fun rev(path: String): String? = runBlocking { engine.read(path)?.revision }
        fun audit(): String = if (Files.exists(auditPath)) Files.readString(auditPath) else ""
        fun head(): String? = runBlocking { engine.head() }
        fun personWrite(path: String, text: String) {
            val rev = runBlocking { engine.read(path)?.revision }
            val w = runBlocking { engine.write(path, text, rev, PERSON) }
            assertTrue(w is WriteOutcome.Success, "person write failed: $w")
        }

        override fun close() { index.close(); engine.close() }
    }

    private companion object {
        val PERSON = Author("Person", "person@example.test")
        const val LOCKED = "---\nlocked: true\n---\n# Plan\nStatus: draft\n"
        const val PLAIN = "# Plan\nStatus: draft\n"
    }

    private fun assertLocked(r: ToolResult, path: String) {
        assertEquals("locked", r.status, r.data.toString())
        assertTrue(r.isError)
        assertEquals("locked", r.data["status"]?.jsonPrimitive?.content)
        assertEquals(path, r.data["path"]?.jsonPrimitive?.content)
        assertTrue(!r.data["message"]?.jsonPrimitive?.content.isNullOrBlank())
    }

    private fun auditHasLocked(fx: Fixture, tool: String): Boolean =
        fx.audit().lines().any { "\"locked\"" in it && "\"$tool\"" in it }

    @Test
    fun `an agent write to a locked note is refused and audited`() {
        Fixture().use { fx ->
            fx.personWrite("notes/plan.md", LOCKED)
            val r = runBlocking { fx.tools.write(fx.agent, "notes/plan.md", "# Plan\nrewritten\n", null) }
            assertLocked(r, "notes/plan.md")
            assertEquals(LOCKED, fx.read("notes/plan.md"))
            assertTrue(auditHasLocked(fx, "write"), fx.audit())
        }
    }

    @Test
    fun `an agent edit of a locked note is refused`() {
        Fixture().use { fx ->
            fx.personWrite("notes/plan.md", LOCKED)
            val r = runBlocking { fx.tools.edit(fx.agent, "notes/plan.md", "draft", "final", false, null) }
            assertLocked(r, "notes/plan.md")
            assertEquals(LOCKED, fx.read("notes/plan.md"))
            assertTrue(auditHasLocked(fx, "edit"), fx.audit())
        }
    }

    @Test
    fun `an agent delete of a locked note is refused and nothing goes to trash`() {
        Fixture().use { fx ->
            fx.personWrite("notes/plan.md", LOCKED)
            val trash = fx.root.resolve(".trash")
            fun trashed(): List<String> = if (!Files.exists(trash)) emptyList() else Files.walk(trash).use { s ->
                s.filter { Files.isRegularFile(it) }.map { trash.relativize(it).toString() }.sorted().toList()
            }
            val before = trashed()
            val r = runBlocking { fx.tools.delete(fx.agent, "notes/plan.md", fx.rev("notes/plan.md")) }
            assertLocked(r, "notes/plan.md")
            assertEquals(LOCKED, fx.read("notes/plan.md"))
            assertEquals(before, trashed())
            assertTrue(trashed().none { "plan" in it }, trashed().toString())
        }
    }

    @Test
    fun `an agent move or promote of a locked note is refused`() {
        Fixture().use { fx ->
            fx.personWrite("notes/plan.md", LOCKED)
            val m = runBlocking { fx.tools.move(fx.agent, "notes/plan.md", "notes/moved.md", null) }
            assertLocked(m, "notes/plan.md")
            assertEquals(LOCKED, fx.read("notes/plan.md"))
            assertNull(fx.read("notes/moved.md"))

            fx.personWrite("messy/draft.md", LOCKED)
            val p = runBlocking { fx.tools.promote(fx.agent, "messy/draft.md", "notes/draft.md", null) }
            assertLocked(p, "messy/draft.md")
            assertEquals(LOCKED, fx.read("messy/draft.md"))
            assertNull(fx.read("notes/draft.md"))
            assertTrue(auditHasLocked(fx, "move") && auditHasLocked(fx, "promote"), fx.audit())
        }
    }

    @Test
    fun `remember cannot supersede a locked note`() {
        Fixture().use { fx ->
            val old = "---\ntype: preference\nstatus: active\nlocked: true\n---\nTabs for indentation.\n"
            fx.personWrite("memory/preference/old.md", old)
            val before = runBlocking { fx.engine.list() }
            val r = runBlocking {
                fx.tools.remember(fx.agent, "Spaces for indentation.", "preference", null, null, null, null, null, "memory/preference/old.md")
            }
            assertLocked(r, "memory/preference/old.md")
            assertEquals(old, fx.read("memory/preference/old.md"))
            assertEquals("active", MarkdownChunker.parse(fx.read("memory/preference/old.md")!!).status)
            assertEquals(before, runBlocking { fx.engine.list() })
            assertTrue(auditHasLocked(fx, "remember"), fx.audit())
        }
    }

    @Test
    fun `an agent cannot lock a note itself`() {
        Fixture().use { fx ->
            val head0 = fx.head()
            val w = runBlocking { fx.tools.write(fx.agent, "notes/new.md", LOCKED, null) }
            assertLocked(w, "notes/new.md")
            assertTrue("only a person can lock a note" in w.data["message"]!!.jsonPrimitive.content)
            assertNull(fx.read("notes/new.md"))
            assertEquals(head0, fx.head())

            fx.personWrite("notes/plan.md", PLAIN)
            val head1 = fx.head()
            val e = runBlocking { fx.tools.edit(fx.agent, "notes/plan.md", "# Plan", "---\nlocked: true\n---\n# Plan", false, null) }
            assertLocked(e, "notes/plan.md")
            assertTrue("only a person can lock a note" in e.data["message"]!!.jsonPrimitive.content)
            assertEquals(PLAIN, fx.read("notes/plan.md"))
            assertEquals(head1, fx.head())
        }
    }

    @Test
    fun `people still edit a locked note and unlocking lets agents back in`() {
        Fixture().use { fx ->
            fx.personWrite("notes/plan.md", LOCKED)
            val edited = "---\nlocked: true\n---\n# Plan\nStatus: reviewed\n"
            fx.personWrite("notes/plan.md", edited)
            assertEquals(edited, fx.read("notes/plan.md"))

            fx.personWrite("notes/plan.md", "---\nlocked: false\n---\n# Plan\n")
            val a = runBlocking { fx.tools.write(fx.agent, "notes/plan.md", "---\nlocked: false\n---\n# Plan\nby agent\n", fx.rev("notes/plan.md")) }
            assertEquals("ok", a.status, a.data.toString())

            fx.personWrite("notes/plan.md", PLAIN)
            val b = runBlocking { fx.tools.edit(fx.agent, "notes/plan.md", "draft", "final", false, null) }
            assertEquals("ok", b.status, b.data.toString())
            val d = runBlocking { fx.tools.delete(fx.agent, "notes/plan.md", fx.rev("notes/plan.md")) }
            assertEquals("ok", d.status, d.data.toString())
        }
    }

    @Test
    fun `read reports locked and isLockedNote parses the flag`() {
        Fixture().use { fx ->
            fx.personWrite("notes/locked.md", LOCKED)
            fx.personWrite("notes/plain.md", PLAIN)
            val l = runBlocking { fx.tools.read(fx.agent, "notes/locked.md") }
            assertEquals("ok", l.data["status"]?.jsonPrimitive?.content)
            assertTrue(l.data["locked"]!!.jsonPrimitive.boolean)
            val p = runBlocking { fx.tools.read(fx.agent, "notes/plain.md") }
            assertNull(p.data["locked"])
        }
        assertTrue(MarkdownChunker.isLockedNote(LOCKED))
        assertTrue(MarkdownChunker.isLockedNote("---\nlocked: \"yes\"\n---\nx\n"))
        assertTrue(MarkdownChunker.isLockedNote("---\nlocked: on\n---\nx\n"))
        assertFalse(MarkdownChunker.isLockedNote("---\nlocked: false\n---\nx\n"))
        assertFalse(MarkdownChunker.isLockedNote("---\nlocked: no\n---\nx\n"))
        assertFalse(MarkdownChunker.isLockedNote(PLAIN))
        // Frontmatter that is not valid YAML still honours a top-level `locked:` line (fails closed).
        assertTrue(MarkdownChunker.isLockedNote("---\ntitle: Plan: v2\nlocked: true\n---\nx\n"))
        assertFalse(MarkdownChunker.isLockedNote("---\ntitle: Plan: v2\nlocked: false\n---\nx\n"))
    }

    @Test
    fun `remember restating a locked memory is a no-op dedup, not a refusal`() {
        Fixture().use { fx ->
            val first = runBlocking { fx.tools.remember(fx.agent, "Tabs for indentation.", "preference", null, null, null, null, null, null) }
            val path = first.data["path"]!!.jsonPrimitive.content
            fx.personWrite(path, "---\nlocked: true\n---\n" + MarkdownChunker.parse(fx.read(path)!!).body)
            val head = fx.head()
            val r = runBlocking { fx.tools.remember(fx.agent, "Tabs for indentation.", "preference", null, null, null, null, null, null) }
            assertEquals("deduped", r.data["status"]?.jsonPrimitive?.content, r.data.toString())
            assertEquals(head, fx.head())
        }
    }
}
