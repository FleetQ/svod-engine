package dev.svod.engine.core

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `undo-agent`: plan everything one agent changed since a point, then revert it in one new commit. */
class AgentUndoTest {
    private val person = Author("Pat", "pat@example.com")
    private val bot = Author("bot", "bot@agents.svod.local")
    private val botMatcher = AgentUndo.AgentMatcher("bot", setOf("bot@agents.svod.local"))

    private fun ok(o: WriteOutcome): WriteOutcome.Success = o as? WriteOutcome.Success ?: error("expected success, got $o")

    private class Seeded(val since: String, val aRev: String, val cTrash: String)

    /** a.md, c.md, other.md by a person (commit S = the last of them), then the agent edits a, creates b, deletes c. */
    private suspend fun seed(engine: SvodEngine): Seeded {
        ok(engine.write("a.md", "alpha\n", null, person))
        ok(engine.write("c.md", "gamma\n", null, person))
        val s = ok(engine.write("other.md", "o1\n", null, person))
        val a = ok(engine.write("a.md", "alpha by bot\n", engine.read("a.md")!!.revision, bot))
        ok(engine.write("b.md", "new by bot\n", null, bot))
        val del = ok(engine.delete("c.md", engine.read("c.md")!!.revision, bot))
        ok(engine.write("other.md", "o2\n", engine.read("other.md")!!.revision, person))
        return Seeded(s.commit, a.revision, del.path)
    }

    @Test
    fun `preview lists the actions and writes nothing`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val s = seed(engine)
                val head = engine.head()
                val count = GitCli.commitCount(fx.root)
                val plan = AgentUndo.plan(engine, botMatcher, s.since)

                assertEquals(head, plan.headAtPlan)
                assertEquals(s.since, plan.base)
                assertEquals(3, plan.commits.size)
                assertEquals(listOf("a.md", "b.md", "c.md"), plan.actions.map { it.path })
                assertEquals(
                    listOf(UndoKind.RESTORE_CONTENT, UndoKind.TRASH, UndoKind.RESTORE_FROM_TRASH),
                    plan.actions.map { it.kind },
                )
                assertEquals(s.cTrash, plan.actions[2].trashPath)
                assertTrue(plan.skipped.isEmpty(), "${plan.skipped}")
                assertTrue(plan.actions.none { it.path == "other.md" })

