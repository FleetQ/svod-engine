package dev.svod.engine.core

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultReaderTest {

    private val helper = Author("Pat", "pat@example.com", agent = "helper")

    private suspend fun SvodEngine.put(path: String, content: String) {
        val out = write(path, content, read(path)?.revision, helper)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private fun notes(reader: VaultReader): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        reader.forEachNote { path, text -> out[path] = text }
        return out
    }

    @Test
    fun `reads committed markdown beside a live engine and skips dot paths and other files`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            engine.put("a.md", "one\n")
            engine.put("бележки/заявка.md", "здравей\n")
            // Committed by hand: the engine itself never writes these.
            for (p in listOf(".trash/t.md", "x/.hidden/h.md", "x/.dot.md", "x/data.txt", ".svod/forced.md")) {
                Files.createDirectories(fx.root.resolve(p).parent)
                Files.writeString(fx.root.resolve(p), "hidden\n")
                assertEquals(0, GitCli.run(fx.root, "add", "-f", "--", p).first)
            }
            val commit = GitCli.run(fx.root, "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "hand")
            assertEquals(0, commit.first, commit.second)
            Files.writeString(fx.root.resolve("uncommitted.md"), "not yet\n")

            VaultReader.open(fx.root).use { reader ->
                val all = notes(reader)
                assertEquals("one\n", all["a.md"])
                assertEquals("здравей\n", all["бележки/заявка.md"])
                assertTrue(all.keys.none { path -> path.split('/').any { it.startsWith(".") } }, "${all.keys}")
                assertTrue(all.keys.all { it.endsWith(".md") }, "${all.keys}")
                assertTrue("uncommitted.md" !in all)
                assertEquals(engine.history("бележки/заявка.md", 1).first(), reader.lastCommit("бележки/заявка.md"))
            }
        }
    }

    @Test
    fun `stays at the commit it was opened on`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            engine.put("a.md", "old\n")
            VaultReader.open(fx.root).use { before ->
                val first = engine.history("a.md", 1).first()
                engine.put("a.md", "new\n")
                val second = engine.history("a.md", 1).first()
                assertNotEquals(first.commit, second.commit)

                assertEquals("old\n", notes(before)["a.md"])
                assertEquals(first, before.lastCommit("a.md"))
                assertEquals("helper", before.lastCommit("a.md")!!.agent)
                assertEquals("pat@example.com", before.lastCommit("a.md")!!.authorEmail)
                assertEquals(first.epochSeconds, before.lastCommit("a.md")!!.epochSeconds)
                VaultReader.open(fx.root).use { after ->
                    assertEquals("new\n", notes(after)["a.md"])
                    assertEquals(second, after.lastCommit("a.md"))
                }
            }
        }
    }

    @Test
    fun `contributors follows a rename and stays at the commit it was opened on`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            engine.put("old.md", "a note long enough to be taken as a rename\nwith a second line\n")
            val first = engine.history("old.md", 1).first()
            val moved = engine.move("old.md", "new.md", engine.read("old.md")!!.revision, Author("Pat", "pat@example.com"))
            assertTrue(moved is WriteOutcome.Success, "$moved")
            VaultReader.open(fx.root).use { reader ->
                val before = reader.contributors("new.md")
                assertTrue(before.any { it.commit == first.commit && it.agent == "helper" }, "$before")

                engine.put("new.md", "changed after the reader was opened\n")
                assertEquals(before, reader.contributors("new.md"))
                assertEquals(before.size + 1, engine.contributors("new.md").size)
            }
        }
    }

    @Test
    fun `versions gives the path at each commit and in each parent across a rename`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            engine.put("old.md", "a note long enough to be taken as a rename\nwith a second line\n")
            val first = engine.history("old.md", 1).first()
            val moved = engine.move("old.md", "new.md", engine.read("old.md")!!.revision, Author("Pat", "pat@example.com"))
            assertTrue(moved is WriteOutcome.Success, "$moved")
            VaultReader.open(fx.root).use { reader ->
                val versions = reader.versions("new.md")
                assertEquals(reader.contributors("new.md"), versions.map { it.commit })
                assertEquals(listOf("new.md", "old.md"), versions.map { it.path })
                assertEquals(listOf<String?>("old.md"), versions[0].parents.map { it.path })
                assertEquals(first.commit, versions[0].parents.single().commit)
                assertEquals(listOf<String?>(null), versions[1].parents.map { it.path })

                engine.put("new.md", "changed after the reader was opened\n")
                assertEquals(versions, reader.versions("new.md"))
            }
        }
    }

    @Test
    fun `a separator byte in a path does not hide the agent of its commit`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            // The path goes into the commit message in front of the Svod-Agent trailer.
            val paths = listOf("a\u001fb.md", "a\u001eb.md")
            for (p in paths) engine.put(p, "x\n")
            VaultReader.open(fx.root).use { reader ->
                assertEquals(listOf<String?>("helper", "helper"), paths.map { reader.lastCommit(it)?.agent })
            }
        }
    }

    @Test
    fun `a note above jgit's streaming threshold is still read`() {
        val dir = Files.createTempDirectory("svod-reader-large-")
        assertEquals(0, GitCli.run(dir, "init", "-q").first)
        val size = 51 * 1024 * 1024
        Files.write(dir.resolve("big.md"), ByteArray(size) { 'x'.code.toByte() })
        assertEquals(0, GitCli.run(dir, "add", "big.md").first)
        val commit = GitCli.run(dir, "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "big")
        assertEquals(0, commit.first, commit.second)
        // The plain accessor refuses this blob, so the note really is above the threshold.
        GitRepo.openExisting(dir).use { git ->
            assertFailsWith<org.eclipse.jgit.errors.LargeObjectException> { git.readAtRevision("big.md", "HEAD") }
        }
        VaultReader.open(dir).use { reader ->
            var length = -1
            reader.forEachNote { _, text -> length = text.length }
            assertEquals(size, length)
            assertEquals(size, reader.textAt("big.md", reader.lastCommit("big.md")!!.commit)?.length)
        }
    }

    @Test
    fun `a folder without git is refused and left alone`() {
        val dir = Files.createTempDirectory("svod-reader-plain-")
        assertFailsWith<IllegalArgumentException> { VaultReader.open(dir) }
        assertEquals(0, Files.list(dir).use { it.count() })
    }

    @Test
    fun `a git directory without a readable HEAD is refused, not read as an empty vault`() {
        val dir = Files.createTempDirectory("svod-reader-nohead-")
        Files.createDirectory(dir.resolve(".git"))
        assertFailsWith<IllegalArgumentException> { VaultReader.open(dir) }
        assertEquals(0, Files.list(dir.resolve(".git")).use { it.count() })
    }

    @Test
    fun `a repository with no commit gives no notes`() {
        val dir = Files.createTempDirectory("svod-reader-empty-")
        assertEquals(0, GitCli.run(dir, "init", "-q").first)
        Files.writeString(dir.resolve("a.md"), "x\n")
        VaultReader.open(dir).use { reader ->
            assertTrue(notes(reader).isEmpty())
            assertNull(reader.lastCommit("a.md"))
            assertTrue(reader.contributors("a.md").isEmpty())
        }
    }
}
