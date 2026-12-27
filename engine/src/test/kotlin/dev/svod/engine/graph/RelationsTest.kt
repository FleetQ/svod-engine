package dev.svod.engine.graph

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The memory fields that name another note: read in every form, and rewritten when that note moves. */
class RelationsTest {

    private val paths = setOf("memory/fact/old.md", "memory/fact/very/old2.md", "memory/fact/my old.md", "a.md")

    private fun move(text: String, to: String = "archive/new.md", qualifier: String? = null) =
        LinkRewriter(paths).rewrite(text, "memory/fact/old.md", to, qualifier).first

    private fun fm(lines: String, body: String = "Body.\n") = "---\ntype: fact\n$lines\ncreated: 2026-09-01T10:00:00Z # when\n---\n$body"

    @Test
    fun `targets reads a path, a link and lists of both`() {
        assertEquals(listOf("a/b.md"), Relations.targets(" a/b.md "))
        assertEquals(listOf("a/b"), Relations.targets("[[a/b|Label]]"))
        assertEquals(listOf("a/b"), Relations.targets("[[a/b#Part]]"))
        assertEquals(listOf("a/b"), Relations.targets(listOf(listOf("a/b|Label")))) // unquoted [[a/b|Label]]
        assertEquals(listOf("a.md", "b"), Relations.targets(listOf("a.md", "[[b]]")))
        assertEquals(emptyList(), Relations.targets(null))
        assertEquals(emptyList(), Relations.targets(""))
    }

    @Test
    fun `a bare name resolves by file name, a path with the wrong folder does not`() {
        val r = LinkResolver(setOf("x/old.md", "c#1.md"))
        assertEquals("x/old.md", r.resolveRelation("old"))
        assertEquals("x/old.md", r.resolveRelation("x/old"))
        assertEquals("c#1.md", r.resolveRelation("c#1.md"))
        assertNull(r.resolveRelation("y/old.md"))
        assertNull(r.resolveRelation("y\\old.md"))
        assertNull(r.resolvePath("old"))
        assertEquals("x/old.md", r.resolvePath("x/old"))
        assertNull(LinkResolver(setOf("x/old.md", "y/old.md")).resolveRelation("old"))
    }

    @Test
    fun `every way to write a plain path follows the move and nothing else changes`() {
        for ((before, after) in listOf(
            "contradicts: memory/fact/old.md" to "contradicts: archive/new.md",
            "supersedes: memory/fact/old" to "supersedes: archive/new",
            "superseded_by:   'memory/fact/old.md'  # why" to "superseded_by:   'archive/new.md'  # why",
            "supersededBy: \"memory/fact/old.md\"" to "supersededBy: \"archive/new.md\"",
            "contradicts: old" to "contradicts: new",
            "contradicts: old.md" to "contradicts: new.md",
            "contradicts:\n  - a.md\n  - memory/fact/old.md" to "contradicts:\n  - a.md\n  - archive/new.md",
            "contradicts:\n- 'memory/fact/old.md'" to "contradicts:\n- 'archive/new.md'",
            "contradicts: [a.md, memory/fact/old.md, 'memory/fact/old']" to "contradicts: [a.md, archive/new.md, 'archive/new']",
            "contradicts: [memory/fact/old.md] # see [x]" to "contradicts: [archive/new.md] # see [x]",
            "contradicts: [a.md,\n  memory/fact/old.md]" to "contradicts: [a.md,\n  archive/new.md]",
            "contradicts:\n  memory/fact/old.md" to "contradicts:\n  archive/new.md",
            "contradicts: >- # why\n  memory/fact/old.md\nsupersedes: old" to "contradicts: >- # why\n  archive/new.md\nsupersedes: new",
            "contradicts: |\n  memory/fact/old.md" to "contradicts: |\n  archive/new.md",
            "contradicts: !!str # why\n  memory/fact/old.md" to "contradicts: !!str # why\n  archive/new.md",
            "contradicts: !!str # c\n${"  # c\n".repeat(20_000)}  memory/fact/old.md" to "contradicts: !!str # c\n${"  # c\n".repeat(20_000)}  archive/new.md",
            "2024: x\non: push\ncontradicts: memory/fact/old.md" to "2024: x\non: push\ncontradicts: archive/new.md",
            "\"contradicts\": memory/fact/old.md" to "\"contradicts\": archive/new.md",
            "title: \uD83D\uDE80 go\ncontradicts: memory/fact/old.md" to "title: \uD83D\uDE80 go\ncontradicts: archive/new.md",
            "contradicts: \"[[memory/fact/old]]\"" to "contradicts: \"[[archive/new]]\"",
            "contradicts: [[memory/fact/old]]" to "contradicts: [[archive/new]]",
        )) {
            assertEquals(fm(after), move(fm(before)))
            assertEquals(fm(after).replace("\n", "\r\n"), move(fm(before).replace("\n", "\r\n")))
        }
    }

