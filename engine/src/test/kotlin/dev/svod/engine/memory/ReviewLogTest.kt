package dev.svod.engine.memory

import dev.svod.engine.core.AgentUndo
import dev.svod.engine.core.Author
import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.GitCli
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.UndoOutcome
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.VaultReader
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.sync.FrontmatterMerge
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The review decisions found in git history, which `evidence-pack` writes as reviews.json. */
class ReviewLogTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val person = Author("Pat", "pat@example.com")
    private val helper = Author("Helper", "helper@example.com", agent = "helper")
    private val scout = Author("Scout", "scout@example.com", agent = "scout")

    private val body = "a note long enough to be taken as a rename\nwith a second line\nand a third one\n"
    private val proposal = "---\nstatus: provisional\ntype: fact\n---\n$body"

    @BeforeTest
    fun setUp() {
        fx = VaultFixture.create()
        engine = fx.open()
    }

    @AfterTest
    fun tearDown() = fx.close()

    private suspend fun write(path: String, content: String, author: Author) {
        val out = engine.write(path, content, engine.read(path)?.revision, author)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private suspend fun edit(path: String, author: Author, change: (String) -> String) =
        write(path, change(engine.read(path)!!.text), author)

    private suspend fun review(path: String, action: MemoryReview.Action): String {
        val out = MemoryReview.apply(engine, path, action, null, person)
        assertTrue(out is MemoryReview.ReviewOutcome.Written, "$action $path: $out")
        val written = out.outcome
        assertTrue(written is WriteOutcome.Success, "$action $path: $out")
        return written.commit
    }

    private val identify: (CommitInfo) -> String? = { it.agent }

    private fun build(sinceEpoch: Long? = null) =
        VaultReader.open(fx.root).use { ReviewLog.build(it, identify, sinceEpoch, shallow = false) }

    @Test
    fun `approve, decline and reopen each give one entry, even within the same second`() = runBlocking {
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        val decline = review("a.md", MemoryReview.Action.DECLINE)
        val reopen = review("a.md", MemoryReview.Action.REOPEN)

        val log = build()
        assertEquals(3, log.decisions.size, "${log.decisions}")
        val byCommit = log.decisions.associateBy { it.commit }
        assertEquals("approved", byCommit[approve]?.decision)
        assertEquals("declined", byCommit[decline]?.decision)
        assertEquals("reopened", byCommit[reopen]?.decision)
        log.decisions.forEach {
            assertEquals("a.md", it.path)
            assertEquals("Pat", it.reviewer)
            assertNull(it.decidedByAgent)
            assertEquals("helper", it.proposedBy)
            assertNotNull(it.reviewedAt)
        }
        assertEquals(emptyList(), log.untracedPaths)
    }

    @Test
    fun `an approval stays listed after the note is superseded, edited or stripped of reviewed_at`() = runBlocking {
        write("superseded.md", proposal, helper)
        val first = review("superseded.md", MemoryReview.Action.APPROVE)
        edit("superseded.md", scout) { it.replace("status: active", "status: revoked\nsuperseded_by: new.md") }
        write("edited.md", proposal, helper)
        val second = review("edited.md", MemoryReview.Action.APPROVE)
        edit("edited.md", scout) { it + "added after approval\n" }
        write("stripped.md", proposal, helper)
        val third = review("stripped.md", MemoryReview.Action.APPROVE)
        edit("stripped.md", scout) { text -> text.lines().filterNot { it.startsWith("reviewed_at") }.joinToString("\n") }

        val log = build()
        assertEquals(setOf(first, second, third), log.decisions.map { it.commit }.toSet(), "${log.decisions}")
        assertEquals(listOf("approved", "approved", "approved"), log.decisions.map { it.decision })
        assertEquals(emptyList(), log.untracedPaths)
    }

    @Test
    fun `a decision made before a rename is listed under the current path`() = runBlocking {
        write("old.md", proposal, helper)
        val approve = review("old.md", MemoryReview.Action.APPROVE)
        val moved = engine.move("old.md", "new.md", engine.read("old.md")!!.revision, person)
        assertTrue(moved is WriteOutcome.Success, "$moved")

        val entry = build().decisions.single()
        assertEquals("new.md", entry.path)
        assertEquals(approve, entry.commit)
        assertEquals("helper", entry.proposedBy)
    }

    @Test
    fun `putting an approved version back is not a new decision, by undo-agent or by an agent`() = runBlocking {
        write("undone.md", proposal, helper)
        val first = review("undone.md", MemoryReview.Action.APPROVE)
        write("undone.md", "---\nstatus: active\ntype: fact\n---\n$body", scout)
        val plan = AgentUndo.plan(engine, AgentUndo.AgentMatcher("scout"), first)
        assertTrue(AgentUndo.apply(engine, plan) is UndoOutcome.Applied)
        assertTrue("reviewed_at" in engine.read("undone.md")!!.text)

        write("copied.md", proposal, helper)
        val second = review("copied.md", MemoryReview.Action.APPROVE)
        val approved = engine.read("copied.md")!!.text
        review("copied.md", MemoryReview.Action.DECLINE)
        write("copied.md", approved, scout)

        val log = build()
        assertEquals(setOf(first, second), log.decisions.filter { it.decision == "approved" }.map { it.commit }.toSet())
        assertEquals(3, log.decisions.size, "${log.decisions}")
        assertTrue(log.decisions.all { it.reviewer == "Pat" }, "${log.decisions}")
        assertEquals(emptyList(), log.untracedPaths)
    }

    @Test
    fun `an undo is no decision when the clone does not reach the approval`() = runBlocking {
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        write("a.md", "---\nstatus: active\ntype: fact\n---\n$body", scout)
        val plan = AgentUndo.plan(engine, AgentUndo.AgentMatcher("scout"), approve)
        assertTrue(AgentUndo.apply(engine, plan) is UndoOutcome.Applied)
        val clone = Files.createTempDirectory("svod-reviewlog-").resolve("clone")
        val (code, out) = GitCli.run(fx.root, "clone", "-q", "--depth", "2", fx.root.toUri().toString(), clone.toString())
        assertEquals(0, code, out)

        val log = VaultReader.open(clone).use { ReviewLog.build(it, identify, null, shallow = true) }
        assertEquals(emptyList(), log.decisions)
        assertEquals(listOf("a.md"), log.untracedPaths)
    }

    @Test
    fun `a later agent edit is not the proposer after a move away and back`() = runBlocking {
        suspend fun move(from: String, to: String) =
            assertTrue(engine.move(from, to, engine.read(from)!!.revision, person) is WriteOutcome.Success)
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        move("a.md", "b.md")
        // Commit times have whole seconds: the later edit must be newer than the proposal.
        Thread.sleep(1100)
        edit("b.md", scout) { it + "added later\n" }
        move("b.md", "a.md")

        val entry = build().decisions.single()
        assertEquals(approve, entry.commit)
        assertEquals("helper", entry.proposedBy)
    }

    @Test
    fun `a note written at the path of a deleted one does not get its decisions or proposer`() = runBlocking {
        write("a.md", proposal, helper)
        review("a.md", MemoryReview.Action.APPROVE)
        assertTrue(engine.delete("a.md", engine.read("a.md")!!.revision, person) is WriteOutcome.Success)
        write("a.md", proposal, person)
        assertEquals(ReviewLog.Log(emptyList(), emptyList()), build())

        val decline = review("a.md", MemoryReview.Action.DECLINE)
        val entry = build().decisions.single()
        assertEquals(decline, entry.commit)
        assertNull(entry.proposedBy)
    }

    @Test
    fun `a note written at the path of a moved one does not get its decisions`() = runBlocking {
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        assertTrue(engine.move("a.md", "b.md", engine.read("a.md")!!.revision, person) is WriteOutcome.Success)
        write("a.md", proposal, scout)
        val entry = build().decisions.single()
        assertEquals("b.md", entry.path)
        assertEquals(approve, entry.commit)

        edit("b.md", person) { it.replace("type: fact", "type: fact\nprivate: true") }
        assertEquals(emptyList(), build().decisions)
    }

    @Test
    fun `a note restored from the trash keeps its decisions, also when its path was used in between`() = runBlocking {
        suspend fun delete(path: String): String {
            val out = engine.delete(path, engine.read(path)!!.revision, person)
            assertTrue(out is WriteOutcome.Success, "$out")
            return out.path
        }
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        val trashed = delete("a.md")
        write("a.md", proposal, scout)
        review("a.md", MemoryReview.Action.DECLINE)
        delete("a.md")
        assertTrue(engine.restore(trashed, author = person) is WriteOutcome.Success)

        val entry = build().decisions.single()
        assertEquals(approve, entry.commit)
        assertEquals("helper", entry.proposedBy)
    }

    @Test
    fun `a merge with a branch that still has the deleted note does not bring its decisions back`() = runBlocking {
        fun git(vararg args: String): String {
            val (code, out) = GitCli.run(fx.root, "-c", "user.name=t", "-c", "user.email=t@example.com", *args)
            assertEquals(0, code, out)
            return out
        }
        write("a.md", proposal, helper)
        val approve = review("a.md", MemoryReview.Action.APPROVE)
        assertTrue(engine.delete("a.md", engine.read("a.md")!!.revision, person) is WriteOutcome.Success)
        write("a.md", proposal, scout)
        val recreated = git("rev-parse", "HEAD")
        git("checkout", "-q", "-b", "side", approve)
        git("commit", "-q", "--allow-empty", "-m", "side")
        git("merge", "-q", "--no-ff", "-m", "merge", recreated)

        assertEquals(ReviewLog.Log(emptyList(), emptyList()), build())
    }

    @Test
    fun `an imported reviewed_at is untraced, and an agent's decision carries the agent`() = runBlocking {
        write("imported.md", "---\nstatus: active\nreviewed_at: \"2026-01-01T00:00:00Z\"\n---\nx\n", person)
        write("by-agent.md", proposal, helper)
        edit("by-agent.md", scout) { it.replace("status: provisional", "status: active\nreviewed_at: 2026-01-02T00:00:00Z") }

        val log = build()
        assertEquals(listOf("imported.md"), log.untracedPaths)
        val entry = log.decisions.single()
        assertEquals("by-agent.md", entry.path)
        assertEquals("scout", entry.decidedByAgent)
        assertEquals("helper", entry.proposedBy)
        assertEquals("2026-01-02T00:00:00Z", entry.reviewedAt)
        // The untraced list is not filtered by since.
        assertEquals(listOf("imported.md"), build(Instant.parse("2999-01-01T00:00:00Z").epochSecond).untracedPaths)
    }

    @Test
    fun `private and session notes are skipped and an unparseable reviewed_at is never output`() = runBlocking {
        write("private-now.md", proposal, helper)
        review("private-now.md", MemoryReview.Action.APPROVE)
        edit("private-now.md", person) { it.replace("type: fact", "type: fact\nprivate: true") }

        write("private-then.md", proposal.replace("type: fact", "type: fact\nprivate: true"), helper)
        review("private-then.md", MemoryReview.Action.APPROVE)
        edit("private-then.md", person) { it.replace("private: true\n", "") }

        write("messy/sessions/s.md", proposal, helper)
        edit("messy/sessions/s.md", person) { it.replace("status: provisional", "status: active\nreviewed_at: 2026-01-01") }

        write("bad.md", proposal, helper)
        edit("bad.md", person) { it.replace("status: provisional", "status: active\nreviewed_at: last week") }

        val log = build()
        val entry = log.decisions.single()
        assertEquals("bad.md", entry.path)
        assertNull(entry.reviewedAt)
        assertEquals(listOf("private-then.md"), log.untracedPaths)
    }

    @Test
    fun `a note whose frontmatter stopped being valid YAML keeps its decisions and is untraced`() = runBlocking {
        write("broken.md", proposal, helper)
        val approve = review("broken.md", MemoryReview.Action.APPROVE)
        edit("broken.md", scout) { it.replace("type: fact", "type: fact\ntitle: 'it's broken'") }

        write("broken-private.md", proposal, helper)
        review("broken-private.md", MemoryReview.Action.APPROVE)
        edit("broken-private.md", person) { it.replace("type: fact", "type: fact\nprivate: true\ntitle: 'it's broken'") }

        val log = build()
        assertEquals(approve, log.decisions.single().commit)
        assertEquals(listOf("broken.md"), log.untracedPaths)
    }

    @Test
    fun `a sync merge that rewrites reviewed_at without its quotes is not a new decision`() = runBlocking {
        write("a.md", proposal, helper)
        edit("a.md", person) { it.replace("status: provisional", "status: active\nreviewed_at: '2026-01-02T00:00:00.123600Z'") }
        val approved = engine.read("a.md")!!.text
        val merged = FrontmatterMerge.merge(proposal, approved, proposal + "added on another machine\n")
        assertTrue(merged is FrontmatterMerge.Outcome.Merged, "$merged")
        assertTrue("reviewed_at: 2026-01-02T00:00:00.123600Z" in merged.content, merged.content)
        write("a.md", merged.content, Author("svod-sync", "sync@svod.localhost"))

        val log = build()
        assertEquals("Pat", log.decisions.single().reviewer)
        assertEquals(emptyList(), log.untracedPaths)
    }

    @Test
    fun `forNote gives the decisions build gives for the note, and none for a private or session note`() = runBlocking {
        write("a.md", proposal, helper)
        review("a.md", MemoryReview.Action.APPROVE)
        review("a.md", MemoryReview.Action.DECLINE)
        write("private.md", proposal, helper)
        review("private.md", MemoryReview.Action.APPROVE)
        edit("private.md", person) { it.replace("type: fact", "type: fact\nprivate: true") }
        write("messy/sessions/s.md", proposal, helper)
        edit("messy/sessions/s.md", person) { it.replace("status: provisional", "status: active\nreviewed_at: 2026-01-01") }

        suspend fun forNote(path: String): List<ReviewLog.Decision> {
            val text = engine.read(path)!!.text
            return VaultReader.open(fx.root).use { ReviewLog.forNote(it, path, text, identify, shallow = false) }
        }
        val built = build().decisions.filter { it.path == "a.md" }
        assertEquals(2, built.size)
        assertEquals(built.toSet(), forNote("a.md").toSet())
        assertEquals(emptyList(), forNote("private.md"))
        assertEquals(emptyList(), forNote("messy/sessions/s.md"))
    }

    @Test
    fun `since keeps only decisions committed at or after it`() = runBlocking {
        write("a.md", proposal, helper)
        review("a.md", MemoryReview.Action.APPROVE)
        val at = build().decisions.single().decidedAt

        assertEquals(1, build(at).decisions.size)
        val later = build(at + 1)
        assertEquals(emptyList(), later.decisions)
        assertEquals(emptyList(), later.untracedPaths)
    }
}
