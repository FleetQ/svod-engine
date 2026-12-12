package dev.svod.engine.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The MCP `restore` tool: a WRITER agent brings a soft-deleted note back from `.trash/`. */
class McpRestoreToolTest {

    private fun ToolResult.str(key: String): String? = data[key]?.jsonPrimitive?.content

    @Test
    fun `restore brings a deleted note back to its original path as the agent`() {
        McpFixture().use { fx ->
            runBlocking {
                val content = "# Doc\nrestore me — с кирилица"
                val w = fx.tools.write(fx.write, "notes/doc.md", content, expectedRevision = null)
                val del = fx.tools.delete(fx.write, "notes/doc.md", w.str("revision"))
                assertEquals("ok", del.status, del.toString())
                val trashPath = del.str("path")!!
                assertTrue(trashPath.startsWith(".trash/"), trashPath)
                val bytes = Files.readAllBytes(fx.root.resolve(trashPath))

                val r = fx.tools.restore(fx.write, trashPath, null)
                assertEquals("ok", r.status, r.toString())
                assertEquals("notes/doc.md", r.str("path"))
                assertTrue(bytes.contentEquals(Files.readAllBytes(fx.root.resolve("notes/doc.md"))))
                assertFalse(Files.exists(fx.root.resolve(trashPath)), "the trash copy must be gone")

                val head = fx.engine.history("notes/doc.md", 1).first()
                assertEquals(r.str("commit"), head.commit)
                assertEquals("Scribe", head.authorName)
                assertEquals("scribe@agents.test", head.authorEmail)

                val audit = fx.audit.entries().last()
                assertEquals("restore", audit.tool)
                assertEquals("ok", audit.outcome)
                assertEquals("scribe", audit.agentId)
                assertEquals(trashPath, audit.path)
            }
        }
    }

    @Test
    fun `restore to a taken path is a conflict and to frees it`() {
        McpFixture().use { fx ->
            runBlocking {
                val w = fx.tools.write(fx.write, "a.md", "# old", expectedRevision = null)
                val trashPath = fx.tools.delete(fx.write, "a.md", w.str("revision")).str("path")!!
                fx.tools.write(fx.write, "a.md", "# new", expectedRevision = null)

                val c = fx.tools.restore(fx.write, trashPath, null)
                assertEquals("conflict", c.status, c.toString())
                assertEquals("# new", Files.readString(fx.root.resolve("a.md")))
                assertTrue(Files.exists(fx.root.resolve(trashPath)))

                val r = fx.tools.restore(fx.write, trashPath, "a-old.md")
                assertEquals("ok", r.status, r.toString())
                assertEquals("a-old.md", r.str("path"))
                assertEquals("# old", Files.readString(fx.root.resolve("a-old.md")))
            }
        }
    }

    @Test
    fun `a second trashed copy of one path restores to that path, not to its suffixed trash name`() {
        McpFixture().use { fx ->
            runBlocking {
                val w1 = fx.tools.write(fx.write, "notes/c.md", "# first", expectedRevision = null)
                val first = fx.tools.delete(fx.write, "notes/c.md", w1.str("revision")).str("path")!!
                val w2 = fx.tools.write(fx.write, "notes/c.md", "# second", expectedRevision = null)
                val second = fx.tools.delete(fx.write, "notes/c.md", w2.str("revision")).str("path")!!
                assertNotEquals(first, second)

                val r = fx.tools.restore(fx.write, second, null)
                assertEquals("ok", r.status, r.toString())
                assertEquals("notes/c.md", r.str("path"))
                assertEquals("# second", Files.readString(fx.root.resolve("notes/c.md")))
            }
        }
    }

    @Test
    fun `a non-canonical trash path is restored and committed under its canonical form`() {
        McpFixture().use { fx ->
            runBlocking {
                val w = fx.tools.write(fx.write, "d.md", "# d", expectedRevision = null)
                val trashPath = fx.tools.delete(fx.write, "d.md", w.str("revision")).str("path")!!

                val r = fx.tools.restore(fx.write, "$trashPath/", null)
                assertEquals("ok", r.status, r.toString())
                assertEquals("d.md", r.str("path"))
                assertEquals(null, fx.engine.bytesAtRevision(trashPath, "HEAD"), "the trash entry must leave git too")
            }
        }
    }

    @Test
    fun `restore refuses bad paths, missing trash and read-only agents`() {
        McpFixture().use { fx ->
            runBlocking {
                val w = fx.tools.write(fx.write, "b.md", "# b", expectedRevision = null)
                val trashPath = fx.tools.delete(fx.write, "b.md", w.str("revision")).str("path")!!

                assertEquals("bad_request", fx.tools.restore(fx.write, "b.md", null).status)
                assertEquals("bad_request", fx.tools.restore(fx.write, "../outside.md", null).status)
                assertEquals("bad_request", fx.tools.restore(fx.write, trashPath, ".svod/x.md").status)
                assertEquals("not_found", fx.tools.restore(fx.write, ".trash/nope.md", null).status)
                assertEquals("bad_request", fx.audit.entries().first { it.tool == "restore" }.outcome)

                val denied = fx.tools.restore(fx.read, trashPath, null)
                assertNotEquals("ok", denied.status)
                assertTrue(denied.isError, denied.toString())
                assertTrue(Files.exists(fx.root.resolve(trashPath)))
                assertFalse(Files.exists(fx.root.resolve("b.md")))
            }
        }
    }
}
