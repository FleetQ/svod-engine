package dev.svod.engine.sync

import dev.svod.engine.index.MarkdownChunker
import kotlin.test.Test
import kotlin.test.assertTrue

class FrontmatterMergeTest {

    private fun merged(o: FrontmatterMerge.Outcome): String {
        assertTrue(o is FrontmatterMerge.Outcome.Merged, "expected Merged, got $o")
        return (o as FrontmatterMerge.Outcome.Merged).content
    }

    @Test
    fun `non-overlapping body edits merge cleanly`() {
        val base = "# Note\nalpha\nbeta\ngamma\n"
        val ours = "# Note\nALPHA\nbeta\ngamma\n"
        val theirs = "# Note\nalpha\nbeta\nGAMMA\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        assertTrue("ALPHA" in c && "GAMMA" in c && "beta" in c, c)
    }

    @Test
    fun `frontmatter key added on one side is kept`() {
        val base = "---\ntitle: Note\n---\nbody\n"
        val ours = "---\ntitle: Note\nstatus: draft\n---\nbody\n"
        val theirs = "---\ntitle: Note\n---\nbody\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        assertTrue("status: draft" in c, c)
        assertTrue("title: Note" in c, c)
    }

    @Test
    fun `tag lists union`() {
        val base = "---\ntags: [a]\n---\nbody\n"
        val ours = "---\ntags: [a, b]\n---\nbody\n"
        val theirs = "---\ntags: [a, c]\n---\nbody\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        assertTrue("a" in c && "b" in c && "c" in c, "union of tags: $c")
    }

    @Test
    fun `scalar changed differently on both sides conflicts`() {
        val base = "---\ntitle: Original\n---\nbody\n"
        val ours = "---\ntitle: Mine\n---\nbody\n"
        val theirs = "---\ntitle: Theirs\n---\nbody\n"
        val o = FrontmatterMerge.merge(base, ours, theirs)
        assertTrue(o is FrontmatterMerge.Outcome.Conflict, "expected Conflict, got $o")
        assertTrue((o as FrontmatterMerge.Outcome.Conflict).reasons.any { it.contains("title") })
    }

    @Test
    fun `conflicting body line edits conflict`() {
        val base = "# H\nthe shared line\n"
        val ours = "# H\nMY version of the line\n"
        val theirs = "# H\nTHEIR version of the line\n"
        val o = FrontmatterMerge.merge(base, ours, theirs)
        assertTrue(o is FrontmatterMerge.Outcome.Conflict, "expected Conflict, got $o")
        // both sides preserved for a 3-way merge UI
        val cf = o as FrontmatterMerge.Outcome.Conflict
        assertTrue("MY version" in cf.ours && "THEIR version" in cf.theirs)
    }

    @Test
    fun `cyrillic frontmatter and body merge`() {
        val base = "---\nзаглавие: Заметка\nтеги: [кот]\n---\n# Кот\nпервая строка\nвторая строка\nтретья строка\n"
        val ours = "---\nзаглавие: Заметка\nтеги: [кот, дом]\n---\n# Кот\nпервая строка (громко)\nвторая строка\nтретья строка\n"
        val theirs = "---\nзаглавие: Заметка\nтеги: [кот, сон]\n---\n# Кот\nпервая строка\nвторая строка\nтретья строка (тихо)\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        assertTrue("дом" in c && "сон" in c, "Cyrillic tag union: $c")
        assertTrue("громко" in c && "тихо" in c, "Cyrillic body merge: $c")
    }

    @Test
    fun `new file on both sides without base - identical merges, different conflicts`() {
        // base null (file created independently on both)
        val same = FrontmatterMerge.merge(null, "# A\nshared\n", "# A\nshared\n")
        assertTrue(same is FrontmatterMerge.Outcome.Merged)
        val diff = FrontmatterMerge.merge(null, "# A\nmine\n", "# A\ntheirs\n")
        assertTrue(diff is FrontmatterMerge.Outcome.Conflict)
    }

