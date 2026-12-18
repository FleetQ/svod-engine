package dev.svod.engine.sync

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.mcp.AuditChainReport
import dev.svod.engine.mcp.AuditLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs the commands of docs/restore-from-backup.md against a local bare repository: back a vault up,
 * restore it into a new folder with plain git, copy the audit log back, and open it with the engine.
 */
class BackupRestoreRoundTripTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val author = Author("tester", "t@svod.test")

    private fun git(dir: Path?, vararg args: String): String {
        val cmd = mutableListOf("git")
        if (dir != null) cmd += listOf("-C", dir.toString())
        cmd += args
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        pb.environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
        val p = pb.start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "git ${args.toList()} timed out")
        assertEquals(0, p.exitValue(), "git ${args.toList()} failed: $out")
        return out
    }

    private fun bareRemote(): Path = Files.createTempDirectory("svod-restore-bare-").also {
        Git.init().setBare(true).setDirectory(it.toFile()).call().close()
    }

    private fun roundTrip(syncBranch: String?) = runBlocking {
        val bare = bareRemote()
        val srcDir = Files.createTempDirectory("svod-restore-src-")
        val src = SvodEngine.open(srcDir, scope)
        val destParent = Files.createTempDirectory("svod-restore-dest-")
        val dest = destParent.resolve("vault")
        try {
            src.write("top.md", "# Top\n\nhello", null, author)
            src.write("sub/folder/deep.md", "# Deep\n\nnested", null, author)
            src.write("бележка.md", "# Бележка\n\nкирилица", null, author)

            val log = AuditLog(srcDir.resolve(".svod/audit/audit.log"))
            log.record("agent-1", "write", "ok", path = "top.md")
            log.record("agent-1", "read", "ok", path = "sub/folder/deep.md")

            val settings = SvodConfig.BackupSettings(bare.toString(), true, syncBranch = syncBranch)
            val backup = BackupService(listOf(BackupService.Binding("team", srcDir, settings, null)))
            assertEquals("ok", backup.backupNow("team").status)
            FileRepositoryBuilder().setGitDir(bare.toFile()).setBare().build().use { repo ->
                assertEquals(src.head(), repo.resolve("refs/svod/backup/team")?.name)
                if (syncBranch != null) assertNull(repo.resolve("refs/heads/main"), "syncBranch must skip the main mirror")
            }

            // The restore, exactly as the page writes it (placeholders filled in).
            git(null, "init", "-b", "main", dest.toString())
            git(dest, "fetch", bare.toString(), "refs/svod/backup/team")
            git(dest, "reset", "--hard", "FETCH_HEAD")

            assertEquals(src.head(), git(dest, "rev-parse", "HEAD").trim())
            assertEquals("# Top\n\nhello", Files.readString(dest.resolve("top.md")))
            assertEquals("# Deep\n\nnested", Files.readString(dest.resolve("sub/folder/deep.md")))
            assertEquals("# Бележка\n\nкирилица", Files.readString(dest.resolve("бележка.md")))
            // .svod/ is gitignored: neither the audit log nor backup.json travels in the backup.
            assertFalse(Files.exists(dest.resolve(".svod")), ".svod/ must not be restored from git")

            // Step: copy the audit log back from the file-level copy before the first start.
            Files.createDirectories(dest.resolve(".svod/audit"))
            Files.copy(srcDir.resolve(".svod/audit/audit.log"), dest.resolve(".svod/audit/audit.log"))
            val report = AuditLog.verify(dest.resolve(".svod/audit/audit.log"))
            assertEquals(AuditChainReport.Status.OK, report.status)
            assertEquals(2, report.chained)

            // The engine opens the clone as a vault and sees every note.
            val restored = SvodEngine.open(dest, scope)
            try {
                assertEquals(src.head(), restored.head())
                assertEquals(src.list().sorted(), restored.list().sorted())
                assertEquals("# Бележка\n\nкирилица", restored.read("бележка.md")?.text)
            } finally {
                restored.close()
            }
        } finally {
            src.close()
        }
    }

    @Test
    fun `a vault restores from refs svod backup with plain git and opens with its audit log`() = roundTrip(null)

    @Test
    fun `the restore works when syncBranch skipped the browsable main mirror`() = roundTrip("shared")
}
