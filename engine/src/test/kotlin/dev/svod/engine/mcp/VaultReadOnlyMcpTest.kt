package dev.svod.engine.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A read-only vault refuses every agent write tool with `read_only`, writes nothing, and audits it. */
class VaultReadOnlyMcpTest {

    private fun ToolResult.str(key: String): String? = data[key]?.jsonPrimitive?.content

    @Test
    fun `every write tool is refused on a read-only vault and nothing changes`() = runBlocking {
        McpFixture(vaultId = "team").use { fx ->
            assertEquals("ok", fx.tools.write(fx.write, "messy/a.md", "# A\nkeep me", expectedRevision = null).status)
            val before = Files.readAllBytes(fx.root.resolve("messy/a.md"))
            val headBefore = fx.engine.head()
            val auditBefore = fx.audit.entries().size

            fx.engine.readOnly = true

            val results = mapOf(
                "write" to fx.tools.write(fx.write, "messy/a.md", "# A\nchanged", expectedRevision = null),
                "edit" to fx.tools.edit(fx.write, "messy/a.md", "keep me", "gone", replaceAll = false, expectedRevision = null),
                "delete" to fx.tools.delete(fx.write, "messy/a.md", expectedRevision = null),
                "move" to fx.tools.move(fx.write, "messy/a.md", "messy/b.md", expectedRevision = null),
                "promote" to fx.tools.promote(fx.write, "messy/a.md", "kept/a.md", expectedRevision = null),
                "remember" to fx.tools.remember(fx.write, "The build uses Gradle", "fact", "build", null, null, null, null, null),
                "extract_memories" to fx.tools.extractMemories(fx.write, "user: hi\nassistant: hello", null),
            )
            for ((tool, r) in results) {
                assertEquals("read_only", r.status, "$tool: ${r.data}")
                assertTrue(r.isError, "$tool is an error result")
                assertTrue(r.str("message")!!.contains("team"), "$tool names the vault: ${r.data}")
            }

            assertTrue(before.contentEquals(Files.readAllBytes(fx.root.resolve("messy/a.md"))), "note bytes unchanged")
            assertFalse(Files.exists(fx.root.resolve("messy/b.md")))
            assertFalse(Files.exists(fx.root.resolve("kept/a.md")))
            assertEquals(headBefore, fx.engine.head(), "git HEAD unchanged")

            val refused = fx.audit.entries().drop(auditBefore)
            assertEquals(results.keys, refused.map { it.tool }.toSet(), "one audit line per refused tool")
            assertTrue(refused.all { it.outcome == "read_only" && it.agentId == "scribe" }, refused.toString())

            // Reads keep working.
            assertEquals("ok", fx.tools.read(fx.write, "messy/a.md").status)

            // Lifting read-only lets writes through again.
            fx.engine.readOnly = false
            val rev = fx.tools.read(fx.write, "messy/a.md").str("revision")
            assertEquals("ok", fx.tools.write(fx.write, "messy/a.md", "# A\nchanged", expectedRevision = rev).status)
        }
    }

    @Test
    fun `a read-only agent still gets denied by its role first`() = runBlocking {
        McpFixture(vaultId = "team").use { fx ->
            fx.engine.readOnly = true
            assertEquals("denied", fx.tools.write(fx.read, "x.md", "x", expectedRevision = null).status)
        }
    }
}