    @Test
    fun `a two-sided frontmatter merge keeps key order and unquoted dates and instants as written`() {
        val base = "---\ntitle: Note\nday: 2026-09-01\nat: 2026-09-01T10:00:00Z\nzeta: 1\nalpha: 2\n---\nbody\n"
        val ours = "---\ntitle: Note\nday: 2026-09-01\nat: 2026-09-01T10:00:00Z\nzeta: 1\nalpha: 3\n---\nbody\n"
        val theirs = "---\ntitle: Note\nday: 2026-09-01\nat: 2026-09-01T10:00:00Z\nzeta: 9\nalpha: 2\nbeta: new\n---\nbody\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("---\ntitle: Note\nday: 2026-09-01\nat: 2026-09-01T10:00:00Z\nzeta: 9\nalpha: 3\nbeta: new\n---\nbody\n", c)
    }

    // ---- section-by-section retry when the line merge conflicts ----

    private fun assertConflict(o: FrontmatterMerge.Outcome) =
        assertTrue(o is FrontmatterMerge.Outcome.Conflict, "expected Conflict, got $o")

    @Test
    fun `both sides add a different new section at the end merge cleanly`() {
        val base = "# N\n## A\na\n"
        val ours = base + "## B\nb\n"
        val theirs = base + "## C\nc\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("# N\n## A\na\n## B\nb\n## C\nc\n", c)
    }

