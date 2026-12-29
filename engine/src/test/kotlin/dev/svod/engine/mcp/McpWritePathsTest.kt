package dev.svod.engine.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `agents[].writePaths`: mutating tools refuse paths outside the listed folders; reads stay open. */
class McpWritePathsTest {
    private val limited = AgentRegistry.AgentSpec(
        "lim-token", "limited", AgentRole.WRITE, name = "Limited", email = "limited@agents.test",
        writePaths = listOf("projects/x"),
    )

    private fun ToolResult.str(key: String): String? = data[key]?.jsonPrimitive?.content

    @Test
    fun `write inside the folder succeeds and outside is denied and audited`() {
        McpFixture(agents = listOf(WRITE_AGENT, limited)).use { fx ->
            runBlocking {
                val agent = fx.registry.byAgentId("limited")!!
                val ok = fx.tools.write(agent, "projects/x/a.md", "# A", null)
                assertEquals("ok", ok.status, ok.toString())

                val denied = fx.tools.write(agent, "rules/policy.md", "# P", null)
                assertEquals("denied", denied.status, denied.toString())
                assertFalse(Files.exists(fx.root.resolve("rules/policy.md")))
                val entry = fx.audit.entries().last()
                assertEquals("write" to "denied", entry.tool to entry.outcome)
                assertEquals("rules/policy.md", entry.path)

                // a sibling folder sharing the prefix is outside too
                assertEquals("denied", fx.tools.write(agent, "projects/xy/a.md", "# A", null).status)
                // reads are not limited
                fx.engine.write("rules/r.md", "# R", null, agent.author)
                assertNotNull(fx.tools.read(agent, "rules/r.md").data["content"])
            }
        }
    }

    @Test
    fun `edit delete move promote restore and remember respect writePaths`() {
        McpFixture(agents = listOf(WRITE_AGENT, limited)).use { fx ->
            runBlocking {
                val agent = fx.registry.byAgentId("limited")!!
                val rev = fx.tools.write(fx.write, "rules/p.md", "# P\nbody", null).str("revision")!!
                assertEquals("denied", fx.tools.edit(agent, "rules/p.md", "body", "x", false, rev).status)
                assertEquals("denied", fx.tools.delete(agent, "rules/p.md", rev).status)
                assertEquals("denied", fx.tools.move(agent, "rules/p.md", "projects/x/p.md", rev).status)
                assertEquals("denied", fx.tools.promote(agent, "projects/x/q.md", "rules/q.md", null).status)
                assertEquals("denied", fx.tools.remember(agent, "a fact", null, null, null, null, null, null, null).status)
                assertEquals("# P\nbody", fx.engine.read("rules/p.md")!!.text)

                val inside = fx.tools.remember(agent, "a fact", null, null, null, null, null, "projects/x", null)
                assertTrue(inside.status != "denied", inside.toString())

                // superseding a note outside writePaths would revoke it, so it is refused even into an allowed folder
                val sup = fx.tools.remember(agent, "the new policy", null, null, null, null, null, "projects/x", "rules/p.md")
                assertEquals("denied", sup.status, sup.toString())
                assertEquals("# P\nbody", fx.engine.read("rules/p.md")!!.text)
                val supEntry = fx.audit.entries().last()
                assertEquals("remember" to "denied", supEntry.tool to supEntry.outcome)
                assertEquals("rules/p.md", supEntry.path)
                assertTrue(fx.engine.list().filter { it.startsWith("projects/x/") }.none { "the new policy" in fx.engine.read(it)!!.text })

                // the same for a typed target, whose revoke would wait for a person
                val typed = "---\ntype: policy\nstatus: active\n---\nOld rule."
                fx.engine.write("rules/typed.md", typed, null, agent.author)
                val typedSup = fx.tools.remember(agent, "the newer rule", "policy", null, null, null, null, "projects/x", "rules/typed.md")
                assertEquals("denied", typedSup.status, typedSup.toString())
                assertEquals(typed, fx.engine.read("rules/typed.md")!!.text)
                val typedEntry = fx.audit.entries().last()
                assertEquals("remember" to "denied", typedEntry.tool to typedEntry.outcome)
                assertEquals("rules/typed.md", typedEntry.path)

                // and for a pending note inside the folder that waits to replace one outside it
                val pending = "---\ntype: policy\nstatus: provisional\nsupersedes: rules/typed.md\nsupersede_on_approval: true\n---\nPending rule."
                fx.engine.write("projects/x/pending.md", pending, null, agent.author)
                val behind = fx.tools.remember(
                    agent.copy(requireReview = true), "the newest rule", "policy", null, null, null, null, "projects/x", "projects/x/pending.md",
                )
                assertEquals("denied", behind.status, behind.toString())
                assertEquals("rules/typed.md", fx.audit.entries().last().path)
                assertTrue(fx.engine.list().none { "the newest rule" in fx.engine.read(it)!!.text })

                val w = fx.tools.write(fx.write, "rules/d.md", "# D", null)
                val del = fx.tools.delete(fx.write, "rules/d.md", w.str("revision"))
                assertEquals("denied", fx.tools.restore(agent, del.str("path")!!, null).status)
            }
        }
    }
}
