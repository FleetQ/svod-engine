package dev.svod.engine.sync

import dev.svod.engine.core.Author
import dev.svod.engine.core.GitRepo
import org.eclipse.jgit.api.Git
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** Sync through a vault whose own config and hooks name programs: none of them may run. */
class HostileGitSyncTest {

    private val tools: Path = Files.createTempDirectory("svod-hostile-sync-")
    private val marker: Path = tools.resolve("ran")

    private fun script(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\ntouch '$marker'\nexit 1\n")
        check(path.toFile().setExecutable(true))
        return path
    }

    private fun vault(): Pair<Path, String> {
        val root = Files.createTempDirectory("svod-hostile-sync-vault-")
        val head = GitRepo.openOrInit(root).use { repo ->
            Files.writeString(root.resolve("a.md"), "one\n")
            assertNotNull(repo.commitAll("seed", Author("tester", "t@svod.test")))
        }
        return root to head
    }

    private fun bare(): Path = Files.createTempDirectory("svod-hostile-bare-").also {
        Git.init().setBare(true).setDirectory(it.toFile()).call().close()
    }

    @Test
    fun `push succeeds without running the vault's pre-push hook`() {
        val (root, head) = vault()
        script(root.resolve(".git/hooks/pre-push"))

        SyncGit(root).use { assertEquals(SyncGit.PushResult.OK, it.pushSync(bare().toString(), head, "v")) }
        assertFalse(Files.exists(marker), "the pre-push hook ran")
    }

    @Test
    fun `a configured uploadpack or receivepack does not run`() {
        val (root, head) = vault()
        val remote = bare().toString()
        val program = script(tools.resolve("pack.sh"))
        Files.writeString(
            root.resolve(".git/config"),
            Files.readString(root.resolve(".git/config")) +
                "[remote \"$remote\"]\n\turl = $remote\n\tuploadpack = $program\n\treceivepack = $program\n",
        )

        SyncGit(root).use { git ->
            assertFails { git.fetchSync(remote, "v") }
            // jgit's push command always sets its own receive-pack, so the push goes through without the program.
            assertEquals(SyncGit.PushResult.OK, git.pushSync(remote, head, "v"))
        }
        assertFalse(Files.exists(marker), "a program from the remote section ran")
    }
}
