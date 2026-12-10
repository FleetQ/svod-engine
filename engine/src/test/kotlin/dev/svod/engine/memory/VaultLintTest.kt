package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.memory.VaultLint.Finding
import dev.svod.engine.memory.VaultLint.Kind
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `svod-engine lint`: expired notes, contradictions, stale approved notes and broken wikilinks, read-only. */
class VaultLintTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val alice = Author("alice", "alice@example.com")

    // Commits are stamped with the wall clock, so "now" is set relative to it.
    private val now = System.currentTimeMillis() / 1000 + 10

    @BeforeTest
    fun setUp() {
        fx = VaultFixture.create()
        engine = fx.open()
    }

    @AfterTest
    fun tearDown() = fx.close()

    private suspend fun write(path: String, content: String) {
        val current = engine.read(path)
        val out = engine.write(path, content, current?.revision, alice)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private fun note(fm: String, body: String = "body") = "---\n$fm---\n$body\n"

    private fun lint(staleDays: Int = 180, at: Long = now) = runBlocking { VaultLint.run(engine, staleDays, at) }

    @Test
    fun `a clean vault has no findings`() = runBlocking {
        write("a.md", note("type: fact\n", "see [[b]]"))
        write("b.md", note("type: fact\nexpires_at: ${now + 1000}\n"))
        assertEquals(emptyList(), lint())
    }

    @Test
    fun `expired notes are reported, future, revoked and superseded ones are not`() = runBlocking {
        write("exp.md", note("expires_at: ${now - 5}\n"))
        write("edge.md", note("expires_at: $now\n"))
        write("future.md", note("expires_at: ${now + 100}\n"))
        write("revoked.md", note("status: revoked\nexpires_at: ${now - 5}\n"))
        write("sup.md", note("superseded_by: exp.md\nexpires_at: ${now - 5}\n"))
        write("messy/m.md", note("expires_at: ${now - 5}\n"))

        val expired = lint().filter { it.kind == Kind.EXPIRED }.map { it.path }
        assertEquals(listOf("edge.md", "exp.md"), expired)
        assertTrue(lint().first { it.path == "exp.md" }.detail.contains(java.time.Instant.ofEpochSecond(now - 5).toString()))
    }

    @Test
    fun `contradicts links are dangling or unresolved, reported once per pair`() = runBlocking {
        write("x.md", note("contradicts: gone/note.md\n"))
        write("p.md", note("contradicts: q\n"))
        write("q.md", note("contradicts: p.md\n"))
        write("old.md", note("contradicts: new.md\nstatus: revoked\n"))
        write("new.md", note("type: fact\n"))
        write("prov.md", note("contradicts: new.md\nstatus: provisional\n"))

        val found = lint().filter { it.kind == Kind.DANGLING_CONTRADICTS || it.kind == Kind.UNRESOLVED_CONTRADICTION }
        assertEquals(
            listOf(
                Finding(Kind.DANGLING_CONTRADICTS, "x.md", "contradicts gone/note.md (missing)"),
                Finding(Kind.UNRESOLVED_CONTRADICTION, "p.md", "contradicts q.md (both active)"),
            ),
            found,
        )
    }

    @Test
    fun `stale only counts status active notes past the day limit`() = runBlocking {
        write("approved.md", note("status: active\n"))
        write("plain.md", note("type: fact\n"))

        assertTrue(lint(staleDays = 180).none { it.kind == Kind.STALE })
        val later = now + 200 * 86_400L
        val stale = lint(staleDays = 180, at = later).filter { it.kind == Kind.STALE }
        assertEquals(listOf("approved.md"), stale.map { it.path })
        assertTrue(stale.single().detail.startsWith("unchanged for 200 days"), stale.single().detail)
        assertTrue(lint(staleDays = 365, at = later).none { it.kind == Kind.STALE })
    }

    @Test
    fun `notes awaiting review longer than reviewDays are reported`() = runBlocking {
        write("prov.md", note("status: provisional\n", "secret body"))
        write("flag.md", note("status: active\nneeds-review: true\n"))
        write("act.md", note("status: active\n"))
        write("rev.md", note("status: revoked\nneeds-review: true\n"))
        write("sup.md", note("status: provisional\nsuperseded_by: act.md\n"))
        write("exp.md", note("status: provisional\nexpires_at: ${now + 30 * 86_400L}\n"))
        write("priv.md", note("status: provisional\nprivate: true\n"))
        write("messy/m.md", note("status: provisional\n"))

        fun pending(reviewDays: Int, at: Long) = runBlocking {
            VaultLint.run(engine, staleDays = 180, nowEpoch = at, reviewDays = reviewDays)
        }.filter { it.kind == Kind.PENDING_REVIEW }

        assertTrue(pending(7, now).isEmpty())
        // The default is 7 days.
        assertTrue(lint(at = now + 6 * 86_400L).none { it.kind == Kind.PENDING_REVIEW })
        // From the wall clock after the commits, so slow writes cannot eat `now`'s 10 s margin.
        val later = System.currentTimeMillis() / 1000 + 8 * 86_400L + 10
        val found = lint(at = later).filter { it.kind == Kind.PENDING_REVIEW }
        assertEquals(listOf("exp.md", "flag.md", "prov.md"), found.map { it.path })
        assertTrue(found.all { it.detail == "awaiting review for 8 days" }, found.toString())
        assertFalse(found.any { "secret" in it.detail })
        assertTrue(pending(10, later).isEmpty())
        // Once expired, a note no longer waits for review.
        val muchLater = now + 40 * 86_400L
        assertEquals(listOf("flag.md", "prov.md"), pending(7, muchLater).map { it.path })
    }

    @Test
    fun `broken wikilinks are reported with the raw target and output holds no note text`() = runBlocking {
        write("a.md", note("type: fact\n", "secret words <private>hidden</private> [[nowhere]] and [[b]]"))
        write("b.md", note("type: fact\n"))
        write("messy/m.md", note("type: fact\n", "[[also-nowhere]]"))

        val findings = lint()
        assertEquals(listOf(Finding(Kind.BROKEN_LINK, "a.md", "[[nowhere]]")), findings)
        val text = findings.joinToString("\n") { "${it.path} ${it.detail}" }
        assertFalse("secret" in text || "hidden" in text, text)
    }

    @Test
    fun `links into messy resolve like the link tool, and messy notes make a basename ambiguous`() = runBlocking {
        write("messy/idea.md", note("type: fact\n"))
        write("a.md", note("type: fact\n", "[[messy/idea]] and [[idea]]"))
        assertEquals(emptyList(), lint())

        write("notes/idea.md", note("type: fact\n"))
        assertEquals(listOf(Finding(Kind.BROKEN_LINK, "a.md", "[[idea]]")), lint())
    }

    @Test
    fun `attachment embeds and same-note heading links are not broken`() = runBlocking {
        engine.writeBatch(listOf(dev.svod.engine.core.BatchEntry.Bytes("assets/diagram.png", byteArrayOf(1, 2, 3))), alice)
        write("a.md", note("type: fact\n", "![[diagram.png]] [[assets/diagram.png]] [[#Section]]\n\n# Section\n"))
        assertEquals(emptyList(), lint())
    }

    @Test
    fun `a contradicts target under messy is not missing, and a list of targets is checked one by one`() = runBlocking {
        write("messy/draft.md", note("type: fact\n"))
        write("new.md", note("type: fact\n", "new body"))
        write("a.md", note("contradicts: messy/draft.md\n", "a body"))
        write("b.md", note("contradicts:\n  - new.md\n  - gone.md\n", "b body"))

        assertEquals(
            listOf(
                Finding(Kind.DANGLING_CONTRADICTS, "b.md", "contradicts gone.md (missing)"),
                Finding(Kind.UNRESOLVED_CONTRADICTION, "b.md", "contradicts new.md (both active)"),
            ),
            lint(),
        )
    }

    @Test
    fun `broken links inside private spans or private notes are not printed`() = runBlocking {
        write("a.md", note("type: fact\n", "public [[open-gap]] <private>[[Hidden Codename]]</private>"))
        write("p.md", note("type: fact\nprivate: true\n", "[[Another Hidden Name]]"))
        write("target.md", note("type: fact\n"))
        write("b.md", note("type: fact\n", "[[target]]"))

        val findings = lint()
        assertEquals(listOf(Finding(Kind.BROKEN_LINK, "a.md", "[[open-gap]]")), findings)
        val text = findings.joinToString("\n") { "${it.path} ${it.detail}" }
        assertFalse("Hidden" in text, text)
    }

    @Test
    fun `two identical active notes give one duplicate finding listing the other path`() = runBlocking {
        write("b.md", note("type: fact\n", "Deploys happen on Fridays."))
        write("a.md", note("type: fact\n", "Deploys happen on Fridays."))
        assertEquals(listOf(Finding(Kind.DUPLICATE, "a.md", "same text as b.md")), lint())

        write("c.md", note("type: fact\n", "Deploys happen on Fridays."))
        assertEquals(listOf(Finding(Kind.DUPLICATE, "a.md", "same text as b.md, c.md")), lint())
    }

    @Test
    fun `notes differing only in case, punctuation or whitespace are duplicates`() = runBlocking {
        write("x.md", note("type: fact\ntitle: One\n", "Deploy on Fridays."))
        write("y.md", note("type: policy\ntitle: Two\n", "deploy  on fridays!"))
        write("z.md", note("type: fact\n", "deploy on mondays"))
        assertEquals(listOf(Finding(Kind.DUPLICATE, "x.md", "same text as y.md")), lint())
    }

    @Test
    fun `private, superseded, revoked, provisional, expired and messy notes are not duplicates`() = runBlocking {
        val text = "the same memory text"
        write("live.md", note("type: fact\n", text))
        write("priv.md", note("type: fact\nprivate: true\n", text))
        write("sup.md", note("type: fact\nsuperseded_by: live.md\n", text))
        write("rev.md", note("type: fact\nstatus: revoked\n", text))
        write("prov.md", note("type: fact\nstatus: provisional\n", text))
        write("exp.md", note("type: fact\nexpires_at: ${now - 5}\n", text))
        write("messy/m.md", note("type: fact\n", text))
        assertTrue(lint().none { it.kind == Kind.DUPLICATE }, lint().toString())
    }

    @Test
    fun `duplicate findings hold no note text`() = runBlocking {
        write("p.md", note("type: fact\n", "secret codename <private>hidden</private>"))
        write("q.md", note("type: fact\n", "secret codename <private>other</private>"))
        val findings = lint()
        assertEquals(listOf(Finding(Kind.DUPLICATE, "p.md", "same text as q.md")), findings)
        val text = findings.joinToString("\n") { "${it.path} ${it.detail}" }
        assertFalse("secret" in text || "hidden" in text, text)
    }

    @Test
    fun `lint writes nothing`() = runBlocking {
        write("exp.md", note("expires_at: ${now - 5}\n", "[[nowhere]]"))
        val before = engine.history("exp.md", 10).size
        val head = engine.headCommitEpochSeconds()
        lint()
        assertEquals(before, engine.history("exp.md", 10).size)
        assertEquals(head, engine.headCommitEpochSeconds())
    }

    @Test
    fun `findings are sorted by kind then path`() = runBlocking {
        write("z.md", note("expires_at: ${now - 5}\n", "[[nowhere]]"))
        write("a.md", note("expires_at: ${now - 5}\n", "[[nowhere]]"))
        val kinds = lint().map { it.kind to it.path }
        assertEquals(
            listOf(Kind.EXPIRED to "a.md", Kind.EXPIRED to "z.md", Kind.BROKEN_LINK to "a.md", Kind.BROKEN_LINK to "z.md"),
            kinds,
        )
    }

    private val day = 86_400L

    private fun unrecalled(days: Int?, at: Long) =
        runBlocking { VaultLint.run(engine, 180, at, unrecalledDays = days) }.filter { it.kind == Kind.UNRECALLED }

    @Test
    fun `unrecalled is off without the option, even with a stats file`() = runBlocking {
        write("a.md", note("type: fact\n", "alpha"))
        RecallStats.record(engine.root, listOf("other.md"), now - 400 * day)
        assertEquals(emptyList(), unrecalled(null, now + 40 * day))
    }

    @Test
    fun `unrecalled lists active notes not packed within N days`() = runBlocking {
        write("never.md", note("type: fact\n", "never body"))
        write("old.md", note("type: fact\n", "old body"))
        write("recent.md", note("type: fact\n", "recent body"))
        write("private.md", note("type: fact\nprivate: true\n", "private body"))
        write("revoked.md", note("status: revoked\n", "revoked body"))
        write("prov.md", note("status: provisional\n", "prov body"))
        write("messy/m.md", note("type: fact\n", "messy body"))
        val at = now + 40 * day
        RecallStats.record(engine.root, listOf("old.md"), now)
        RecallStats.record(engine.root, listOf("recent.md"), now + 35 * day)

        assertEquals(
            listOf(
                Finding(Kind.UNRECALLED, "never.md", "never recalled"),
                Finding(Kind.UNRECALLED, "old.md", "last recalled ${java.time.Instant.ofEpochSecond(now)}"),
            ),
            unrecalled(30, at),
        )
    }

    @Test
    fun `unrecalled stays quiet until tracking has run N days`() = runBlocking {
        write("a.md", note("type: fact\n", "alpha"))
        // No stats file at all.
        assertEquals(emptyList(), unrecalled(30, now + 40 * day))
        // Tracking started 20 days before `at`, less than the 30 asked for.
        RecallStats.record(engine.root, listOf("other.md"), now + 20 * day)
        assertEquals(emptyList(), unrecalled(30, now + 40 * day))
    }

    @Test
    fun `unrecalled skips notes younger than N days`() = runBlocking {
        val wall = System.currentTimeMillis() / 1000
        RecallStats.record(engine.root, listOf("other.md"), wall - 1000)
        write("young.md", note("type: fact\n", "young"))
        // Cutoff is 100 s before the commit: the note is younger than one day at `at`.
        assertEquals(emptyList(), unrecalled(1, wall + day - 100))
        // A day later it is old enough and never recalled.
        assertEquals(listOf("young.md"), unrecalled(1, wall + 2 * day + 100).map { it.path })
    }
}
