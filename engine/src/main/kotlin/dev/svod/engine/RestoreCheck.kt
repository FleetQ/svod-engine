package dev.svod.engine

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.lifecycle.BackupConfigStore
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.security.SecretScanner
import dev.svod.engine.security.Secrets
import dev.svod.engine.sync.RemoteGuard
import dev.svod.engine.sync.SyncGit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.RefSpec
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

private data class RestoreFinding(
    val check: String,
    val vault: String,
    val level: String,
    val path: String,
    val message: String,
    val fix: String? = null,
)

/** The backup commit that was fetched into the temp copy. */
private data class FetchedBackup(val id: ObjectId, val epochSeconds: Long)

private val URL_USERINFO = Regex("""://[^/@\s]*@""")

/**
 * Rehearses the restore of docs/restore-from-backup.md for each vault with a backup: fetches
 * `refs/svod/backup/<vaultId>` into a fresh temp folder, checks it out, opens and lints it with the engine and compares
 * it with the live vault's HEAD. Returns the report lines and exit code: 1 when a vault has a `fail` finding, else 0.
 * Never writes into a vault or to the remote, takes no lock on the live vault and always deletes the temp folder.
 * Findings hold only counts, commit ids and the configured remote (never the resolved one), never note text.
 */
internal fun restoreCheckReport(
    config: SvodConfig,
    vaultId: String? = null,
    json: Boolean = false,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
): Pair<List<String>, Int> {
    val vaults = config.resolvedVaults().filter { vaultId == null || it.id == vaultId }
    require(vaultId == null || vaults.isNotEmpty()) { "unknown vault: $vaultId" }

    val findings = ArrayList<RestoreFinding>()
    var skipped = 0
    for (v in vaults) {
        val root = Paths.get(v.path)
        fun add(check: String, level: String, message: String, fix: String? = null) {
            findings += RestoreFinding(check, v.id, level, v.path, message, fix)
        }
        // Same precedence as SvodNode.backupBindingFor: a runtime setting in .svod/backup.json wins.
        val cfg = BackupConfigStore(root).load()?.let {
            SvodConfig.BackupSettings(it.remote, it.enabled, syncEnabled = it.syncEnabled)
        } ?: config.backupFor(v.id)
        if (cfg == null || !cfg.enabled) {
            val named = vaultId != null
            if (!named) skipped++
            add("backup-config", if (named) "fail" else "warn", "no backup configured", "set up a backup for this vault")
        } else if (cfg.isSynced()) {
            skipped++
            add(
                "backup-config", "warn",
                "synced vault: its sync remote is the off-site copy; restore with svod-engine clone",
                "rehearse the restore with svod-engine clone",
            )
        } else {
            checkRestore(config, v.id, root, cfg.remote, nowEpoch, ::add)
        }
    }

    val failed = findings.filter { it.level == "fail" }.map { it.vault }.distinct().size
    val ok = vaults.size - failed - skipped
    val code = if (failed > 0) 1 else 0
    if (!json) {
        val lines = findings.map { "vault ${it.vault}: ${it.check} ${it.level} ${it.message}" }
        return (lines + "restore-check: ${vaults.size} vaults, $ok ok, $failed failed, $skipped skipped") to code
    }
    val obj = buildJsonObject {
        put("command", "restore-check")
        put("exitCode", code)
        putJsonObject("summary") {
            put("vaults", vaults.size)
            put("ok", ok)
            put("failed", failed)
            put("skipped", skipped)
        }
        putJsonArray("findings") {
            findings.forEach { f ->
                addJsonObject {
                    put("check", f.check)
                    put("vault", f.vault)
                    put("level", f.level)
                    put("path", f.path)
                    put("message", f.message)
                    put("fix", f.fix)
                }
            }
        }
    }
    return listOf(obj.toString()) to code
}