    @Test
    fun `appending to a section while the other side inserts a new section right after it merges`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\na2\n## B\nb\n"
        val theirs = "## A\na\n## New\nn\n## B\nb\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("## A\na\na2\n## New\nn\n## B\nb\n", c)
    }

    @Test
    fun `section merge keeps frontmatter merge and preamble`() {
        val base = "---\ntags: [a]\n---\nintro line\n# N\n## A\na\n"
        val ours = "---\ntags: [a, b]\n---\nintro line\n# N\n## A\na\n## B\nb\n"
        val theirs = "---\ntags: [a, c]\n---\nintro line\n# N\n## A\na\n## C\nc\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        assertTrue(Regex("tags:\\s*\\n- a\\n- b\\n- c").containsMatchIn(c), "tag union: $c")
        kotlin.test.assertEquals(1, Regex("intro line").findAll(c).count(), c)
        assertTrue(c.endsWith("---\nintro line\n# N\n## A\na\n## B\nb\n## C\nc\n"), c)
    }

    @Test
    fun `a new section on one side and an edit in another section on the other side merge`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\n## B\nb2\n## X\nx\n"
        val theirs = "## A\na\n## B\nb\n## Y\ny\n"
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("## A\na\n## B\nb2\n## X\nx\n## Y\ny\n", c)
    }

    @Test
    fun `same line edited differently inside one section still conflicts`() {
        val base = "## A\nshared\n## B\nb\n"
        val ours = "## A\nmine\n## B\nb\n## X\nx\n"
        val theirs = "## A\ntheirs\n## B\nb\n## Y\ny\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
    }

    @Test
    fun `a section deleted on one side and edited on the other conflicts`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\n"
        val theirs = "## A\na\n## B\nb changed\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
    }

    @Test
    fun `a heading renamed on one side while the other side deletes the section conflicts`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\n## B renamed\nb\n"
        val theirs = "## A\na\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
        assertConflict(FrontmatterMerge.merge(base, theirs, ours))
    }

    @Test
    fun `a heading demoted on one side while the other side deletes the section conflicts`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\nB\nb\n"
        val theirs = "## A\na\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
        assertConflict(FrontmatterMerge.merge(base, theirs, ours))
    }

    @Test
    fun `malformed frontmatter on one side keeps the line-merge conflict`() {
        val base = "---\nx: 1\n---\n# N\n## A\na\n"
        val ours = "---\ntags: [a\n---\n# N\n## A\na\n## B\nb\n"
        val theirs = "---\nx: 1\ny: 2\n---\n# N\n## A\na\n## C\nc\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
        assertConflict(FrontmatterMerge.merge(base, theirs, ours))
    }

    @Test
    fun `a merge never makes a private note with unreadable frontmatter public`() {
        val base = "---\ntitle: a: b\nprivate: true\n---\nbody\n"
        val tagged = "---\ntags: [n]\n---\n" + base
        val body = base.replace("body", "other body")
        assertConflict(FrontmatterMerge.merge(base, tagged, body))
        assertConflict(FrontmatterMerge.merge(base, body, tagged))
        // An edit that leaves the block on top, and a repaired block, still merge.
        assertTrue(MarkdownChunker.isPrivateNote(merged(FrontmatterMerge.merge(base, base, body))))
        val repaired = "---\ntitle: ab\nprivate: true\n---\nbody\n"
        assertTrue(MarkdownChunker.isPrivateNote(merged(FrontmatterMerge.merge(base, repaired, repaired))))
    }

    @Test
    fun `a block that is valid YAML without keys survives a two-sided merge`() {
        for (block in listOf("---\njust a line\n---\n", "---\n- a\n- b\n---\n", "---\n# My heading\n---\n", "---\n1: a\n---\n")) {
            val base = block + "one\ntwo\nthree\nfour\nfive\n"
            val both = merged(FrontmatterMerge.merge(base, base.replace("one", "ONE"), base.replace("five", "FIVE")))
            kotlin.test.assertEquals(block + "ONE\ntwo\nthree\nfour\nFIVE\n", both)
            val tagged = "---\ntags: [n]\n---\n"
            val headed = merged(FrontmatterMerge.merge(base, tagged + base, base.replace("five", "FIVE")))
            assertTrue(block in headed && "FIVE" in headed && MarkdownChunker.parse(headed).tags == listOf("n"), headed)
        }
    }

    @Test
    fun `a merge never makes a private note with a key that is not text public`() {
        val body = "one\ntwo\nthree\nfour\nfive\n"
        for (key in listOf("1: a", "~: a", "on: a", "Private: yes\n1: a")) {
            val private = "---\nprivate: true\n---\n$body"
            val odd = "---\n$key\nprivate: true\n---\n$body"
            for ((base, ours, theirs) in listOf(
                Triple(private, odd, "---\nprivate: true\ntitle: x\n---\n$body"),
                Triple("---\nstatus: active\n---\n$body", odd, "---\nstatus: active\ntags: [n]\n---\n$body"),
                Triple(odd, odd.replace("one", "ONE"), "---\ntags: [n]\n---\n$odd"),
            )) for (o in listOf(FrontmatterMerge.merge(base, ours, theirs), FrontmatterMerge.merge(base, theirs, ours))) {
                assertTrue(o !is FrontmatterMerge.Outcome.Merged || MarkdownChunker.isPrivateNote(o.content), "$key: $o")
            }
        }
    }

    @Test
    fun `two private sides that each drop another spelling of the key conflict`() {
        fun note(keys: String) = "---\n$keys\n---\nbody\n"
        assertConflict(FrontmatterMerge.merge(note("PRIVATE: yes\nPrivate: true"), note("Private: true"), note("PRIVATE: yes")))
    }

    @Test
    fun `duplicate headings fall back to the line-merge conflict`() {
        val base = "## A\nx\n## A\ny\n"
        val ours = base + "## B\nb\n"
        val theirs = base + "## C\nc\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
    }

    @Test
    fun `heading-like lines inside a code block are not section boundaries`() {
        val base = "## A\n```\n## not a heading\n```\n"
        val ours = base + "## B\nb\n"
        val theirs = "## A\n```\n## not a heading\nchanged\n```\n## C\nc\n"
        // theirs edits inside the fence of A and appends C; ours appends B → A is one section changed only by theirs
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("## A\n```\n## not a heading\nchanged\n```\n## B\nb\n## C\nc\n", c)
    }

    @Test
    fun `a tilde line inside a backtick fence does not close it`() {
        val base = "## A\n```\n~~~\n## X\n```\n"
        val ours = base + "## B\nb\n"
        val theirs = base + "## C\nc\n"
        // "## X" sits inside the code block; were it a section, B and C would land inside the fence
        val c = merged(FrontmatterMerge.merge(base, ours, theirs))
        kotlin.test.assertEquals("## A\n```\n~~~\n## X\n```\n## B\nb\n## C\nc\n", c)
    }

    @Test
    fun `unrelated notes created at one path on both sides still conflict`() {
        assertConflict(FrontmatterMerge.merge(null, "# Shopping\nmilk\n", "# Ideas\nfoo\n"))
    }

    @Test
    fun `sections reordered on theirs side keep the conflict instead of losing the reorder`() {
        val base = "## A\na\n## B\nb\n"
        val ours = "## A\na\n## B\nb\n## X\nx\n"
        val theirs = "## B\nb\n## A\na\n## Y\ny\n"
        assertConflict(FrontmatterMerge.merge(base, ours, theirs))
    }
}
