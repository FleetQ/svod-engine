package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.graph.LinkGraph
import dev.svod.engine.graph.Relations
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.migrate.ClaudeMemoryImport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.function.Executable
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One list of frontmatter that has broken a reader or a writer before, run through the main ones: parsing, indexing, relations,
 * the link graph, lint and the review queue; a move, a move out, approval, retiring the superseded note and the Claude import.
 * The writers in `SvodTools` (`markProvisional`, `revoke`) and the other readers are not run here.
 * New code that reads or rewrites frontmatter belongs in [readers] or [writers], a new way to break it in [HOSTILE].
 */
class HostileFrontmatterTest {

    private class Fixture : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-hostile-")
        val engine: SvodEngine = SvodEngine.open(root, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()

        init { engine.onCommit { index.onCommit(it) } }

        suspend fun write(path: String, text: String) =
            assertTrue(engine.write(path, text, null, PERSON) is WriteOutcome.Success, path)

        suspend fun text(path: String): String = engine.read(path)!!.text

        override fun close() { index.close(); engine.close() }
    }

    @Test
    fun `the main readers finish and still see the fields beside a hostile one`() = eachHostile { fx ->
        fx.index.waitIdle()
        readers(fx)
    }

    @Test
    fun `the main writers keep the hostile field and the body`() = eachHostile { fx -> writers(fx) }

    @Test
    fun `a private note stays private in every form and beside every hostile field`() {
        for (private in PRIVATE) for (hostile in HOSTILE + "") {
            val raw = "---\n${if (hostile.isEmpty()) "" else hostile + "\n"}$private\ncontradicts: a.md\n---\nsecret\n"
            val name = "$private | ${hostile.take(40)}"
            assertTimeoutPreemptively(LIMIT, Executable {
                val doc = MarkdownChunker.parse(raw)
                assertTrue(doc.private && doc.chunks.isEmpty() && MarkdownChunker.isPrivateNote(raw), name)
                assertEquals(emptyList(), Relations.of(raw), name)
            }, name)
        }
    }

    @Test
    fun `a large field without an alias is read`() {
        for (large in LARGE) assertTrue("x" in MarkdownChunker.parse("---\n$large\n---\n").frontmatter, large.take(40))
    }

    private suspend fun readers(fx: Fixture) {
        val raw = fx.text("n.md")
        val doc = MarkdownChunker.parse(raw)
        assertEquals("fact" to "provisional", doc.type to doc.status)
        assertFalse(MarkdownChunker.isPrivateNote(raw))
        assertTrue(Relations.of(raw).any { it.name == "contradicts" && it.target == "a.md" })
        assertEquals(listOf("n.md"), LinkGraph.build(mapOf("n.md" to raw, "a.md" to "a")).relatedFrom("a.md").map { it.path }.distinct())
        assertTrue(VaultLint.run(fx.engine, 180).none { it.path == "n.md" && it.kind == VaultLint.Kind.DANGLING_CONTRADICTS })
        val queued = MemoryReview.list(fx.engine, fx.index, MemoryReview.MAX_LIMIT).first.single { it.path == "n.md" }
        assertEquals("a.md", queued.contradicts)
    }

    private suspend fun writers(fx: Fixture) {
        val before = fx.text("n.md")
        fx.engine.moveWithLinks("a.md", "b/a2.md", fx.engine.read("a.md")!!.revision, PERSON)
        assertEquals(before.replace("contradicts: a.md", "contradicts: b/a2.md"), fx.text("n.md"))

        fx.engine.moveOut("b/a2.md", fx.engine.read("b/a2.md")!!.revision, "work", "z.md", PERSON)
        assertEquals(before.replace("contradicts: a.md", "contradicts: work:z.md"), fx.text("n.md"))

        // `needs-review: [true]` and `status: !!str` cannot be patched by line, so these rebuild the block from its fields.
        MemoryReview.apply(fx.engine, "n.md", MemoryReview.Action.APPROVE, null, PERSON)
        assertRebuilt(before, fx.text("n.md"), "active", dropped = "needs-review")

        val live = before.replace("status: provisional", "status: !!str active")
        fx.write("live.md", live)
        fx.write("next.md", "---\ntype: fact\nstatus: provisional\nsupersede_on_approval: true\nsupersedes: live.md\n---\nnext\n")
        MemoryReview.apply(fx.engine, "next.md", MemoryReview.Action.APPROVE, null, PERSON)
        assertRebuilt(live, fx.text("live.md"), "revoked")

        assertRebuilt(live, ClaudeMemoryImport.withReview(live), "provisional")
    }

    /** [after] has the new [status], the body and every field of [before], also those [MarkdownChunker.parse] leaves out. */
    private fun assertRebuilt(before: String, after: String, status: String, dropped: String? = null) {
        assertEquals(status, MarkdownChunker.parse(after).status)
        assertTrue(after.endsWith("---\nbody\n"), after.takeLast(80))
        val (old, new) = listOf(before, after).map { (MarkdownChunker.frontmatterForRewrite(it) as Map<*, *>).keys }
        assertEquals(emptyList(), old.filterIsInstance<String>() - new - setOfNotNull(dropped))
        assertEquals(old.count { it !is String }, new.count { it !is String })
    }

    private fun eachHostile(check: suspend (Fixture) -> Unit) {
        for (hostile in HOSTILE) {
            val name = hostile.take(60)
            assertTimeoutPreemptively(LIMIT, Executable {
                Fixture().use { fx ->
                    runBlocking {
                        fx.write("a.md", "a\n")
                        fx.write("n.md", "---\ntype: fact\nstatus: provisional\nneeds-review: [true]\n$hostile\ncontradicts: a.md\n---\nbody\n")
                        try { check(fx) } catch (e: Throwable) { throw AssertionError("with `$name`: $e", e) }
                    }
                }
            }, name)
        }
    }

    private companion object {
        val PERSON = Author("person", "person@svod.local")
        val LIMIT: Duration = Duration.ofSeconds(30)

        fun doubling(first: String, times: Int) =
            "a0: &a0 $first\n" + (1..times).joinToString("\n") { "a$it: &a$it [*a${it - 1}, *a${it - 1}]" }

        val LONG_TEXT = "s: &s ${"keepme ".repeat(28_000).trim()}\n" + doubling("[*s, *s]", 13)

        /** Only large: no alias, so it is read like any other field. */
        val LARGE = listOf(
            "x:\n" + (1..60_000).joinToString("\n") { "  - keepme/*/note-$it.md" },
            "x: \"${"keepme *word* ".repeat(90_000)}\"",
        )

        val HOSTILE = listOf(
            "x: &a [keepme, *a]",
            "x: &a {k: keepme, m: *a}",
            "tags: &a [keepme, [*a]]",
            "x: &a [keepme, &b [*a, *b]]",
            doubling("[keepme]", 24),
            LONG_TEXT,
            "$LONG_TEXT\n? *a13\n: v",
            "2024: keepme\non: push\nnull: x",
        ) + LARGE

        val PRIVATE = listOf(
            "private: true", "\"private\": true", "Private: Yes # why", "private : true", "private: 'true'", "private: &p true",
            "private: !!bool true", "t: &t true\nprivate: *t", "? private\n: true", "private:\n  true", "private: >-\n  true",
            "private: |\n  true", "m: &m {private: true}\n<<: *m",
        )
    }
}