private fun checkRestore(
    config: SvodConfig,
    id: String,
    root: Path,
    configuredRemote: String,
    nowEpoch: Long,
    add: (check: String, level: String, message: String, fix: String?) -> Unit,
) {
    // The configured remote is a credential-free URL or a secret ref; strip userinfo in case a hand edit put one there.
    val shown = configuredRemote.replace(URL_USERINFO, "://")
    val remoteFix = "check the backup remote and its secret, then run a backup"
    val remote = try {
        Secrets.resolve(configuredRemote).also { RemoteGuard(config.denyPrivateRemotes).check(it) }
    } catch (e: RemoteGuard.Refused) {
        return add("backup-ref", "fail", "$shown: ${e.message}", remoteFix)
    } catch (e: Exception) {
        return add("backup-ref", "fail", "cannot resolve the remote $shown: ${e.javaClass.simpleName}", remoteFix)
    }

    val tmp = Files.createTempDirectory("svod-restore-check-")
    try {
        val copy = tmp.resolve("vault")
        val ref = "refs/svod/backup/$id"
        val backup = try {
            Git.init().setInitialBranch("main").setDirectory(copy.toFile()).call().use { git ->
                // As SyncGit does under denyPrivateRemotes: a redirect could lead past the host check.
                if (config.denyPrivateRemotes) {
                    git.repository.config.apply { setString("http", null, "followRedirects", "false"); save() }
                }
                git.fetch()
                    .setRemote(remote)
                    .setRefSpecs(RefSpec("+$ref:$ref"))
                    .setTimeout(SyncGit.TRANSPORT_TIMEOUT_SECONDS)
                    .call()
                val fetched = checkNotNull(git.repository.resolve(ref)) { "Remote does not have $ref" }
                RevWalk(git.repository).use { FetchedBackup(fetched, it.parseCommit(fetched).commitTime.toLong()) }
            }
        } catch (e: Exception) {
            val missing = (e is TransportException || e is IllegalStateException) &&
                e.message?.contains("Remote does not have") == true
            val message = if (missing) {
                "backup ref $ref not found on the remote"
            } else {
                "cannot fetch $ref from $shown: " +
                    SyncGit.describeFailure(e).replace(remote, shown).replace(URL_USERINFO, "://")
            }
            return add("backup-ref", "fail", message, remoteFix)
        }
        add("backup-ref", "ok", "$ref fetched from $shown", null)
        checkOpen(config, copy, backup, nowEpoch, add)
        checkFresh(root, backup, add)
    } finally {
        deleteTree(tmp)
    }
}

private fun checkOpen(
    config: SvodConfig,
    copy: Path,
    backup: FetchedBackup,
    nowEpoch: Long,
    add: (check: String, level: String, message: String, fix: String?) -> Unit,
) {
    val openFix = "run a new backup and rehearse again"
    try {
        Git.open(copy.toFile()).use { it.reset().setMode(ResetCommand.ResetType.HARD).setRef(backup.id.name).call() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(copy, scope, SecretScanner(config.secretScanning)).use { engine ->
            runBlocking {
                val head = engine.head()
                if (head != backup.id.name) {
                    add("restore-open", "fail", "restored head ${head?.take(12)} differs from the backup ${backup.id.name.take(12)}", openFix)
                } else {
                    add("restore-open", "ok", "opened the restored copy at ${head.take(12)}: ${engine.list().size} notes", null)
                }
                val lint = VaultLint.run(engine, 180, nowEpoch, scanSecrets = true)
                val failing = lint.count { VaultLint.level(it.kind) == "fail" }
                add(
                    "restore-lint", if (failing == 0) "ok" else "warn",
                    "lint: ${lint.size} findings, $failing failing",
                    if (failing == 0) null else "run svod-engine lint on the vault",
                )
            }
        }
    } catch (e: Exception) {
        add("restore-open", "fail", "cannot open the restored copy: ${e.javaClass.simpleName}", openFix)
    }
}

/** Compares the backup with the live HEAD, reading the live repository without the vault lock. */
private fun checkFresh(
    root: Path,
    backup: FetchedBackup,
    add: (check: String, level: String, message: String, fix: String?) -> Unit,
) {
    val time = "backup commit ${Instant.ofEpochSecond(backup.epochSeconds)}"
    val fix = "run a backup now and check the backup schedule"
    fun warn(message: String) = add("backup-fresh", "warn", "$message ($time)", fix)
    if (!Files.isDirectory(root.resolve(".git"))) return warn("live vault not found, nothing to compare with")
    try {
        FileRepositoryBuilder().setGitDir(root.resolve(".git").toFile()).setWorkTree(root.toFile()).build().use { repo ->
            val head = repo.resolve(Constants.HEAD) ?: return warn("the live vault has no commit")
            if (head == backup.id) return add("backup-fresh", "ok", "backup equals the live HEAD ($time)", null)
            if (!repo.objectDatabase.has(backup.id)) return warn("the backup commit is not in the live vault's history")
            RevWalk(repo).use { walk ->
                val headCommit = walk.parseCommit(head)
                val backupCommit = walk.parseCommit(backup.id)
                if (!walk.isMergedInto(backupCommit, headCommit)) {
                    return warn("the backup is not an ancestor of the live HEAD")
                }
                walk.reset()
                walk.markStart(headCommit)
                walk.markUninteresting(backupCommit)
                val behind = walk.count()
                warn("backup is $behind ${if (behind == 1) "commit" else "commits"} behind the live HEAD")
            }
        }
    } catch (e: IOException) {
        warn("cannot read the live vault: ${e.javaClass.simpleName}")
    }
}

/** Deletes the temp folder. The walk does not follow symlinks, so a link in a backup cannot lead outside it. */
private fun deleteTree(dir: Path) {
    fun remove(p: Path) {
        // Git object files are read-only, which blocks deletion on some file systems.
        if (!Files.isSymbolicLink(p)) p.toFile().setWritable(true)
        Files.delete(p)
    }
    Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            remove(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
            remove(d)
            return FileVisitResult.CONTINUE
        }
    })
}
