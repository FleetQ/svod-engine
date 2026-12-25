package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.GitCli
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `svod-engine digest`: generated index.md + log.md per folder, one commit, idempotent, never clobbers user files. */
class FolderDigestTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val alice = Author("alice", "alice@example.com")
    private val bob = Author("bob", "bob@example.com", agent = "claude-code")

    @BeforeTest
    fun setUp() {
        fx = VaultFixture.create()
        engine = fx.open()
    }

    @AfterTest
    fun tearDown() = fx.close()

    private suspend fun write(path: String, content: String, author: Author) {
        val out = engine.write(path, content, null, author)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private fun logEntries(text: String) = text.lines().filter { it.startsWith("- ") }

    @Test
    fun `digest writes index and log in one commit`() = runBlocking {
        write("proj/a.md", "---\ntitle: Alpha plan\n---\nbody", alice)
        write("proj/sub/b.md", "# Beta heading\ntext", bob)
        val before = GitCli.commitCount(fx.root)

        val r = FolderDigest.run(engine, listOf("proj"))
        assertEquals(listOf("proj"), r.written)
        assertEquals(before + 1, GitCli.commitCount(fx.root))

        val head = engine.history("proj", 1).first()
        assertEquals("digest: proj", head.message.lines().first())
        assertEquals(head.commit, engine.history("proj/index.md", 1).first().commit)
        assertEquals(head.commit, engine.history("proj/log.md", 1).first().commit)

        val index = assertNotNull(engine.read("proj/index.md")).text
        assertTrue(index.startsWith("---\ngenerated: svod-folder-digest\n---"), index)
        assertTrue("[[proj/a|Alpha plan]]" in index, index)
        assertTrue("[[proj/sub/b|Beta heading]]" in index, index)
        assertTrue("alice" in index && "bob (agent claude-code)" in index, index)

        val log = assertNotNull(engine.read("proj/log.md")).text
        assertTrue(log.startsWith("---\ngenerated: svod-folder-digest\n---"), log)
        assertEquals(2, logEntries(log).size, log)
        assertTrue("(agent claude-code)" in logEntries(log)[0], log)
        assertTrue(GitCli.isWorkingTreeClean(fx.root))
    }

    @Test
    fun `private notes and private title text stay out of the index`() = runBlocking {
        write("proj/open.md", "---\ntitle: \"Plan <private>HIDDEN</private>\"\n---\nbody", alice)
        write("proj/heading.md", "<private>\n# HIDDEN\n</private>\n# Launch <private>HIDDEN</private>\ntext", alice)
        write("proj/secret.md", "---\ntitle: HIDDEN\nprivate: true\n---\nbody", alice)

        assertEquals(listOf("proj"), FolderDigest.run(engine, listOf("proj")).written)
        val index = assertNotNull(engine.read("proj/index.md")).text
        assertTrue("[[proj/open|Plan]]" in index, index)
        assertTrue("[[proj/heading|Launch]]" in index, index)
        assertTrue("HIDDEN" !in index && "proj/secret" !in index, index)
    }

    @Test
    fun `the log does not name private notes`() = runBlocking {
        val secret = "---\nprivate: true\n---\nbody"
        suspend fun rev(p: String) = engine.read(p)!!.revision
        write("proj/open.md", "# Open\n", alice)
        write("proj/HIDDEN-a.md", secret, alice)
        write("proj/HIDDEN-was-public.md", "# Old\n", alice)
        engine.write("proj/HIDDEN-was-public.md", secret, rev("proj/HIDDEN-was-public.md"), alice)
        write("proj/HIDDEN-deleted.md", secret, alice)
        engine.delete("proj/HIDDEN-deleted.md", rev("proj/HIDDEN-deleted.md"), alice)
        write("proj/HIDDEN-typo.md", "---\ntitle: a: b\nPrivate: true\n---\nbody", alice)
        write("proj/gone.md", "# Gone\n", alice)
        engine.delete("proj/gone.md", rev("proj/gone.md"), alice)
        // Links to a private note are rewritten in the commit whose subject names it.
        write("proj/links.md", "see [[proj/HIDDEN-a]]\n", bob)
        engine.moveWithLinks("proj/HIDDEN-a.md", "proj/HIDDEN-b.md", rev("proj/HIDDEN-a.md"), bob)
        // The subject names a private note of another folder.
        write("other/HIDDEN-c.md", "---\nprivate: true\n---\nsee [[proj/open]]\n", bob)
        engine.moveWithLinks("proj/open.md", "proj/opened.md", rev("proj/open.md"), bob)

        assertEquals(listOf("proj"), FolderDigest.run(engine, listOf("proj")).written)
        val log = engine.read("proj/log.md")!!.text
        assertTrue("HIDDEN" !in log, log)
        assertEquals(2, logEntries(log).count { it.endsWith("· changes that include a private note") }, log)
        assertTrue(logEntries(log).any { "proj/open.md" in it } && logEntries(log).count { "proj/gone.md" in it } == 2 && "proj/links.md" in log, log)
        assertEquals(6, logEntries(log).size, log)
        assertEquals(listOf("proj"), FolderDigest.run(engine, listOf("proj")).unchanged)

        // A full window of private commits does not push the older public ones out.
        assertEquals(listOf("proj"), FolderDigest.run(engine, listOf("proj"), maxLog = 5).written)
        assertEquals(5, logEntries(engine.read("proj/log.md")!!.text).size)
    }

    @Test
    fun `a generated log is cleaned after the last note is gone`() = runBlocking {
        write("proj/HIDDEN.md", "# Was public\n", alice)
        FolderDigest.run(engine, listOf("proj"))
        assertTrue("HIDDEN" in engine.read("proj/log.md")!!.text)
        engine.write("proj/HIDDEN.md", "---\nprivate: true\n---\n", engine.read("proj/HIDDEN.md")!!.revision, alice)
        engine.delete("proj/HIDDEN.md", engine.read("proj/HIDDEN.md")!!.revision, alice)
        assertEquals(listOf("proj"), FolderDigest.run(engine).written)
        assertTrue("HIDDEN" !in engine.read("proj/log.md")!!.text + engine.read("proj/index.md")!!.text)
        assertEquals(listOf("proj"), FolderDigest.run(engine).unchanged)
    }

    @Test
    fun `a second trash copy of a private note is not named`() = runBlocking {
        val secret = "---\nprivate: true\n---\nbody"
        repeat(2) {
            write("proj/HIDDEN.md", secret, alice)
            engine.delete("proj/HIDDEN.md", engine.read("proj/HIDDEN.md")!!.revision, alice)
        }
        val copy = engine.listTrash().map { it.path }.single { !it.endsWith(".md") }
        engine.restore(copy, "proj/open.md", alice)
        engine.write("proj/open.md", "# Open\n", engine.read("proj/open.md")!!.revision, alice)
        FolderDigest.run(engine, listOf("proj"))
        val log = engine.read("proj/log.md")!!.text
        assertTrue("HIDDEN" !in log && "proj/open.md" in log, log)
    }

    @Test
    fun `second run without changes is a no-op and the digest commit is not logged`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        FolderDigest.run(engine, listOf("proj"))
        val head = engine.head()
        val log = engine.read("proj/log.md")!!.text
        assertTrue(logEntries(log).none { "digest:" in it }, log)

        val r = FolderDigest.run(engine, listOf("proj"))
        assertEquals(listOf("proj"), r.unchanged)
        assertTrue(r.written.isEmpty())
        assertEquals(head, engine.head())
    }

    @Test
    fun `a new note updates both files and adds one log entry`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        FolderDigest.run(engine, listOf("proj"))
        val log1 = engine.read("proj/log.md")!!.text
        Thread.sleep(1100)
        write("proj/c.md", "# Gamma\n", bob)

        val r = FolderDigest.run(engine, listOf("proj"))
        assertEquals(listOf("proj"), r.written)
        val log2 = engine.read("proj/log.md")!!.text
        assertEquals(logEntries(log1).size + 1, logEntries(log2).size, log2)
        assertTrue("bob (agent claude-code)" in logEntries(log2)[0], log2)
        assertTrue("[[proj/c|Gamma]]" in engine.read("proj/index.md")!!.text)
    }

    @Test
    fun `a user-written index is never overwritten`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        write("proj/index.md", "# My own index\n", alice)
        val head = engine.head()

        val r = FolderDigest.run(engine, listOf("proj"))
        assertTrue("proj" in r.skipped, r.toString())
        assertTrue(r.written.isEmpty())
        assertEquals(head, engine.head())
        assertEquals("# My own index\n", engine.read("proj/index.md")!!.text)
        assertNull(engine.read("proj/log.md"))
    }

    @Test
    fun `a user-written log is never overwritten`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        write("proj/log.md", "my own log\n", alice)
        val head = engine.head()

        val r = FolderDigest.run(engine, listOf("proj"))
        assertTrue("proj" in r.skipped, r.toString())
        assertEquals(head, engine.head())
        assertEquals("my own log\n", engine.read("proj/log.md")!!.text)
        assertNull(engine.read("proj/index.md"))
    }

    @Test
    fun `a folder with more commits than maxLog stays stable on re-run`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        write("proj/b.md", "# B\n", alice)
        write("proj/c.md", "# C\n", bob)

        assertEquals(listOf("proj"), FolderDigest.run(engine, listOf("proj"), maxLog = 2).written)
        val log1 = engine.read("proj/log.md")!!.text
        assertEquals(2, logEntries(log1).size, log1)
        val head = engine.head()

        repeat(2) {
            val r = FolderDigest.run(engine, listOf("proj"), maxLog = 2)
            assertEquals(listOf("proj"), r.unchanged, r.toString())
            assertEquals(head, engine.head())
        }
        assertEquals(log1, engine.read("proj/log.md")!!.text)
    }

    @Test
    fun `a commit that touched only the digest files is not logged`() = runBlocking {
        write("proj/a.md", "# A\n", alice)
        FolderDigest.run(engine, listOf("proj"))
        val log1 = engine.read("proj/log.md")!!.text
        val idx = engine.read("proj/index.md")!!
        val edited = engine.write("proj/index.md", idx.text + "\nhand note\n", idx.revision, alice)
        assertTrue(edited is WriteOutcome.Success, edited.toString())
        assertTrue(engine.history("proj/index.md", 1).first().message.lines().first().let { !it.startsWith("digest: ") })

        val r = FolderDigest.run(engine, listOf("proj"))
        assertEquals(listOf("proj"), r.written)
        assertEquals(log1, engine.read("proj/log.md")!!.text)
    }

    @Test
    fun `no folder arguments digests every top-level folder with notes`() = runBlocking {
        write("root.md", "# Root\n", alice)
        write("one/a.md", "# A\n", alice)
        write("two/deep/b.md", "# B\n", bob)

        val r = FolderDigest.run(engine)
        assertEquals(listOf("one", "two"), r.written.sorted())
        assertNotNull(engine.read("one/index.md"))
        assertNotNull(engine.read("two/log.md"))
        assertNull(engine.read("index.md"))
        assertNull(engine.read("log.md"))
    }
}
