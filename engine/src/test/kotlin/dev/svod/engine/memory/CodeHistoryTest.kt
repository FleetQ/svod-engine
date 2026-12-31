package dev.svod.engine.memory

import dev.svod.engine.core.GitCli
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Date
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Writes [files] into the code repository at [root] and commits them with the given author and committer times. */
internal fun commitCode(root: Path, at: Instant, vararg files: String, text: String = "x", authored: Instant = at) {
    Git.init().setDirectory(root.toFile()).call().use { git ->
        files.forEach { f ->
            val p = root.resolve(f)
            Files.createDirectories(p.parent)
            Files.writeString(p, text)
            git.add().addFilepattern(f).call()
        }
        val utc = TimeZone.getTimeZone("UTC")
        git.commit()
            .setAuthor(PersonIdent("dev", "dev@example.com", Date.from(authored), utc))
            .setCommitter(PersonIdent("dev", "dev@example.com", Date.from(at), utc))
            .setMessage("change")
            .setSign(false)
            .call()
    }
}

/** The read-only git reader behind `lint --code-root`'s changed-code-ref check. */
class CodeHistoryTest {

    private val t0 = Instant.parse("2026-01-10T12:00:00Z")

    private fun temp(): Path = Files.createTempDirectory("svod-code-history-")

    @Test
    fun `open returns null without a usable full history`() {
        val plain = temp()
        Files.writeString(plain.resolve("a.txt"), "x")
        assertNull(CodeHistory.open(plain))

        val empty = temp()
        Git.init().setDirectory(empty.toFile()).call().close()
        assertNull(CodeHistory.open(empty))

        val origin = temp()
        commitCode(origin, t0, "src/a.kt", text = "1")
        commitCode(origin, t0.plusSeconds(60), "src/a.kt", text = "2")
        val shallow = temp().resolve("clone")
        val proc = ProcessBuilder("git", "clone", "-q", "--depth", "1", origin.toUri().toString(), shallow.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "shallow clone failed" }
        assertNull(CodeHistory.open(shallow))
        assertNotNull(CodeHistory.open(origin))
    }

    @Test
    fun `lastChangedEpoch is the committer time of the last commit touching the file`() {
        val root = temp()
        commitCode(root, t0, "src/a.kt", "src/b.kt")
        val later = t0.plusSeconds(3600)
        commitCode(root, later, "src/a.kt", text = "2", authored = t0.minusSeconds(3600))
        Files.writeString(root.resolve("src/untracked.kt"), "x")

        val history = assertNotNull(CodeHistory.open(root))
        assertEquals(later.epochSecond, history.lastChangedEpoch("src/a.kt"))
        assertEquals(t0.epochSecond, history.lastChangedEpoch("src/b.kt"))
        assertNull(history.lastChangedEpoch("src/untracked.kt"))
        // Pathspecs are literal: no glob magic.
        assertNull(history.lastChangedEpoch("src/*.kt"))

        // A subdirectory code root resolves paths relative to itself.
        val sub = assertNotNull(CodeHistory.open(root.resolve("src")))
        assertEquals(later.epochSecond, sub.lastChangedEpoch("a.kt"))
    }

    private fun script(path: Path, marker: Path, body: String = "exit 0"): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\ntouch '$marker'\n$body\n")
        check(path.toFile().setExecutable(true))
        return path
    }

    private fun git(dir: Path, vararg args: String): String {
        val (code, out) = GitCli.run(dir, *args)
        assertEquals(0, code, "git ${args.joinToString(" ")}: $out")
        return out
    }

    @Test
    fun `programs named in a code root's config and hooks do not run`() {
        val root = temp()
        val tools = temp()
        val marker = tools.resolve("ran")
        commitCode(root, t0, "src/a.kt")
        val gpg = script(
            tools.resolve("gpg.sh"), marker,
            """
            cat >/dev/null
            echo '-----BEGIN PGP SIGNATURE-----'
            echo
            echo 'abc'
            echo '-----END PGP SIGNATURE-----'
            printf '\n[GNUPG:] SIG_CREATED D 1 8 00 1 ABC\n' >&2
            """.trimIndent(),
        )
        git(root, "config", "gpg.program", gpg.toString())
        Files.writeString(root.resolve("src/a.kt"), "signed")
        git(root, "-c", "user.name=dev", "-c", "user.email=dev@example.com", "commit", "-q", "-S", "-a", "-m", "signed")
        val signedAt = git(root, "log", "--no-show-signature", "-n", "1", "--format=%ct").toLong()
        git(root, "config", "log.showSignature", "true")
        git(root, "config", "core.fsmonitor", script(tools.resolve("fsmonitor.sh"), marker, "exit 1").toString())
        script(root.resolve(".git/hooks/post-index-change"), marker)
        Files.deleteIfExists(marker)
        GitCli.run(root, "log", "-n", "1", "--format=%ct")
        assertTrue(Files.exists(marker), "control: git log should have run gpg.program")
        Files.delete(marker)

        val history = assertNotNull(CodeHistory.open(root))
        assertEquals(signedAt, history.lastChangedEpoch("src/a.kt"))
        assertFalse(Files.exists(marker), "a program named by the code root ran")
    }

    @Test
    fun `a partial clone does not fetch missing history`() {
        val origin = temp()
        commitCode(origin, t0, "src/a.kt", text = "1")
        commitCode(origin, t0.plusSeconds(60), "src/a.kt", text = "2")
        git(origin, "config", "uploadpack.allowFilter", "true")
        val clone = temp().resolve("clone")
        git(temp(), "clone", "-q", "--filter=tree:0", origin.toUri().toString(), clone.toString())
        val tools = temp()
        val marker = tools.resolve("ran")
        git(clone, "config", "remote.origin.uploadpack", script(tools.resolve("pack.sh"), marker, "exit 1").toString())
        GitCli.run(clone, "log", "-n", "1", "--format=%ct", "--", "src/a.kt")
        assertTrue(Files.exists(marker), "control: git log should have fetched lazily")
        Files.delete(marker)

        val history = assertNotNull(CodeHistory.open(clone))
        assertNull(history.lastChangedEpoch("src/a.kt"))
        assertTrue(history.failed)
        assertFalse(Files.exists(marker), "git log ran the configured uploadpack")
    }

    @Test
    fun `a failing git log is remembered, a file without commits is not a failure`() {
        val root = temp()
        commitCode(root, t0, "src/a.kt", "src/b.kt")
        val history = assertNotNull(CodeHistory.open(root))
        assertEquals(t0.epochSecond, history.lastChangedEpoch("src/a.kt"))
        assertNull(history.lastChangedEpoch("src/untracked.kt"))
        assertFalse(history.failed)

        check(root.resolve(".git").toFile().deleteRecursively())
        assertNull(history.lastChangedEpoch("src/b.kt"))
        assertTrue(history.failed)
        // Answers from before the failure are kept.
        assertEquals(t0.epochSecond, history.lastChangedEpoch("src/a.kt"))
    }
}
