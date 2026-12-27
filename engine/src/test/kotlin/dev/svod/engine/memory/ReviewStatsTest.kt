package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.VaultReader
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `svod-engine review-stats`: per proposing agent, how many memories are approved, declined and waiting. */
class ReviewStatsTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val person = Author("Pat", "pat@example.com")
    private val helper = Author("Pat", "pat@example.com", agent = "helper")
    private val scout = Author("Pat", "pat@example.com", agent = "scout")

    private val proposal = "---\nstatus: provisional\ntype: fact\n---\nbody\n"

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

    private suspend fun review(path: String, action: MemoryReview.Action) {
        val out = MemoryReview.apply(engine, path, action, null, person)
        assertTrue(out is MemoryReview.ReviewOutcome.Written && out.outcome is WriteOutcome.Success, "$action $path: $out")
    }

    private val identify: (CommitInfo) -> String? = { it.agent }

    private fun build(sinceEpoch: Long? = null, nowEpoch: Long = System.currentTimeMillis() / 1000) =
        VaultReader.open(fx.root).use { ReviewStats.build(it, identify, sinceEpoch, nowEpoch) }

    private fun row(agent: String?, approved: Int = 0, declined: Int = 0, waiting: Int = 0, paths: List<String> = emptyList()) =
        ReviewStats.Row(agent, approved, declined, waiting, paths)

    @Test
    fun `counts approved, declined and waiting per proposing agent`() = runBlocking {
        for (p in listOf("h1.md", "h2.md", "h3.md")) write(p, proposal, helper)
        for (p in listOf("s1.md", "s2.md", "s3.md")) write(p, proposal, scout)
        review("h1.md", MemoryReview.Action.APPROVE)
        review("h2.md", MemoryReview.Action.DECLINE)
        review("s2.md", MemoryReview.Action.DECLINE)
        review("s1.md", MemoryReview.Action.DECLINE)

        val stats = build()
        // Most declined first.
        assertEquals(
            listOf(
                row("scout", declined = 2, waiting = 1, paths = listOf("s1.md", "s2.md")),
                row("helper", approved = 1, declined = 1, waiting = 1, paths = listOf("h2.md")),
            ),
            stats.rows,
        )
        assertEquals(1, stats.approved)
        assertEquals(3, stats.declined)
        assertEquals(2, stats.waiting)
    }

    @Test
    fun `an approved note later superseded by another agent stays approved for its proposer`() = runBlocking {
        write("old.md", proposal, helper)
        review("old.md", MemoryReview.Action.APPROVE)
        // Commit times have whole seconds: the superseding commit must be later than reviewed_at.
        Thread.sleep(1100)
        val approved = engine.read("old.md")!!.text
        write("old.md", approved.replace("status: active", "status: revoked\nsuperseded_by: new.md"), scout)

        assertEquals(listOf(row("helper", approved = 1)), build().rows)
    }

    @Test
    fun `a superseded note keeps its decline, and a reopened one was never decided`() = runBlocking {
        // What `remember` with `supersedes` writes on the note it replaces.
        suspend fun supersede(path: String, status: String) =
            write(path, engine.read(path)!!.text.replace("status: $status", "status: revoked\nsuperseded_by: new.md"), scout)
        write("declined.md", proposal, helper)
        review("declined.md", MemoryReview.Action.DECLINE)
        write("reopened.md", proposal, helper)
        review("reopened.md", MemoryReview.Action.DECLINE)
        review("reopened.md", MemoryReview.Action.REOPEN)
        Thread.sleep(1100)
        supersede("declined.md", "revoked")
        supersede("reopened.md", "provisional")

        assertEquals(listOf(row("helper", declined = 1, paths = listOf("declined.md"))), build().rows)
    }

    @Test
    fun `a review dated with a bare date covers a proposal made that day`() = runBlocking {
        write("a.md", proposal, helper)
        val day = Instant.ofEpochSecond(engine.history("a.md", 1).first().epochSeconds).toString().take(10)
        write("a.md", proposal.replace("status: provisional", "status: active\nreviewed_at: $day"), person)
        write("b.md", proposal, helper)
        write("b.md", proposal.replace("status: provisional", "status: revoked\nreviewed_at: \"$day\""), person)

        assertEquals(listOf(row("helper", approved = 1, declined = 1, paths = listOf("b.md"))), build().rows)
    }

    @Test
    fun `private, session, unreviewed revoked and expired notes are not counted`() = runBlocking {
        write("p.md", "---\nstatus: provisional\nprivate: true\n---\nx\n", helper)
        write("pd.md", "---\nstatus: revoked\nreviewed_at: 2026-01-01\nprivate: true\n---\nx\n", helper)
        write("messy/sessions/s.md", proposal, helper)
        write("messy/sessions/d.md", "---\nstatus: revoked\nreviewed_at: 2026-01-01\n---\nx\n", helper)
        write("r.md", "---\nstatus: revoked\n---\nx\n", helper)
        write("e.md", "---\nstatus: provisional\nexpires_at: 2000-01-01\n---\nx\n", helper)

        val stats = build()
        assertEquals(emptyList(), stats.rows)
        assertEquals(0, stats.approved + stats.declined + stats.waiting)
    }

    @Test
    fun `since filters decided notes on reviewed_at and leaves the waiting count alone`() = runBlocking {
        // Far-future review times, so the commits of this test are all before them.
        fun decided(status: String, at: String) = "---\nstatus: $status\nreviewed_at: $at\n---\nx\n"
        write("old-a.md", decided("active", "\"2999-01-10T00:00:00Z\""), helper)
        write("old-d.md", decided("revoked", "2999-01-10T00:00:00Z"), helper)
        write("new-a.md", decided("active", "2999-03-10T00:00:00Z"), helper)
        write("new-d.md", decided("revoked", "\"2999-03-10T00:00:00Z\""), helper)
        write("day.md", decided("active", "\"2999-03-11\""), helper)
        write("bad.md", decided("revoked", "\"last week\""), helper)
        write("w.md", proposal, helper)

        assertEquals(listOf(row("helper", 3, 3, 1, listOf("bad.md", "new-d.md", "old-d.md"))), build().rows)

        val since = Instant.parse("2999-02-01T00:00:00Z").epochSecond
        assertEquals(listOf(row("helper", 2, 1, 1, listOf("new-d.md"))), build(since).rows)
        val boundary = Instant.parse("2999-03-10T00:00:00Z").epochSecond
        assertEquals(listOf(row("helper", 2, 1, 1, listOf("new-d.md"))), build(boundary).rows)
    }

    @Test
    fun `reopened and needs-review notes wait, a person's note has no agent, a hand revocation declines`() = runBlocking {
        write("reopened.md", proposal, helper)
        review("reopened.md", MemoryReview.Action.DECLINE)
        review("reopened.md", MemoryReview.Action.REOPEN)

        write("flagged.md", proposal, helper)
        review("flagged.md", MemoryReview.Action.APPROVE)
        write("flagged.md", engine.read("flagged.md")!!.text.replace("status: active", "status: active\nneeds-review: true"), person)

        write("mine.md", proposal, person)
        review("mine.md", MemoryReview.Action.APPROVE)

        write("revoked.md", proposal, scout)
        review("revoked.md", MemoryReview.Action.APPROVE)
        write("revoked.md", engine.read("revoked.md")!!.text.replace("status: active", "status: revoked"), person)

        assertEquals(
            listOf(
                row("scout", declined = 1, paths = listOf("revoked.md")),
                row("helper", waiting = 2),
                row(null, approved = 1),
            ),
            build().rows,
        )
    }
}
