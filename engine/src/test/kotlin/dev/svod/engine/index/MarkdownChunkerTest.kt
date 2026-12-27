package dev.svod.engine.index

import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarkdownChunkerTest {

    @Test
    fun `parses frontmatter, tags, dates and heading-level chunks`() {
        val doc = MarkdownChunker.parse(
            """
            ---
            title: Test Note
            tags: [alpha, beta]
            created: 2024-05-01
            ---
            intro paragraph
            # First
            content of first
            ## Sub
            nested content
            # Second
            content of second
            """.trimIndent()
        )

        assertEquals("Test Note", doc.title)
        assertEquals(listOf("alpha", "beta"), doc.tags)
        assertEquals(LocalDate.parse("2024-05-01").atStartOfDay(ZoneOffset.UTC).toEpochSecond(), doc.created)

        // preamble + First + Sub + Second
        assertEquals(4, doc.chunks.size)
        assertEquals(listOf("", "First", "Sub", "Second"), doc.chunks.map { it.heading })
        assertTrue(doc.chunks[0].text.contains("intro paragraph"))
    }

    @Test
    fun `unchanged section keeps a stable content hash`() {
        val v1 = MarkdownChunker.parse("# A\nalpha\n# B\nbeta")
        val v2 = MarkdownChunker.parse("# A\nalpha\n# B\nBETA CHANGED")
        // A is byte-identical across versions; B changed
        assertEquals(v1.chunks[0].contentHash, v2.chunks[0].contentHash)
        assertTrue(v1.chunks[1].contentHash != v2.chunks[1].contentHash)
    }

    @Test
    fun `an oversized section is split into budget-sized chunks without losing content`() {
        val big = "word ".repeat(1000) // ~5000 chars, well over the per-chunk budget
        val doc = MarkdownChunker.parse("# Big\n$big")
        assertTrue(doc.chunks.size > 1, "an oversized section splits into multiple chunks")
        assertTrue(doc.chunks.all { it.heading == "Big" }, "each sub-chunk keeps the section heading")
        assertTrue(doc.chunks.all { it.text.length <= 2000 }, "each chunk stays within the char budget")
        val joined = doc.chunks.joinToString(" ") { it.text }
        assertEquals(1000, Regex("\\bword\\b").findAll(joined).count(), "no words dropped across the split")
    }

    @Test
    fun `a small section is not split`() {
        assertEquals(1, MarkdownChunker.parse("# H\nshort body").chunks.size)
    }

    @Test
    fun `a single token longer than the budget is hard-cut, not dropped`() {
        val giant = "x".repeat(5000) // e.g. a base64 blob or URL with no whitespace
        val doc = MarkdownChunker.parse("# G\n$giant")
        assertTrue(doc.chunks.size > 1)
        assertTrue(doc.chunks.all { it.text.length <= 2000 })
        assertEquals(5000, doc.chunks.sumOf { it.text.count { ch -> ch == 'x' } }, "every char preserved")
    }

    @Test
    fun `comma-separated tag string is supported`() {
        val doc = MarkdownChunker.parse("---\ntags: alpha, beta, gamma\n---\nbody")
        assertEquals(listOf("alpha", "beta", "gamma"), doc.tags)
    }

    @Test
    fun `malformed frontmatter does not break parsing`() {
        val doc = MarkdownChunker.parse("---\n: : : not yaml : :\n---\n# H\nbody")
        assertEquals(listOf("H"), doc.chunks.map { it.heading })
    }

    @Test
    fun `private frontmatter yields no chunks but keeps the raw body intact`() {
        val raw = "---\nprivate: true\n---\n# Secret\ntop secret body"
        val doc = MarkdownChunker.parse(raw)
        assertTrue(doc.private, "private:true is detected")
        assertEquals(emptyList(), doc.chunks, "a private note produces no indexable chunks")
        assertTrue(doc.body.contains("top secret body"), "raw body is preserved (source of truth untouched)")
    }

    @Test
    fun `a private line still counts when the rest of the frontmatter is not valid YAML`() {
        fun note(vararg lines: String, eol: String = "\n") = (listOf("---") + lines + listOf("---", "# T", "body")).joinToString(eol)
        val broken = "title: a: b"
        for (line in listOf("private: true", "private: True", "private: 'yes'", "\"private\": on", "private: true # why", "private:true", "\tprivate: true", "Private: true", "PRIVATE: yes")) {
            for (eol in listOf("\n", "\r\n")) for (raw in listOf(note(broken, line, eol = eol), note(line, broken, eol = eol))) {
                assertTrue(MarkdownChunker.isPrivateNote(raw), raw)
                val doc = MarkdownChunker.parse(raw)
                assertTrue(doc.private && doc.chunks.isEmpty(), raw)
            }
        }
        assertTrue(MarkdownChunker.isPrivateNote(note("private:true")), "a block that is YAML but not a map")
        // Not marked private: the note must stay searchable.
        for (line in listOf("private: false", "private:", "# private: true", "not-private: true", "private: true story", "status: active")) {
            val doc = MarkdownChunker.parse(note(broken, line))
            assertTrue(!doc.private && doc.chunks.isNotEmpty(), line)
        }
        assertTrue(!MarkdownChunker.isPrivateNote("---\ntitle: a: b\n---\nprivate: true\n"), "a line in the body does not count")
        assertTrue(!MarkdownChunker.isPrivateNote("---\ntitle: ok\ndescription: |\n  private: true\n---\nbody"), "valid YAML decides by its own key")
    }

    @Test
    fun `the private key counts in any letter case`() {
        for (key in listOf("private", "Private", "PRIVATE")) {
            assertTrue(MarkdownChunker.isPrivateNote("---\ntitle: ok\n$key: true\n---\nbody"), key)
            assertTrue(MarkdownChunker.parse("---\n$key: 'yes'\n---\nbody").chunks.isEmpty(), key)
            assertTrue(!MarkdownChunker.isPrivateNote("---\n$key: false\n---\nbody"), key)
        }
        assertTrue(MarkdownChunker.isPrivateNote("---\nprivate: false\nPrivate: true\n---\nbody"), "in doubt it is private")
        assertTrue(!MarkdownChunker.isPrivateNote("---\n1: a\nnull: b\nprivately: true\n---\nbody"), "keys that are no text")
    }

    @Test
    fun `private spans are stripped from chunks but not from the raw body`() {
        val doc = MarkdownChunker.parse("# H\nvisible before <private>SECRET_SPAN</private> visible after")
        assertTrue(doc.chunks.none { it.text.contains("SECRET_SPAN") }, "span content never enters a chunk")
        assertTrue(doc.chunks.any { it.text.contains("visible before") && it.text.contains("visible after") }, "surrounding text stays")
        assertTrue(doc.body.contains("SECRET_SPAN"), "the raw body keeps the span (committed bytes unchanged)")
    }

    @Test
    fun `stripPrivateSpans removes multiline and multiple spans, case-insensitively`() {
        val stripped = MarkdownChunker.stripPrivateSpans("a<private>x\ny</private>b<PRIVATE>z</PRIVATE>c")
        assertEquals("abc", stripped)
    }

    @Test
    fun `every case variant the regex accepts is still stripped and masked`() {
        // The tag pre-check must not skip what PRIVATE_SPAN matches. `ı` and `İ` fold to `i` only under
        // Unicode case rules, which is what a lowercase()-and-contains shortcut would get wrong.
        for (tag in listOf("<PrIvAtE>", "<prıvate>", "<prİvate>")) {
            assertEquals("ab", MarkdownChunker.stripPrivateSpans("a${tag}SECRET</private>b"), tag)
            assertEquals("a\nb", MarkdownChunker.maskPrivateSpans("a${tag}SE\nCRET</private>b"), tag)
        }
        assertEquals("x", MarkdownChunker.stripPrivateSpans("x<private>"), "a tag that ends the text")
    }

    @Test
    fun `text without an opening tag comes back unchanged`() {
        val text = "a <b>bold</b> <privat> < private> <private </private> <\n<"
        assertEquals(text, MarkdownChunker.stripPrivateSpans(text))
        assertEquals(text, MarkdownChunker.maskPrivateSpans(text))
    }

    @Test
    fun `an unclosed private tag hides everything after it`() {
        // A typo or a half-finished edit must fail closed: before, the missing </private> meant no match
        // at all, and the whole tail reached the index, context_pack and graph prompts.
        assertEquals("abc", MarkdownChunker.stripPrivateSpans("a<private>x</private>bc<private>SECRET\ntail"))
        val doc = MarkdownChunker.parse("# H\nvisible\n<private>\nSECRET_UNCLOSED\nmore")
        assertTrue(doc.chunks.none { it.text.contains("SECRET_UNCLOSED") || it.text.contains("more") }, "the unclosed tail never enters a chunk")
        assertTrue(doc.chunks.any { it.text.contains("visible") }, "text before the tag stays")
    }

    @Test
    fun `maskPrivateSpans keeps the line count of closed and unclosed spans`() {
        val raw = "one\n<private>a\nb</private>\nfour\n<private>c\nd\ne"
        val masked = MarkdownChunker.maskPrivateSpans(raw)
        assertEquals(raw.lines().size, masked.lines().size)
        assertEquals("four", masked.lines()[3])
        assertTrue(listOf("a", "b", "c", "d", "e").none { secret -> masked.lines().any { it == secret || it.contains("<private>") } })
    }

    private val doubling = "a0: &a0 [x]\n" + (1..24).joinToString("\n") { "a$it: &a$it [*a${it - 1}, *a${it - 1}]" }
    private val longText = "s: &s ${"x".repeat(200_000)}\na0: &a0 [*s, *s]\n" +
        (1..13).joinToString("\n") { "a$it: &a$it [*a${it - 1}, *a${it - 1}]" }

    @Test
    fun `a field that holds itself or explodes through aliases is left out, the fields beside it are read`() {
        for ((fm, gone) in listOf("tags: &a [[*a]]" to "tags", "type: &a {k: *a}" to "type", "x: &a [*a]" to "x", doubling to "a24", longText to "a13", "$longText\n? *a13\n: v" to "a13")) {
            val doc = MarkdownChunker.parse("---\nstatus: revoked\n$fm\nsuperseded_by: z.md\n---\nbody\n")
            assertTrue(gone !in doc.frontmatter, gone)
            assertTrue((doc.frontmatter as Map<*, *>).keys.all { it is String }, gone)
            assertEquals(listOf<Any?>("revoked", "z.md", "body\n"), listOf(doc.status, doc.supersededBy, doc.body), gone)
        }
        val shared = MarkdownChunker.parse("---\nbase: &b shared\ntype: *b\nl: &l [x]\nm: *l\n---\n")
        assertEquals(listOf<Any?>("shared", listOf("x")), listOf(shared.type, shared.frontmatter["m"]))
    }

    @Test
    fun `a private note stays private beside a field that holds itself, however it says so`() {
        for (private in listOf(
            "private: true", "private: &p true", "private: !!bool true", "t: &t true\nprivate: *t", "? private\n: true",
            "private:\n  true", "private: >-\n  true", "b: &b {private: true}\n<<: *b",
        )) {
            val raw = "---\nx: &a [*a]\n$private\n---\nsecret\n"
            assertTrue(MarkdownChunker.isPrivateNote(raw) && MarkdownChunker.parse(raw).let { it.private && it.chunks.isEmpty() }, private)
        }
    }

    @Test
    fun `a large field without an alias is read, also when the text has an asterisk`() {
        val paths = (1..40_000).joinToString("\n") { "  - some/folder/*/note-number-$it.md" }
        val doc = MarkdownChunker.parse("---\npaths:\n$paths\ntext: \"${"a *word* ".repeat(150_000)}\"\nstatus: active\n---\n")
        assertEquals(setOf("paths", "text", "status"), doc.frontmatter.keys)
        assertEquals(40_000, (doc.frontmatter["paths"] as List<*>).size)
    }
}