                assertEquals(head, engine.head())
                assertEquals(count, GitCli.commitCount(fx.root))
                assertEquals("alpha by bot\n", engine.read("a.md")!!.text)
                assertTrue(GitCli.isWorkingTreeClean(fx.root))
            }
        }
    }

    @Test
    fun `apply makes one commit by svod-undo without a trailer`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val s = seed(engine)
                val before = GitCli.commitCount(fx.root)
                val plan = AgentUndo.plan(engine, botMatcher, s.since)
                val out = AgentUndo.apply(engine, plan)
                assertTrue(out is UndoOutcome.Applied, "$out")

                assertEquals(before + 1, GitCli.commitCount(fx.root))
                val top = engine.changes(null, null, 1).changes.single()
                assertEquals(out.commit, top.commit)
                assertEquals("svod-undo", top.authorName)
                assertEquals("undo@svod.localhost", top.authorEmail)
                assertNull(top.agent)
                assertFalse("Svod-Agent" in top.message, top.message)
                assertTrue(top.message.startsWith("undo-agent: bot since ${s.since} (3 paths)"), top.message)
                plan.commits.forEach { assertTrue(it in top.message, top.message) }

                assertContentEquals(engine.bytesAtRevision("a.md", s.since), Files.readAllBytes(fx.root.resolve("a.md")))
                assertFalse(Files.exists(fx.root.resolve("b.md")))
                assertTrue(Files.exists(fx.root.resolve(".trash/b.md")), "created file goes to the trash, not away")
                assertEquals("gamma\n", engine.read("c.md")!!.text)
                assertFalse(Files.exists(fx.root.resolve(s.cTrash)))
                assertEquals("o2\n", engine.read("other.md")!!.text, "a person's edit is left alone")
                assertTrue(GitCli.isWorkingTreeClean(fx.root))
                assertTrue(GitCli.fsckClean(fx.root))
            }
        }
    }

    @Test
    fun `paths changed later by someone else are skipped`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val s = seed(engine)
                ok(engine.write("a.md", "pat fixed it\n", engine.read("a.md")!!.revision, person))
                val plan = AgentUndo.plan(engine, botMatcher, s.since)
                assertEquals(listOf("a.md"), plan.skipped.map { it.path })
                assertEquals("Pat", plan.skipped.single().authorName)
                assertEquals(7, plan.skipped.single().commit.length)
                assertEquals(listOf("b.md", "c.md"), plan.actions.map { it.path })

                val out = AgentUndo.apply(engine, plan)
                assertTrue(out is UndoOutcome.Applied, "$out")
                assertEquals("pat fixed it\n", engine.read("a.md")!!.text)
                assertFalse(Files.exists(fx.root.resolve("b.md")))
                assertEquals("gamma\n", engine.read("c.md")!!.text)
                val msg = engine.changes(null, null, 1).changes.single().message
                assertTrue("a.md (Pat," in msg, msg)
            }
        }
    }

    @Test
    fun `an edit by someone else before the agent's first touch is kept`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val s = ok(engine.write("a.md", "alpha\n", null, person))
                ok(engine.write("a.md", "pat edit\n", engine.read("a.md")!!.revision, person))
                ok(engine.write("a.md", "bot edit\n", engine.read("a.md")!!.revision, bot))
                val plan = AgentUndo.plan(engine, botMatcher, s.commit)
                assertTrue(plan.skipped.isEmpty(), "${plan.skipped}")
                assertEquals(listOf("a.md"), plan.actions.map { it.path })

                assertTrue(AgentUndo.apply(engine, plan) is UndoOutcome.Applied)
                assertEquals("pat edit\n", engine.read("a.md")!!.text)
            }
        }
    }

    @Test
    fun `a bound agent is matched by trailer, not the person's own commits, and dates work`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val bound = Author("Pat", "pat@example.com", agent = "helper")
                ok(engine.write("mine.md", "by pat\n", null, person))
                ok(engine.write("helped.md", "by helper\n", null, bound))
                val matcher = AgentUndo.AgentMatcher("helper")

                val byDate = AgentUndo.plan(engine, matcher, "2000-01-01")
                assertNull(byDate.base, "nothing is older than the date")
                assertEquals(listOf("helped.md"), byDate.actions.map { it.path })
                assertEquals(UndoKind.TRASH, byDate.actions.single().kind)
                assertEquals(byDate.actions.map { it.path }, AgentUndo.plan(engine, matcher, "2000-01-01T00:00:00Z").actions.map { it.path })

                val future = AgentUndo.plan(engine, matcher, "2999-01-01")
                assertTrue(future.commits.isEmpty() && future.actions.isEmpty())
                assertEquals(engine.head(), future.base, "base of a date is the newest commit before it")
            }
        }
    }

    @Test
    fun `stale apply, empty plans and bad since`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking {
                val s = seed(engine)
                val plan = AgentUndo.plan(engine, botMatcher, s.since)
                ok(engine.write("late.md", "late\n", null, person))
                val head = engine.head()
                val stale = AgentUndo.apply(engine, plan)
                assertTrue(stale is UndoOutcome.Stale, "$stale")
                assertEquals(head, engine.head())
                assertEquals("alpha by bot\n", engine.read("a.md")!!.text)

                val nobody = AgentUndo.plan(engine, AgentUndo.AgentMatcher("nobody"), s.since)
                assertTrue(nobody.actions.isEmpty() && nobody.skipped.isEmpty() && nobody.commits.isEmpty())
                assertEquals(UndoOutcome.NothingToDo, AgentUndo.apply(engine, nobody))
                assertEquals(head, engine.head())

                assertFailsWith<IllegalArgumentException> { AgentUndo.plan(engine, botMatcher, "not-a-commit-or-date") }
                assertFailsWith<IllegalArgumentException> { AgentUndo.plan(engine, botMatcher, "2026-13-45") }
            }
        }
    }
}