    @Test
    fun `other paths, other keys, the body and broken YAML are left alone`() {
        for (text in listOf(
            fm("contradicts: memory/fact/very/old2.md"),
            fm("contradicts: memory/fact/my old.md"),
            fm("contradicts: x/memory/fact/old.md"),
            fm("source: memory/fact/old.md\nfiles:\n  - memory/fact/old.md"),
            fm("subject: s", "contradicts: memory/fact/old.md\n"),
            fm("contradicts: memory/fact/old.md\nbad: [unclosed"),
            "contradicts: memory/fact/old.md\n",
        )) assertEquals(text to false, LinkRewriter(paths).rewrite(text, "memory/fact/old.md", "archive/new.md"))
    }

    @Test
    fun `a new path is quoted when YAML needs it, and Cyrillic works`() {
        assertEquals(fm("contradicts: 'a: b #1.md'"), move(fm("contradicts: memory/fact/old.md"), "a: b #1.md"))
        assertEquals(fm("contradicts: 'it''s.md'"), move(fm("contradicts: 'memory/fact/old.md'"), "it's.md"))
        assertEquals(fm("contradicts: ['a, b.md']"), move(fm("contradicts: [memory/fact/old.md]"), "a, b.md"))
        assertEquals(fm("contradicts: \u0430\u0440\u0445\u0438\u0432/\u0441\u0442\u0430\u0440\u043e.md"), move(fm("contradicts: memory/fact/old.md"), "\u0430\u0440\u0445\u0438\u0432/\u0441\u0442\u0430\u0440\u043e.md"))
    }

    @Test
    fun `a move to another vault writes the qualified path`() {
        assertEquals(fm("contradicts: work:archive/new.md"), move(fm("contradicts: memory/fact/old.md"), qualifier = "work"))
        assertEquals(fm("contradicts: work:archive/new"), move(fm("contradicts: old"), qualifier = "work"))
    }

    @Test
    fun `a list that holds itself neither throws nor hides the other targets`() {
        for (x in listOf("x: &a [*a]", "x: &a {k: *a}", "supersedes: &a [*a, *a]")) {
            val text = fm("$x\ncontradicts: memory/fact/old.md", "[[memory/fact/old]]\n")
            assertEquals(text.replace("memory/fact/old", "archive/new"), move(text))
        }
    }

    @Test
    fun `a very long value does not break the move of another note`() {
        for (q in listOf("'", "\"", "")) {
            val long = q + "a".repeat(100_000) + q
            for (v in listOf(long, "[$long]")) assertEquals(fm("contradicts: $v") to false, LinkRewriter(paths).rewrite(fm("contradicts: $v"), "memory/fact/old.md", "x.md"))
        }
    }

    @Test
    fun `a bare name becomes the path when another note already has the new file name`() {
        for (other in listOf("x/Setup.md", "setup.md")) {
            val rw = LinkRewriter(setOf("p/deploy.md", other))
            assertEquals(
                fm("supersedes: q/setup\ncontradicts: \"[[q/setup]]\"", "[[q/setup|s]]\n"),
                rw.rewrite(fm("supersedes: deploy\ncontradicts: \"[[deploy]]\"", "[[deploy|s]]\n"), "p/deploy.md", "q/setup.md").first,
            )
        }
        val sameName = LinkRewriter(setOf("p/deploy.md")).rewrite(fm("supersedes: deploy"), "p/deploy.md", "q/deploy.md")
        assertEquals(fm("supersedes: deploy"), sameName.first)
    }

    private fun named(text: String) = Relations.of(text).map { it.name to it.target }

    @Test
    fun `a memory field in any form and any other field holding a link are relations`() {
        assertEquals(
            listOf("contradicts" to "a/b.md", "supersedes" to "c", "blocked_by" to "x/y", "people" to "ann", "people" to "bob", "area" to "ops"),
            named(
                "---\ntype: fact\ncontradicts: a/b.md\nsupersedes: \"[[c|old]]\"\nblocked_by: \"[[x/y#part]]\"\n" +
                    "people:\n  - \"[[ann]]\"\n  - [[bob]]\narea: [[ops]]\n---\nsee [[body]]\n",
            ),
        )
    }

    @Test
    fun `plain text, real nested lists, the body and unreadable or private notes give no relations`() {
        for (fm in listOf("source: a/b.md", "matrix: [[1, 2], [3, 4]]", "matrix: [[a, b]]", "tags: [a, b]", "contradicts: x.md\nbad: [open", "contradicts: x.md\nprivate: true")) {
            assertEquals(emptyList(), named("---\n$fm\n---\n[[body]]\n"), fm)
        }
        assertEquals(emptyList(), named("contradicts: x.md\n"))
        assertEquals(listOf("contradicts" to "x.md"), named("---\n2024: \"[[y]]\"\non: push\ncontradicts: x.md\n---\n"))
        assertEquals(listOf("contradicts" to "x.md"), named("---\nloop: &a [*a, *a]\ncontradicts: x.md\n---\n"))
        assertEquals(listOf("a" to "seen"), named("---\na: \"[[seen]] <private>[[secret]]</private>\"\n---\n"))
    }
}
