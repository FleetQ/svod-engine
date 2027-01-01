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

    // As the CLI runs it: with the secret scan on.
    private fun lint(staleDays: Int = 180, at: Long = now) = runBlocking { VaultLint.run(engine, staleDays, at, scanSecrets = true) }

    @Test
    fun `a clean vault has no findings`() = runBlocking {
        write("a.md", note("type: fact\n", "see [[b]]"))
        write("b.md", note("type: fact\nexpires_at: ${now + 1000}\n"))
        assertEquals(emptyList(), lint())
    }

    /** A fake GitHub token, built at runtime so no key literal is committed. */
    private val fakeToken = "gh" + "p_" + ('a'..'z').joinToString("") + "0123456789"

    private fun unrecalled(days: Int, vararg delivered: String) = runBlocking {
        VaultLint.run(engine, 180, now + 40 * 86_400L, unrecalled = VaultLint.Unrecalled(days, delivered.toSet()))
            .filter { it.kind == Kind.UNRECALLED }
    }

    @Test
    fun `unrecalled reports an old undelivered memory and only when asked`() = runBlocking {
        write("lost.md", note("type: fact\n", "one"))
        write("used.md", note("type: procedure\n", "two"))
        assertEquals(
            listOf(Finding(Kind.UNRECALLED, "lost.md", "not delivered by context_pack in the last 30 days")),
            unrecalled(30, "used.md"),
        )
        assertTrue(VaultLint.run(engine, 180, now + 40 * 86_400L).none { it.kind == Kind.UNRECALLED })
        // A commit inside DAYS leaves the memory out.
        assertEquals(emptyList(), unrecalled(60))
        assertEquals("warn", VaultLint.level(Kind.UNRECALLED))
        assertEquals("unrecalled", VaultLint.label(Kind.UNRECALLED))
    }

    @Test
    fun `unrecalled covers only active non-private typed memories outside messy`() = runBlocking {
        for (type in listOf("policy", "preference", "fact", "episode", "procedure")) {
            write("t/$type.md", note("type: $type\n", "body $type"))
        }
        write("untyped.md", "plain\n")
        write("other.md", note("type: meeting\n", "m"))
        write("private.md", note("type: fact\nprivate: true\n", "p"))
        write("provisional.md", note("type: fact\nstatus: provisional\n", "q"))
        write("revoked.md", note("type: fact\nstatus: revoked\n", "r"))
        write("superseded.md", note("type: fact\nsuperseded_by: t/fact.md\n", "s"))
        write("expired.md", note("type: fact\nexpires_at: ${now - 100}\n", "e"))
        write("messy/draft.md", note("type: fact\n", "d"))
        assertEquals(
            listOf("t/episode.md", "t/fact.md", "t/policy.md", "t/preference.md", "t/procedure.md"),
            unrecalled(30).map { it.path },
        )
    }

    @Test
    fun `a leaked token is reported with its rule and line, never its value`() = runBlocking {
        write("keys.md", note("type: fact\n", "token: $fakeToken"))
        val findings = lint()
        assertEquals(listOf(Finding(Kind.SECRET, "keys.md", "github-token on line 4")), findings)
        assertFalse(findings.any { fakeToken in it.detail || fakeToken in it.path })
        // The default (what GET /api/v1/lint calls) does not scan: the API contract has no `secret` check.
        assertEquals(emptyList(), VaultLint.run(engine, 180, now))
    }

    @Test
    fun `a SendGrid key already in the vault is reported, never its value`() = runBlocking {
        val key = "S" + "G." + "a1".repeat(11) + "." + "b".repeat(43)
        write("mail.md", note("type: fact\n", "key: $key"))
        val findings = lint()
        assertEquals(listOf(Finding(Kind.SECRET, "mail.md", "sendgrid-api-key on line 4")), findings)
        assertFalse(findings.any { key in it.detail || key in it.path })
    }

    @Test
    fun `secrets are found whatever the scan setting is, and a quoted PEM BEGIN line is not`() = runBlocking {
        // The fixture's engine runs with secret scanning off, so every write below is accepted.
        val pemHeader = "-----BEGIN RSA " + "PRIVATE KEY-----"
        write("quote.md", note("type: fact\n", "Redaction looks for this line:\n$pemHeader\nand nothing else."))
        write("revoked.md", note("type: fact\nstatus: revoked\n", "old\n<private>$fakeToken</private>"))
        write("messy/draft.md", note("type: fact\n", fakeToken))
        assertEquals(listOf(Finding(Kind.SECRET, "revoked.md", "github-token on line 6")), lint())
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

    private fun codeRoot(vararg files: String): java.nio.file.Path {
        val root = java.nio.file.Files.createTempDirectory("svod-code-root")
        files.forEach { f ->
            val p = root.resolve(f)
            java.nio.file.Files.createDirectories(p.parent)
            java.nio.file.Files.writeString(p, "x")
        }
        return root
    }

    @Test
    fun `missing code refs are reported only for active notes under a code root`() = runBlocking {
        val root = codeRoot("src/app/Foo.kt")
        write("ok.md", note("type: fact\n", "The entry point is `src/app/Foo.kt:12`."))
        write("gone.md", note("type: fact\n", "secret detail: config lives in `src/old/Config.kt`."))
        // Without a code root the check does not run.
        assertTrue(lint().none { it.kind == Kind.MISSING_CODE_REF })

        val findings = runBlocking { VaultLint.run(engine, 180, now, codeRoot = root) }
        assertEquals(listOf(Finding(Kind.MISSING_CODE_REF, "gone.md", "src/old/Config.kt (missing)")), findings)
        val text = findings.joinToString("\n") { "${it.path} ${it.detail}" }
        assertFalse("secret" in text, text)
    }

    @Test
    fun `code ref extraction ignores fenced blocks, URLs and non-paths`() {
        assertEquals(setOf("src/a/B.kt"), VaultLint.codeRefs("see `src/a/B.kt` and `src/a/B.kt:42`"))
        assertEquals(setOf("src/a/C.kt"), VaultLint.codeRefs("lines `src/a/C.kt:3-9`"))
        assertEquals(setOf("src/a/D.kt", "src/a/E.kt"), VaultLint.codeRefs("`src/a/D.kt:3:7` `src/a/E.kt#L3-L9`"))
        assertEquals(emptySet<String>(),VaultLint.codeRefs("`git@github.com:org/repo.git` `C:/work/x.kt`"))
        // "```x``` text" is inline code, not a fence opener, so later lines are still read.
        assertEquals(setOf("src/a/F.kt"), VaultLint.codeRefs("```x``` text\n`src/a/F.kt`"))
        val body = listOf(
            "```",
            "`src/fenced/A.kt`",
            "```",
            "~~~kotlin",
            "`src/tilde/A.kt`",
            "~~~",
            "`https://example.com/a/b.html` `/abs/path.kt` `~/home/x.kt` `../up/x.kt` `a/../b.kt`",
            "`src/*.kt` `src/{a,b}.kt` `src/\$x/a.kt` `src/a b/c.kt` `README.md` `src/noext` `a|b/c.kt`",
            "`docs/guide.md`",
        ).joinToString("\n")
        assertEquals(setOf("docs/guide.md"), VaultLint.codeRefs(body))
    }

    @Test
    fun `missing code refs skip provisional, revoked, superseded, expired, private and messy notes`() = runBlocking {
        val root = codeRoot()
        val body = "uses `src/old/Gone.kt`"
        write("live.md", note("type: fact\n", "public <private>`src/secret/Hidden.kt`</private>"))
        write("prov.md", note("type: fact\nstatus: provisional\n", body))
        write("rev.md", note("type: fact\nstatus: revoked\n", body))
        write("sup.md", note("type: fact\nsuperseded_by: live.md\n", body))
        write("exp.md", note("type: fact\nexpires_at: ${now - 5}\n", body))
        write("priv.md", note("type: fact\nprivate: true\n", body))
        write("messy/m.md", note("type: fact\n", body))
        val findings = runBlocking { VaultLint.run(engine, 180, now, codeRoot = root) }
        assertTrue(findings.none { it.kind == Kind.MISSING_CODE_REF }, findings.toString())
    }

    @Test
    fun `code files changed more than a day after the note are warned about`() = runBlocking {
        write("note.md", note("type: fact\n", "secret detail: see `src/app/Foo.kt` and `src/app/Foo.kt:3`."))
        val noteEpoch = engine.history("note.md", 1).first().epochSeconds
        val day = 86_400L
        fun rootChangedAt(epoch: Long): java.nio.file.Path {
            val root = java.nio.file.Files.createTempDirectory("svod-code-root")
            commitCode(root, java.time.Instant.ofEpochSecond(epoch), "src/app/Foo.kt")
            return root
        }
        fun changed(root: java.nio.file.Path) = runBlocking {
            VaultLint.run(engine, 180, now, codeRoot = root, codeHistory = CodeHistory.open(root))
        }.filter { it.kind == Kind.CHANGED_CODE_REF }
        fun date(epoch: Long) = java.time.Instant.ofEpochSecond(epoch).toString().take(10)

        val newer = rootChangedAt(noteEpoch + 3 * day)
        assertEquals(
            listOf(
                Finding(
                    Kind.CHANGED_CODE_REF, "note.md",
                    "src/app/Foo.kt (changed ${date(noteEpoch + 3 * day)}, note last changed ${date(noteEpoch)})",
                ),
            ),
            changed(newer),
        )
        assertEquals(emptyList(), changed(rootChangedAt(noteEpoch - 3 * day)))
        assertEquals(emptyList(), changed(rootChangedAt(noteEpoch + day)))
        // Without a code history the check does not run.
        assertTrue(VaultLint.run(engine, 180, now, codeRoot = newer).none { it.kind == Kind.CHANGED_CODE_REF })
        assertEquals("warn", VaultLint.level(Kind.CHANGED_CODE_REF))
        assertEquals("changed-code-ref", VaultLint.label(Kind.CHANGED_CODE_REF))
    }

    @Test
    fun `a named directory with a dot in its name is not a changed code file`() = runBlocking {
        write("dir.md", note("type: fact\n", "Release notes are in `docs/v1.2`."))
        val noteEpoch = engine.history("dir.md", 1).first().epochSeconds
        val root = java.nio.file.Files.createTempDirectory("svod-code-root")
        commitCode(root, java.time.Instant.ofEpochSecond(noteEpoch + 3 * 86_400L), "docs/v1.2/a.md")
        assertEquals(emptyList(), VaultLint.run(engine, 180, now, codeRoot = root, codeHistory = CodeHistory.open(root)))
    }

    private fun orphans(at: Long = now) =
        runBlocking { VaultLint.run(engine, 180, at, orphans = true) }.filter { it.kind == Kind.ORPHAN }

    @Test
    fun `orphans are opt-in`() = runBlocking {
        write("lonely.md", note("type: fact\n", "nobody links here"))
        assertTrue(lint().none { it.kind == Kind.ORPHAN })
        assertEquals(listOf(Finding(Kind.ORPHAN, "lonely.md", "no incoming links")), orphans())
        assertEquals("warn", VaultLint.level(Kind.ORPHAN))
        assertEquals("fail", VaultLint.level(Kind.BROKEN_LINK))
    }

    @Test
    fun `a linked note is not an orphan, a self-link does not count`() = runBlocking {
        write("hub.md", note("type: fact\n", "see [[target]] and [[dir/deep.md]]"))
        write("target.md", note("type: fact\n", "target text"))
        write("dir/deep.md", note("type: fact\n", "deep text"))
        write("selfie.md", note("type: fact\n", "points at [[selfie]]"))
        assertEquals(listOf("hub.md", "selfie.md"), orphans().map { it.path })
    }

    @Test
    fun `notes listed in a folder digest are not orphans and digest files are not reported`() = runBlocking {
        write("proj/index.md", "---\ngenerated: svod-folder-digest\n---\n\n- [[proj/a]]\n")
        write("proj/a.md", note("type: fact\n", "a text"))
        assertEquals(emptyList(), orphans())
    }

    @Test
    fun `private, inactive and messy notes are never orphans, and links from messy or private text do not count`() = runBlocking {
        write("priv.md", note("type: fact\nprivate: true\n", "p text"))
        write("prov.md", note("type: fact\nstatus: provisional\n", "prov text"))
        write("rev.md", note("type: fact\nstatus: revoked\n", "rev text"))
        write("sup.md", note("type: fact\nsuperseded_by: live.md\n", "sup text"))
        write("exp.md", note("type: fact\nexpires_at: ${now - 5}\n", "exp text"))
        write("messy/m.md", note("type: fact\n", "m text [[viaMessy]]"))
        write("viaMessy.md", note("type: fact\n", "only linked from messy"))
        write("viaPrivate.md", note("type: fact\n", "only linked from private"))
        write("viaSpan.md", note("type: fact\n", "only linked from a span"))
        write("hider.md", note("type: fact\nprivate: true\n", "[[viaPrivate]]"))
        write("live.md", note("type: fact\n", "live <private>[[viaSpan]]</private>"))
        assertEquals(listOf("live.md", "viaMessy.md", "viaPrivate.md", "viaSpan.md"), orphans().map { it.path })
    }

    private val person = Author("Pat", "pat@example.com")
    private val bot = Author("bot", "bot@agents.svod.local")
    private val helper = Author("Pat", "pat@example.com", agent = "helper")

    private suspend fun writeAs(author: Author, path: String, content: String) {
        val out = engine.write(path, content, engine.read(path)?.revision, author)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private suspend fun review(path: String, action: MemoryReview.Action = MemoryReview.Action.APPROVE) {
        val out = MemoryReview.apply(engine, path, action, null, person)
        assertTrue(out is MemoryReview.ReviewOutcome.Written && out.outcome is WriteOutcome.Success, "review $path: $out")
    }

    private fun unapproved(folder: String = "rules", agentEmails: Set<String> = emptySet()) = runBlocking {
        VaultLint.run(engine, 180, now, requireApproved = folder, agentEmails = agentEmails)
    }.filter { it.kind == Kind.UNAPPROVED }

    private suspend fun provisional(path: String, body: String, author: Author = bot) =
        writeAs(author, path, note("type: policy\nstatus: provisional\n", body))

    /** The note's current frontmatter with [body], or with [status] replaced, as a hand or agent edit would write it. */
    private suspend fun edit(author: Author, path: String, body: String? = null, status: String? = null, extra: String = "") {
        var text = engine.read(path)!!.text
        if (body != null) text = text.substring(0, text.indexOf("\n---\n") + 5) + body + "\n"
        if (status != null) text = text.replace(Regex("(?m)^status: .*$"), "status: $status")
        writeAs(author, path, text.replaceFirst("---\n", "---\n$extra"))
    }

    private val notByPerson = "approval was not made by a person"
    private val notApproved = "the last review did not approve it"
    private val untraceable = "approval cannot be traced (note moved or created with it)"
    private val changedAfter = "text changed after approval, not by a person"

    @Test
    fun `unapproved is opt-in and covers only active notes under the folder, whatever their type`() = runBlocking {
        write("rules/typed.md", note("type: policy\n", "typed"))
        write("rules/plain.md", "plain text, no frontmatter\n")
        write("rules/sub/deep.md", note("status: active\n", "deep"))
        write("rulesother/x.md", note("type: policy\n", "other folder"))
        write("outside.md", note("type: policy\n", "outside"))

        assertTrue(lint().none { it.kind == Kind.UNAPPROVED })
        assertEquals(
            listOf("rules/plain.md", "rules/sub/deep.md", "rules/typed.md").map { Finding(Kind.UNAPPROVED, it, "no approval record") },
            unapproved(),
        )
        assertEquals("fail", VaultLint.level(Kind.UNAPPROVED))
        assertEquals("unapproved", VaultLint.label(Kind.UNAPPROVED))
    }

    @Test
    fun `an agent note a person approved in Memory review is not reported`() = runBlocking {
        provisional("rules/a.md", "from an unbound agent")
        provisional("rules/b.md", "from a bound agent", helper)
        review("rules/a.md")
        review("rules/b.md")
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `review fields written by anything but a person are reported`() = runBlocking {
        val authors = mapOf(
            "rules/unbound.md" to bot,
            "rules/bound.md" to helper,
            "rules/custom.md" to Author("c", "Custom@corp.example"),
            "rules/system.md" to Author.SYSTEM,
            "rules/external.md" to Author.EXTERNAL,
            // A byte native git log output is split on must not hide the Svod-Agent trailer.
            "rules/sep\u001f.md" to helper,
        )
        for ((path, author) in authors) {
            writeAs(author, path, note("type: policy\n", "first $path"))
            writeAs(author, path, note("type: policy\nstatus: active\nreviewed_at: 2026-01-01T00:00:00Z\nreviewed_by: Pat\n", "text $path"))
        }
        assertEquals(
            authors.keys.sorted().map { Finding(Kind.UNAPPROVED, it, notByPerson) },
            unapproved(agentEmails = setOf("custom@CORP.example")),
        )
    }

    @Test
    fun `an agent changing the body after approval is reported until approved again`() = runBlocking {
        provisional("rules/a.md", "approved text")
        review("rules/a.md")
        edit(bot, "rules/a.md", body = "agent text")
        val flagged = listOf(Finding(Kind.UNAPPROVED, "rules/a.md", changedAfter))
        assertEquals(flagged, unapproved())
        // A person touching only the frontmatter does not approve the text.
        edit(person, "rules/a.md", extra = "title: T\n")
        assertEquals(flagged, unapproved())
        review("rules/a.md")
        assertEquals(emptyList(), unapproved())
        edit(person, "rules/a.md", body = "a person's text")
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `a declined or reopened note an agent set to active is reported`() = runBlocking {
        provisional("rules/declined.md", "declined text")
        review("rules/declined.md", MemoryReview.Action.DECLINE)
        provisional("rules/reopened.md", "reopened text")
        review("rules/reopened.md")
        review("rules/reopened.md", MemoryReview.Action.REOPEN)
        edit(bot, "rules/declined.md", status = "active")
        edit(bot, "rules/reopened.md", status = "active")
        assertEquals(
            listOf("rules/declined.md", "rules/reopened.md").map { Finding(Kind.UNAPPROVED, it, notApproved) },
            unapproved(),
        )
    }

    private val restoredByOther = "approval had ended and was restored, not by a person"

    /** Approves a new note at [path] and returns its approved text. */
    private suspend fun approvedText(path: String): String {
        provisional(path, "text of $path")
        review(path)
        return engine.read(path)!!.text
    }

    @Test
    fun `an agent writing the approved version back after a person ended the approval is reported`() = runBlocking {
        val declined = approvedText("rules/declined.md")
        review("rules/declined.md", MemoryReview.Action.DECLINE)
        val reopened = approvedText("rules/reopened.md")
        review("rules/reopened.md", MemoryReview.Action.REOPEN)
        // Revoked by hand: reviewed_at stays as it was.
        val revoked = approvedText("rules/revoked.md")
        edit(person, "rules/revoked.md", status = "revoked")
        val removed = approvedText("rules/removed.md")
        assertTrue(engine.delete("rules/removed.md", engine.read("rules/removed.md")!!.revision, person) is WriteOutcome.Success)
        // A newer review of a newer text, rolled back to the older one.
        val rolledBack = approvedText("rules/rolled-back.md")
        edit(person, "rules/rolled-back.md", body = "newer text")
        review("rules/rolled-back.md")
        assertEquals(emptyList(), unapproved())

        val old = mapOf(
            "rules/declined.md" to declined, "rules/removed.md" to removed, "rules/reopened.md" to reopened,
            "rules/revoked.md" to revoked, "rules/rolled-back.md" to rolledBack,
        )
        for ((path, text) in old) writeAs(helper, path, text)
        val flagged = old.keys.map { Finding(Kind.UNAPPROVED, it, restoredByOther) }
        assertEquals(flagged, unapproved())
        // A person touching other frontmatter later does not clear it; approving again does.
        for (path in old.keys) edit(person, path, extra = "title: T\n")
        assertEquals(flagged, unapproved())
        for (path in old.keys) review(path)
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `an agent reviving a superseded note is reported, a person making it active again is not`() = runBlocking {
        writeAs(bot, "rules/v1.md", note("type: procedure\nstatus: provisional\n", "version one"))
        review("rules/v1.md")
        val v1 = engine.read("rules/v1.md")!!.text
        writeAs(bot, "rules/v2.md", note("type: procedure\nstatus: provisional\nsupersedes: rules/v1.md\n", "version two"))
        review("rules/v2.md")
        val retired = engine.read("rules/v1.md")!!.text
        assertTrue("superseded_by" in retired, retired)
        assertEquals(emptyList(), unapproved())

        writeAs(bot, "rules/v1.md", v1)
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/v1.md", restoredByOther)), unapproved())
        writeAs(person, "rules/v1.md", retired)
        writeAs(person, "rules/v1.md", v1)
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `an agent renewing an expired approved note is reported`() = runBlocking {
        writeAs(bot, "rules/e.md", note("type: policy\nstatus: provisional\nexpires_at: ${now - 5}\n", "expiring text"))
        review("rules/e.md")
        assertEquals(emptyList(), unapproved())
        val renewed = engine.read("rules/e.md")!!.text.replace("expires_at: ${now - 5}", "expires_at: ${now + 86_400}")
        writeAs(bot, "rules/e.md", renewed)
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/e.md", restoredByOther)), unapproved())
    }

    @Test
    fun `moved notes and notes created with review fields cannot be traced`() = runBlocking {
        provisional("rules/old.md", "moved text")
        review("rules/old.md")
        val moved = engine.move("rules/old.md", "rules/new.md", engine.read("rules/old.md")!!.revision, person)
        assertTrue(moved is WriteOutcome.Success, "$moved")
        writeAs(person, "rules/born.md", note("status: active\nreviewed_at: 2026-01-01T00:00:00Z\n", "born text"))
        assertEquals(
            listOf("rules/born.md", "rules/new.md").map { Finding(Kind.UNAPPROVED, it, untraceable) },
            unapproved(),
        )
        review("rules/new.md")
        assertEquals(listOf("rules/born.md"), unapproved().map { it.path })
    }

    @Test
    fun `an agent putting in text a person wrote only while the note was revoked is reported`() = runBlocking {
        val approved = approvedText("rules/a.md")
        edit(person, "rules/a.md", body = "rejected draft", status = "revoked")
        writeAs(person, "rules/a.md", approved)
        assertEquals(emptyList(), unapproved())
        edit(bot, "rules/a.md", body = "rejected draft")
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/a.md", changedAfter)), unapproved())
    }

    @Test
    fun `agent text that came in when a person moved the note away and back is reported`() = runBlocking {
        approvedText("rules/a.md")
        suspend fun move(from: String, to: String) {
            val out = engine.move(from, to, engine.read(from)!!.revision, person)
            assertTrue(out is WriteOutcome.Success, "$out")
        }
        move("rules/a.md", "drafts/a.md")
        edit(bot, "drafts/a.md", body = "agent text")
        move("drafts/a.md", "rules/a.md")
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/a.md", untraceable)), unapproved())
        review("rules/a.md")
        assertEquals(emptyList(), unapproved())
    }

    private suspend fun rename(from: String, to: String, author: Author) {
        val out = engine.moveWithLinks(from, to, engine.read(from)!!.revision, author).outcome
        assertTrue(out is WriteOutcome.Success, "$out")
    }

    @Test
    fun `a person renaming a linked note does not approve the agent text the link is in`() = runBlocking {
        write("foo.md", note("type: fact\n", "linked"))
        approvedText("rules/a.md")
        edit(bot, "rules/a.md", body = "agent text, see [[foo#Setup|the setup]]")
        val flagged = listOf(Finding(Kind.UNAPPROVED, "rules/a.md", changedAfter))
        assertEquals(flagged, unapproved())

        rename("foo.md", "bar.md", person)
        assertTrue("[[bar#Setup|the setup]]" in engine.read("rules/a.md")!!.text)
        assertEquals(flagged, unapproved())
        rename("bar.md", "docs/baz.md", person)
        assertTrue("[[docs/baz#Setup|the setup]]" in engine.read("rules/a.md")!!.text)
        assertEquals(flagged, unapproved())
        val out = engine.moveOut("docs/baz.md", engine.read("docs/baz.md")!!.revision, "other", "baz.md", person).outcome
        assertTrue(out is WriteOutcome.Success, "$out")
        assertTrue("[[other:baz#Setup|the setup]]" in engine.read("rules/a.md")!!.text)
        assertEquals(flagged, unapproved())

        review("rules/a.md")
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `a rename to any name the engine accepts does not approve agent text`() = runBlocking {
        val names = listOf("C# notes", "a|b", "x [draft]", "y]] z", "[[w", "two\nlines")
        for ((i, name) in names.withIndex()) {
            write("foo$i.md", note("type: fact\n", "linked $i"))
            approvedText("rules/a$i.md")
            edit(bot, "rules/a$i.md", body = "agent text $i, see [[foo$i#Setup|the setup]] and [[foo$i]], then stop")
            rename("foo$i.md", "$name.md", person)
            val text = engine.read("rules/a$i.md")!!.text
            assertTrue("see [[$name#Setup|the setup]] and [[$name]], then stop" in text, text)
        }
        val flagged = names.indices.map { Finding(Kind.UNAPPROVED, "rules/a$it.md", changedAfter) }
        assertEquals(flagged, unapproved())
    }

    @Test
    fun `a person editing the text around a link counts, changing only a link target does not`() = runBlocking {
        approvedText("rules/a.md")
        edit(bot, "rules/a.md", body = "agent text, see [[foo]] first")
        val flagged = listOf(Finding(Kind.UNAPPROVED, "rules/a.md", changedAfter))
        edit(person, "rules/a.md", body = "agent text, see [[bar]] first")
        assertEquals(flagged, unapproved())
        edit(person, "rules/a.md", body = "corrected text, see [[bar]] first")
        assertEquals(emptyList(), unapproved())

        // A person approving by hand and changing a link in the same commit is still an approval.
        provisional("rules/b.md", "other text, see [[foo]]")
        val byHand = engine.read("rules/b.md")!!.text.replace("[[foo]]", "[[bar]]")
            .replace("status: provisional", "status: active\nreviewed_at: 2026-01-01T00:00:00Z")
        writeAs(person, "rules/b.md", byHand)
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `a person renaming a linked note keeps an approval, an agent renaming it does not`() = runBlocking {
        write("foo.md", note("type: fact\n", "linked"))
        provisional("rules/a.md", "approved text, see [[foo]]")
        review("rules/a.md")
        rename("foo.md", "bar.md", person)
        rename("bar.md", "baz.md", person)
        assertTrue("[[baz]]" in engine.read("rules/a.md")!!.text)
        assertEquals(emptyList(), unapproved())
        rename("baz.md", "qux.md", bot)
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/a.md", changedAfter)), unapproved())
    }

    private val sync = Author("svod-sync", "sync@svod.localhost")

    private fun git(vararg args: String) {
        val (code, out) = dev.svod.engine.core.GitCli.run(engine.root, *args)
        assertEquals(0, code, out)
    }

    @Test
    fun `a decline an agent undid on another machine is reported after a sync merge`() = runBlocking {
        val approved = approvedText("rules/a.md")
        git("branch", "peer")
        review("rules/a.md", MemoryReview.Action.DECLINE)
        writeAs(bot, "rules/a.md", approved)
        val theirs = engine.head()!!
        // The peer never touched the note, so the merge has the same file as both parents and git log hides one side.
        git("checkout", "-q", "peer")
        write("other.md", note("type: fact\n", "other"))
        assertTrue(engine.applyMerge(emptyMap(), emptyList(), theirs, "sync: merge", sync) != null)
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/a.md", restoredByOther)), unapproved())
        review("rules/a.md")
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `a sync merge that keeps the approved text does not end the approval`() = runBlocking {
        provisional("rules/a.md", "approved text")
        git("branch", "peer")
        review("rules/a.md")
        val approved = engine.read("rules/a.md")!!.text
        val theirs = engine.head()!!
        git("checkout", "-q", "peer")
        Thread.sleep(1100) // commit times are whole seconds; the peer's edit must be the later one
        edit(bot, "rules/a.md", extra = "title: T\n")
        val merged = approved.replaceFirst("---\n", "---\ntitle: T\n").toByteArray()
        assertTrue(engine.applyMerge(mapOf("rules/a.md" to merged), emptyList(), theirs, "sync: merge", sync) != null)
        assertEquals(emptyList(), unapproved())
    }

    @Test
    fun `a crafted source path cannot add a person's commit to the history`() = runBlocking {
        val approved = approvedText("rules/a.md")
        val approval = engine.history("rules/a.md", 1).single().commit
        review("rules/a.md", MemoryReview.Action.DECLINE)
        assertTrue(engine.delete("rules/a.md", engine.read("rules/a.md")!!.revision, bot) is WriteOutcome.Success)
        // The move's commit message holds this path; split on these bytes it reads as one more commit, the approval.
        val crafted = "x\u001e$approval\u001fn\u001fe\u001f0\u001f.md"
        writeAs(bot, crafted, approved)
        val moved = engine.move(crafted, "rules/a.md", engine.read(crafted)!!.revision, bot)
        assertTrue(moved is WriteOutcome.Success, "$moved")
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/a.md", restoredByOther)), unapproved())
    }

    @Test
    fun `inactive, private and engine digest files are not reported and findings hold no text or names`() = runBlocking {
        provisional("rules/prov.md", "prov text")
        writeAs(bot, "rules/rev.md", note("status: revoked\n", "rev text"))
        writeAs(bot, "rules/sup.md", note("superseded_by: rules/x.md\n", "sup text"))
        writeAs(bot, "rules/exp.md", note("expires_at: ${now - 5}\n", "exp text"))
        writeAs(bot, "rules/priv.md", note("private: true\n", "priv text"))
        writeAs(Author.SYSTEM, "rules/index.md", "---\ngenerated: svod-folder-digest\n---\n\ndigest\n")
        writeAs(bot, "rules/fake.md", "---\ngenerated: svod-folder-digest\n---\n\nsecret words\n")

        val findings = unapproved()
        assertEquals(listOf(Finding(Kind.UNAPPROVED, "rules/fake.md", "no approval record")), findings)
        val text = findings.joinToString("\n") { "${it.path} ${it.detail}" }
        assertFalse("secret" in text || "bot" in text, text)
    }

    @Test
    fun `active rule notes expiring within 14 days are reported as expiring soon`() = runBlocking {
        val last = now + 14 * 86_400
        write("a.md", note("type: policy\nexpires_at: ${now + 1}\n", "one"))
        write("b.md", note("type: preference\nexpires_at: $last\n", "two"))
        write("c.md", note("type: procedure\nexpires_at: $last\n", "three"))
        write("later.md", note("type: policy\nexpires_at: ${last + 1}\n", "four"))
        write("edge.md", note("type: policy\nexpires_at: $now\n", "five"))
        fun expires(at: Long) = "expires ${java.time.Instant.ofEpochSecond(at)}"
        assertEquals(
            listOf(
                Finding(Kind.EXPIRED, "edge.md", "expired ${java.time.Instant.ofEpochSecond(now)}"),
                Finding(Kind.EXPIRING_SOON, "a.md", expires(now + 1)),
                Finding(Kind.EXPIRING_SOON, "b.md", expires(last)),
                Finding(Kind.EXPIRING_SOON, "c.md", expires(last)),
            ),
            lint(),
        )
    }

    @Test
    fun `only active, non-private rule notes can be expiring soon, and it is a warning`() = runBlocking {
        val soon = "expires_at: ${now + 100}\n"
        write("revoked.md", note("type: policy\nstatus: revoked\n$soon", "one"))
        write("provisional.md", note("type: policy\nstatus: provisional\n$soon", "two"))
        write("superseded.md", note("type: policy\nsuperseded_by: other.md\n$soon", "three"))
        write("expired.md", note("type: policy\nexpires_at: ${now - 100}\n", "four"))
        write("private.md", note("type: policy\nprivate: true\n$soon", "five"))
        write("messy/draft.md", note("type: policy\n$soon", "six"))
        write("forever.md", note("type: policy\n", "seven"))
        write("fact.md", note("type: fact\n$soon", "eight"))
        write("episode.md", note("type: episode\n$soon", "nine"))
        write("untyped.md", note(soon, "ten"))
        assertEquals(listOf(Kind.EXPIRED to "expired.md"), lint().map { it.kind to it.path })
        assertEquals("expiring-soon", VaultLint.label(Kind.EXPIRING_SOON))
        assertEquals("warn", VaultLint.level(Kind.EXPIRING_SOON))
        assertEquals("renew expires_at, or let the note lapse on purpose", VaultLint.fix(Kind.EXPIRING_SOON))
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

    @Test
    fun `contradicts is read as a path, a bare name or a link`() = runBlocking {
        write("x/b.md", note("type: fact\nstatus: revoked\n"))
        for ((i, form) in listOf("x/b.md", "x/b", "b", "\"[[x/b]]\"", "[[x/b]]", "\"[[b|the old one]]\"").withIndex()) {
            write("a$i.md", note("type: fact\ncontradicts: $form\n", "body $i"))
        }
        assertEquals(emptyList(), lint())
        write("gone.md", note("type: fact\ncontradicts: \"[[y/b]]\"\n", "gone"))
        assertTrue(Finding(Kind.DANGLING_CONTRADICTS, "gone.md", "contradicts y/b (missing)") in lint())
    }

    @Test
    fun `two active notes that contradict through a link are unresolved`() = runBlocking {
        write("a.md", note("type: fact\ncontradicts: \"[[b]]\"\n", "one"))
        write("b.md", note("type: fact\n", "two"))
        assertEquals(listOf(Finding(Kind.UNRESOLVED_CONTRADICTION, "a.md", "contradicts b.md (both active)")), lint())
    }
}
