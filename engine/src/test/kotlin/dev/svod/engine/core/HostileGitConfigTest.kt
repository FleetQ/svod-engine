package dev.svod.engine.core

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Deliberately hostile vaults: settings, hooks and filters stored in the repository itself must not
 * start a program through Svod. Each program only creates a marker file.
 */
class HostileGitConfigTest {

    private val tools: Path = Files.createTempDirectory("svod-hostile-")
    private val marker: Path = tools.resolve("ran")
    private val author = Author("tester", "t@svod.test")

    private fun script(path: Path, body: String = "exit 0"): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\ntouch '$marker'\n$body\n")
        check(path.toFile().setExecutable(true))
        return path
    }

    private fun filterScript(): Path = script(tools.resolve("filter.sh"), "cat")

    private fun git(root: Path, vararg args: String) {
        val (code, out) = GitCli.run(
            root, "-c", "user.name=t", "-c", "user.email=t@svod.test", "-c", "commit.gpgsign=false", *args,
        )
        assertEquals(0, code, "git ${args.joinToString(" ")}: $out")
    }

    /** A committed vault with one note at `a.md`, plus [files]. */
    private fun vault(vararg files: Pair<String, String>): Path {
        val root = Files.createTempDirectory("svod-hostile-vault-")
        GitRepo.openOrInit(root).use { repo ->
            Files.writeString(root.resolve("a.md"), "one\n")
            files.forEach { (name, text) -> Files.writeString(root.resolve(name), text) }
            assertNotNull(repo.commitAll("seed", author))
        }
        return root
    }

    /** Makes the index's stat data stale, so git has to look at the content again. */
    private fun touch(file: Path, secondsAgo: Long) {
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(secondsAgo)))
    }

    private fun assertControlRuns(root: Path, vararg args: String) {
        GitCli.run(root, *args)
        assertTrue(Files.exists(marker), "control: git ${args.joinToString(" ")} should have run the program")
        Files.delete(marker)
    }

    private fun assertNothingRan() = assertFalse(Files.exists(marker), "a program named by the vault ran")

    @Test
    fun `core fsmonitor does not run`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            runBlocking { engine.write("note.md", "x\n", null, author) }
            fx.simulateCrash()
            git(fx.root, "config", "core.fsmonitor", script(tools.resolve("fsmonitor.sh"), "exit 1").toString())
            assertControlRuns(fx.root, "status", "--porcelain")

            GitRepo.openExisting(fx.root).use { assertTrue(it.isDefinitelyClean()) }
            fx.open()
            assertNothingRan()
        }
    }

    @Test
    fun `post-index-change hook does not run on the status check`() {
        val root = vault()
        script(root.resolve(".git/hooks/post-index-change"))
        touch(root.resolve("a.md"), 1000)
        assertControlRuns(root, "status", "--porcelain")

        touch(root.resolve("a.md"), 2000)
        GitRepo.openExisting(root).use { assertTrue(it.isDefinitelyClean()) }
        assertNothingRan()
    }

    /**
     * Newer git versions also take hooks from `hook.<name>.command` in the config, which core.hooksPath may not switch
     * off. An older git ignores them, so the check that holds on every version is that the index is not
     * written: that write is what triggers post-index-change.
     */
    @Test
    fun `a hook defined in the config does not run on the status check`() {
        val root = vault()
        val index = root.resolve(".git/index")
        git(root, "config", "hook.x.command", script(tools.resolve("config-hook.sh")).toString())
        git(root, "config", "hook.x.event", "post-index-change")
        touch(root.resolve("a.md"), 1000)
        val stale = Files.readAllBytes(index)
        GitCli.run(root, "-c", "core.hooksPath=/dev/null", "status", "--porcelain")
        assertFalse(stale.contentEquals(Files.readAllBytes(index)), "control: git status should have written the index")
        val gitRunsConfigHooks = Files.deleteIfExists(marker)

        touch(root.resolve("a.md"), 2000)
        val before = Files.readAllBytes(index)
        GitRepo.openExisting(root).use { assertTrue(it.isDefinitelyClean()) }
        assertNothingRan()
        assertTrue(
            before.contentEquals(Files.readAllBytes(index)),
            "the status check wrote the index (this git runs hooks from the config: $gitRunsConfigHooks)",
        )
    }

    @Test
    fun `an engine write stores the exact bytes and runs no matching filter`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            Files.writeString(fx.root.resolve(".gitattributes"), "*.md filter=x\n")
            runBlocking { engine.ingestExternalChanges(listOf(".gitattributes")) }
            git(fx.root, "config", "filter.x.clean", script(tools.resolve("upper.sh"), "tr a-z A-Z").toString())

            runBlocking { engine.write("note.md", "plain text", null, author) }
            assertEquals(0 to "plain text", GitCli.run(fx.root, "cat-file", "blob", "HEAD:note.md"))
            assertNothingRan()
        }
    }

    @Test
    fun `repo-local filter does not run on the status check`() {
        val root = vault(".gitattributes" to "*.md filter=x\n")
        git(root, "config", "filter.x.clean", filterScript().toString())
        touch(root.resolve("a.md"), 1000)
        assertControlRuns(root, "status", "--porcelain")

        touch(root.resolve("a.md"), 2000)
        GitRepo.openExisting(root).use { assertFalse(it.isDefinitelyClean()) }
        assertNothingRan()
    }

    /** A vault with a committed submodule `sub` whose own config defines the filter its `.gitattributes` uses. */
    private fun vaultWithHostileSubmodule(): Path {
        val source = vault(".gitattributes" to "*.md filter=x\n")
        val root = vault()
        git(root, "-c", "protocol.file.allow=always", "submodule", "add", "-q", source.toString(), "sub")
        git(root, "commit", "-q", "-m", "submodule")
        git(root.resolve("sub"), "config", "filter.x.clean", filterScript().toString())
        touch(root.resolve("sub/a.md"), 1000)
        assertControlRuns(root, "status", "--porcelain")
        touch(root.resolve("sub/a.md"), 2000)
        return root
    }

    @Test
    fun `a submodule's own filter does not run on the status check`() {
        val root = vaultWithHostileSubmodule()
        GitRepo.openExisting(root).use { it.isDefinitelyClean() }
        assertNothingRan()
    }

    @Test
    fun `a submodule's own filter does not run when the vault is committed`() {
        val root = vaultWithHostileSubmodule()
        GitRepo.openOrInit(root).use { repo ->
            val before = repo.headId()
            Files.writeString(root.resolve("a.md"), "changed\n")
            assertTrue(repo.commitAll("change", author) != before)
        }
        assertNothingRan()
    }

    @Test
    fun `a submodule's own filter does not run on the jgit clean check`() {
        val root = vaultWithHostileSubmodule()
        GitRepo.openExisting(root).use { repo ->
            assertTrue(repo.isClean())
            assertNothingRan()
            Files.writeString(root.resolve("a.md"), "changed\n")
            assertFalse(repo.isClean())
        }
        assertNothingRan()
    }

    @Test
    fun `a submodule's own filter does not run when the engine recovers a dirty vault`() {
        val root = vaultWithHostileSubmodule()
        Files.writeString(root.resolve("a.md"), "changed\n")
        VaultFixture(root).use { fx ->
            val before = GitCli.commitCount(root)
            fx.open()
            assertTrue(GitCli.commitCount(root) > before, "the uncommitted change was not recovered")
            assertNothingRan()
        }
    }

    @Test
    fun `commit hooks do not run`() {
        val root = vault()
        listOf("pre-commit", "prepare-commit-msg", "commit-msg", "post-commit")
            .forEach { script(root.resolve(".git/hooks/$it")) }

        GitRepo.openOrInit(root).use { repo ->
            val before = repo.headId()
            Files.writeString(root.resolve("a.md"), "two\n")
            assertTrue(repo.commitAll("change", author) != before)
        }
        assertNothingRan()
    }

    @Test
    fun `repo-local clean filter is refused`() {
        val root = vault(".gitattributes" to "*.md filter=x\n")
        git(root, "config", "filter.x.clean", filterScript().toString())

        GitRepo.openOrInit(root).use { repo ->
            Files.writeString(root.resolve("a.md"), "changed content\n")
            assertFails { repo.commitAll("change", author) }
        }
        assertNothingRan()
    }

    @Test
    fun `repo-local filter from an included file is refused`() {
        val root = vault(".gitattributes" to "*.md filter=x\n")
        Files.writeString(root.resolve(".git/extra"), "[filter \"x\"]\n\tclean = ${filterScript()}\n")
        git(root, "config", "include.path", "extra")

        GitRepo.openOrInit(root).use { repo ->
            Files.writeString(root.resolve("a.md"), "changed content\n")
            assertFails { repo.commitAll("change", author) }
        }
        assertNothingRan()
    }

    @Test
    fun `fast-forward with a repo-local filter fails before the ref moves`() {
        val root = vault(".gitattributes" to "*.md filter=x\n")
        GitRepo.openOrInit(root).use { repo ->
            val first = assertNotNull(repo.headId())
            Files.writeString(root.resolve("a.md"), "two, longer\n")
            val second = assertNotNull(repo.commitAll("second", author))
            git(root, "reset", "-q", "--hard", first)
            git(root, "config", "filter.x.smudge", filterScript().toString())

            val error = assertFails { repo.fastForwardTo(second, first) }
            assertTrue("filter.x.smudge" in error.message.orEmpty(), "unhelpful error: ${error.message}")
            assertTrue("does not run programs" in error.message.orEmpty(), "unhelpful error: ${error.message}")
            assertEquals(first, repo.headId())
        }
        assertNothingRan()
    }

    /** docs/security-overview.md says so: jgit reads unchanged files through the filter too. */
    @Test
    fun `a clean vault that needs a repo-local filter does not open and says why`() {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            Files.writeString(fx.root.resolve(".gitattributes"), "*.md filter=x\n")
            runBlocking {
                engine.ingestExternalChanges(listOf(".gitattributes"))
                engine.write("note.md", "x\n", null, author)
            }
            fx.simulateCrash()
            assertTrue(GitCli.isWorkingTreeClean(fx.root))
            git(fx.root, "config", "filter.x.clean", filterScript().toString())

            val error = assertFails { fx.open() }
            assertTrue("filter.x.clean" in error.message.orEmpty(), "unhelpful error: ${error.message}")
            assertNothingRan()
        }
    }

    @Test
    fun `an unused repo-local filter does not stop the vault`() {
        VaultFixture.create().use { fx ->
            fx.open()
            fx.simulateCrash()
            git(fx.root, "config", "filter.x.clean", filterScript().toString())
            val engine = fx.open()
            val before = GitCli.commitCount(fx.root)
            runBlocking { engine.write("note.md", "x\n", null, author) }
            assertEquals(before + 1, GitCli.commitCount(fx.root))
            assertNothingRan()
        }
    }

    @Test
    fun `a normal vault still reads as definitely clean`() {
        val root = vault()
        GitRepo.openExisting(root).use { assertTrue(it.isDefinitelyClean()) }
    }
}
