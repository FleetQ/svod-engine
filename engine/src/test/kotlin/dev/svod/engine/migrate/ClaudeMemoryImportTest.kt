package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.graph.LinkGraph
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.ParsedDoc
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchMode
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.MemoryExtractor
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaudeMemoryImportTest {

    private fun engineOn() = run {
        val vault = Files.createTempDirectory("svod-vault-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }

    private fun write(root: Path, rel: String, text: String) {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    private val testing = "---\nname: testing-approach\ndescription: How tests are run\nmetadata:\n  type: feedback\n---\n" +
        "Run integration tests against a real database.\n"
    private val user = "---\nname: user-role\ndescription: Who the user is\ntype: User\n---\n" +
        "Backend engineer. See [[testing-approach]] and [[missing-memory]].\n"

    private fun memoryDir(): Path {
        val source = Files.createTempDirectory("claude-memory-")
        write(source, "feedback_testing.md", testing)
        write(source, "user_role.md", user)
        write(source, "MEMORY.md", "- [Testing](feedback_testing.md) — how tests run\n")
        return source
    }

    @Test
    fun `frontmatter is kept and the memory type becomes a tag`(): Unit = runBlocking {
        val source = memoryDir()
        write(source, "plain.md", "no frontmatter [[testing-approach]]\n")
        write(source, "tagged.md", "---\nname: tagged\ntags: [x]\nmetadata:\n  type: project\n---\nbody\n")
        write(source, "notype.md", "---\r\nname: notype\r\n---\r\nbody\r\n")
        engineOn().use { engine ->
            val r = ClaudeMemoryImport.import(source, engine)
            assertEquals(
                listOf(
                    "claude-memory/feedback_testing.md", "claude-memory/notype.md", "claude-memory/plain.md",
                    "claude-memory/tagged.md", "claude-memory/user_role.md",
                ),
                r.imported,
            )
            assertEquals(
                "---\nname: testing-approach\ndescription: How tests are run\nmetadata:\n  type: feedback\n" +
                    "tags: [claude-memory, feedback]\n---\nRun integration tests against a real database.\n",
                engine.read("claude-memory/feedback_testing.md")!!.text,
            )
            assertTrue("type: User\ntags: [claude-memory, user]\n---\n" in engine.read("claude-memory/user_role.md")!!.text)
            assertEquals("---\r\nname: notype\r\ntags: [claude-memory]\r\n---\r\nbody\r\n", engine.read("claude-memory/notype.md")!!.text)
            assertEquals(Files.readString(source.resolve("tagged.md")), engine.read("claude-memory/tagged.md")!!.text)
            assertTrue(engine.read("claude-memory/plain.md")!!.text.startsWith("no frontmatter "))
        }
    }

    @Test
    fun `frontmatter that cannot take a tags line is kept and a null type is not a tag`() {
        val flow = "---\n{name: flow, type: user}\n---\nbody\n"
        assertEquals(flow, ClaudeMemoryImport.withTags(flow))
        val indented = "---\n  name: indented\n  type: user\n---\nbody\n"
        assertEquals(indented, ClaudeMemoryImport.withTags(indented))
        assertEquals(
            "---\nname: n\ntype: null\ntags: [claude-memory]\n---\nbody\n",
            ClaudeMemoryImport.withTags("---\nname: n\ntype: null\n---\nbody\n"),
        )
    }

    @Test
    fun `name links to another memory become path links`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            ClaudeMemoryImport.import(source, engine)
            val text = engine.read("claude-memory/user_role.md")!!.text
            assertTrue("See [[claude-memory/feedback_testing|testing-approach]] and [[missing-memory]]." in text, text)

            val notes = engine.list().filter { it.endsWith(".md") }.associateWith { engine.read(it)!!.text }
            val out = LinkGraph.build(notes).outlinks("claude-memory/user_role.md").associate { it.target to it.resolvedPath }
            assertEquals("claude-memory/feedback_testing.md", out["claude-memory/feedback_testing"])
        }
    }

    @Test
    fun `MEMORY md index is not imported`(): Unit = runBlocking {
        val source = memoryDir()
        write(source, "sub/MEMORY.md", "---\nname: nested\n---\nnested\n")
        engineOn().use { engine ->
            val r = ClaudeMemoryImport.import(source, engine)
            val all = r.imported + r.unchanged + r.skipped
            assertTrue("claude-memory/MEMORY.md" !in all, all.toString())
            assertNull(engine.read("claude-memory/MEMORY.md"))
            assertTrue("claude-memory/sub/MEMORY.md" in r.imported, r.imported.toString())
        }
    }

    @Test
    fun `MEMORY md index is recognised for a relative or dot source`(): Unit = runBlocking {
        // `import-claude-memory cfg.json .` run from inside the memory folder: "." normalizes to the
        // empty path and the walk yields a bare "MEMORY.md", whose parent is null.
        val dot = Path.of(".").normalize()
        assertTrue(ClaudeMemoryImport.isTopLevelIndex(dot, dot.resolve("MEMORY.md")))
        assertTrue(!ClaudeMemoryImport.isTopLevelIndex(dot, dot.resolve("sub/MEMORY.md")))
        assertTrue(!ClaudeMemoryImport.isTopLevelIndex(dot, dot.resolve("user_role.md")))

        // A relative source path given to the full import still drops the index.
        val source = memoryDir()
        val relative = Path.of("").toAbsolutePath().relativize(source)
        engineOn().use { engine ->
            val r = ClaudeMemoryImport.import(relative, engine)
            assertEquals(listOf("claude-memory/feedback_testing.md", "claude-memory/user_role.md"), r.imported)
        }
    }

    @Test
    fun `re-import is idempotent`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            val first = ClaudeMemoryImport.import(source, engine)
            val head = engine.head()
            val second = ClaudeMemoryImport.import(source, engine)
            assertTrue(second.imported.isEmpty() && second.skipped.isEmpty())
            assertEquals(first.imported, second.unchanged)
            assertEquals(head, engine.head(), "no new commits on a no-op re-import")
        }
    }

    @Test
    fun `a locally edited note is not overwritten`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            ClaudeMemoryImport.import(source, engine)
            val rev = engine.read("claude-memory/feedback_testing.md")!!.revision
            engine.write("claude-memory/feedback_testing.md", "# edited\n", rev, Author("me", "me@x"))
            val again = ClaudeMemoryImport.import(source, engine)
            assertEquals(listOf("claude-memory/feedback_testing.md"), again.skipped)
            assertEquals("# edited\n", engine.read("claude-memory/feedback_testing.md")!!.text)
        }
    }

    @Test
    fun `review records the import cause and the plain import does not`(): Unit = runBlocking {
        val source = memoryDir()
        java.nio.file.Files.writeString(source.resolve("plain.md"), "No frontmatter here.\n")
        engineOn().use { engine ->
            ClaudeMemoryImport.import(source, engine, review = true)
            for (p in listOf("claude-memory/feedback_testing.md", "claude-memory/plain.md")) {
                assertEquals("import", MarkdownChunker.parse(engine.read(p)!!.text).frontmatter["review_cause"], p)
            }
            val again = ClaudeMemoryImport.import(source, engine, review = true)
            assertTrue(again.imported.isEmpty() && again.skipped.isEmpty(), again.toString())
        }
        engineOn().use { engine ->
            ClaudeMemoryImport.import(source, engine)
            for (p in listOf("claude-memory/feedback_testing.md", "claude-memory/plain.md")) {
                assertTrue("review_cause" !in engine.read(p)!!.text, p)
            }
        }
    }

    @Test
    fun `review marks a note provisional with a reviewable type and keeps the Claude type`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            val r = ClaudeMemoryImport.import(source, engine, review = true)
            assertEquals(listOf("claude-memory/feedback_testing.md", "claude-memory/user_role.md"), r.imported)
            assertNull(engine.read("claude-memory/MEMORY.md"))
            val doc = MarkdownChunker.parse(engine.read("claude-memory/feedback_testing.md")!!.text)
            assertEquals("fact", doc.type)
            assertEquals("provisional", doc.status)
            assertEquals("feedback", (doc.frontmatter["metadata"] as Map<*, *>)["type"])
            assertEquals(listOf("claude-memory", "feedback"), doc.tags)
            val linked = engine.read("claude-memory/user_role.md")!!.text
            assertTrue("[[claude-memory/feedback_testing|testing-approach]]" in linked, linked)
        }
    }

    @Test
    fun `review imports wait in the queue and stay out of search until approved`(): Unit = runBlocking {
        val root = Files.createTempDirectory("svod-claude-review-")
        SvodEngine.open(root, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start().use { index ->
                engine.onCommit { index.onCommit(it) }
                val r = ClaudeMemoryImport.import(memoryDir(), engine, review = true)
                index.waitIdle()

                fun hits() = index.search(SearchQuery("integration database", SearchFilters(), SearchMode.KEYWORD, 20))
                    .hits.map { it.path }

                val queued = MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }
                assertEquals(r.imported.toSet(), queued.toSet())
                assertTrue(hits().isEmpty(), hits().toString())

                val path = "claude-memory/feedback_testing.md"
                MemoryReview.apply(engine, path, MemoryReview.Action.APPROVE, null, Author("me", "me@x"))
                index.waitIdle()
                assertEquals(listOf(path), hits().distinct())
                assertEquals(1, MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).second)
            }
        }
    }

    @Test
    fun `review keeps a private note with unreadable frontmatter private`() {
        val out = ClaudeMemoryImport.withReview("---\nname: a: b\nprivate: true\n---\nthe body\n")
        assertTrue(MarkdownChunker.isPrivateNote(out), out)
        assertTrue(!MarkdownChunker.isPrivateNote(ClaudeMemoryImport.withReview("---\nname: a: b\n---\nthe body\n")))
    }

    @Test
    fun `review leaves every odd frontmatter provisional without dropping text`() {
        fun check(input: String): ParsedDoc {
            val out = ClaudeMemoryImport.withReview(input)
            val doc = MarkdownChunker.parse(out)
            assertEquals("provisional", doc.status, out)
            assertTrue(doc.type in MemoryExtractor.TYPES, out)
            assertTrue("the body" in doc.body, out)
            assertEquals(out, ClaudeMemoryImport.withReview(input), "deterministic")
            return doc
        }

        // No frontmatter Svod can use: a new header, then the text verbatim.
        listOf(
            "the body\n",
            "---\n---\nthe body\n",
            "---\nname: [unclosed\n---\nthe body\n",
            "--- \nname: spaced\nstatus: active\n--- \nthe body\n",
        ).forEach { input ->
            val doc = check(input)
            assertTrue(ClaudeMemoryImport.withReview(input).endsWith(input), input)
            assertEquals(listOf("claude-memory"), doc.tags.take(1))
        }

        listOf(
            "---\n{name: n, type: user}\n---\nthe body\n",
            "---\n  name: n\n  type: user\n---\nthe body\n",
        ).forEach { input ->
            val doc = check(input)
            assertEquals("n", doc.frontmatter["name"])
            assertEquals("user", doc.frontmatter["claude_type"])
            assertEquals(listOf("claude-memory", "user"), doc.tags)
        }

        assertEquals("n", check("---\r\nname: n\r\n---\r\nthe body\r\n").frontmatter["name"])
        assertEquals("n", check("\uFEFF---\nname: n\n---\nthe body\n").frontmatter["name"])
        assertEquals("n", check("---\nname: n\nstatus: active\n---\nthe body\n").frontmatter["name"])
        assertEquals("n", check("---\nname: n\nstatus: active\nstatus: active\n---\nthe body\n").frontmatter["name"])
        assertEquals(listOf("x"), check("---\nname: n\ntags: [x]\n---\nthe body\n").tags)
    }

    @Test
    fun `review keeps a Svod type and preserves an unknown one`() {
        val policy = MarkdownChunker.parse(ClaudeMemoryImport.withReview("---\nname: n\ntype: policy\n---\nbody\n"))
        assertEquals("policy", policy.type)
        assertNull(policy.frontmatter["claude_type"])

        val other = MarkdownChunker.parse(
            ClaudeMemoryImport.withReview("---\nname: n\ntype: reference\ntags: [x]\n---\nbody\n"),
        )
        assertEquals("fact", other.type)
        assertEquals("reference", other.frontmatter["claude_type"])
        assertEquals(listOf("x"), other.tags)
    }

    @Test
    fun `review re-run is idempotent and never touches existing notes`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            val first = ClaudeMemoryImport.import(source, engine, review = true)
            val head = engine.head()
            val second = ClaudeMemoryImport.import(source, engine, review = true)
            assertEquals(first.imported, second.unchanged)
            assertEquals(head, engine.head())

            val path = "claude-memory/feedback_testing.md"
            MemoryReview.apply(engine, path, MemoryReview.Action.APPROVE, null, Author("me", "me@x"))
            val third = ClaudeMemoryImport.import(source, engine, review = true)
            assertEquals(listOf(path), third.skipped)
            assertEquals("active", MarkdownChunker.parse(engine.read(path)!!.text).status)
        }
        engineOn().use { engine ->
            val plain = ClaudeMemoryImport.import(source, engine)
            val head = engine.head()
            val review = ClaudeMemoryImport.import(source, engine, review = true)
            assertEquals(plain.imported, review.skipped)
            assertEquals(head, engine.head())
        }
    }

    @Test
    fun `the default import adds neither a status nor a type`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            ClaudeMemoryImport.import(source, engine).imported.forEach { path ->
                val doc = MarkdownChunker.parse(engine.read(path)!!.text)
                assertNull(doc.status, path)
                // user_role.md has its own top-level type; nothing else gains one.
                assertEquals(if (path.endsWith("user_role.md")) "user" else null, doc.type, path)
            }
        }
    }

    @Test
    fun `into overrides the default folder`(): Unit = runBlocking {
        val source = memoryDir()
        engineOn().use { engine ->
            val r = ClaudeMemoryImport.import(source, engine, into = "mem/claude")
            assertEquals(listOf("mem/claude/feedback_testing.md", "mem/claude/user_role.md"), r.imported)
            val text = engine.read("mem/claude/user_role.md")!!.text
            assertTrue("[[mem/claude/feedback_testing|testing-approach]]" in text, text)
        }
    }
}
