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
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.util.FS
import java.io.File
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

/** Up to the last `@` before the path, as jgit reads it: a password may itself hold an unescaped `@`. */
private val URL_USERINFO = Regex("""://[^/\s]*@""")

/** BackupService skips the push while HEAD is the commit it last pushed, even when the remote has lost that commit. */
private const val NEW_BACKUP = "run a backup; if it answers noChange, change a note first, because the engine skips a commit it already pushed"

private const val TEMP_SPACE_FIX = "free space in the temp folder or set -Djava.io.tmpdir to a larger disk, then rehearse again"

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
        val saved = try {
            BackupConfigStore(root).load()
        } catch (e: Exception) {
            // One unreadable file must not stop the other vaults' checks; the parser's message quotes the file, so drop it.
            add(
                "backup-config", "fail", "cannot read .svod/backup.json: ${e.javaClass.simpleName}",
                "repair or remove .svod/backup.json, then set the backup up again",
            )
            continue
        }
        val cfg = saved?.let {
            SvodConfig.BackupSettings(it.remote, it.enabled, syncEnabled = it.syncEnabled)
        } ?: config.backupFor(v.id)
        if (cfg == null && !Files.exists(root.resolve(".git"))) {
            // The setting made through the App API lives in the vault folder: gone is not the same as never configured.
            // An unmounted disk leaves its empty mount point behind, so an existing folder alone proves nothing.
            add(
                "backup-config", "fail", "vault folder not found or holds no git repository, so its backup setting cannot be read",
                "mount or restore the vault folder, or set the vault's backup in config.json, then rehearse again",
            )
        } else if (cfg == null || !cfg.enabled) {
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

/**
 * jgit resolves a relative local path against the repository's work tree: the live vault for a backup, but the temp
 * folder here. Make such a [remote] absolute against [root]; any other remote is returned unchanged.
 */
private fun anchorRelativePath(remote: String, root: Path): String {
    val uri = runCatching { URIish(remote) }.getOrNull() ?: return remote
    val path = uri.path
    if (uri.scheme != null || uri.host != null || path.isNullOrBlank() || File(path).isAbsolute) return remote
    val base = runCatching { root.toRealPath() }.getOrDefault(root.toAbsolutePath())
    return FS.DETECTED.resolve(base.toFile(), path).toPath().normalize().toString()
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
    // No advice to back up here: the copy on the remote may be the only good one, and a backup force-pushes over it.
    val remoteFix = "check the backup remote and its secret, then rehearse again"
    val remote = try {
        val resolved = Secrets.resolve(configuredRemote)
        RemoteGuard(config.denyPrivateRemotes).check(resolved)
        anchorRelativePath(resolved, root)
    } catch (e: RemoteGuard.Refused) {
        return add("backup-ref", "fail", "$shown: ${e.message}", remoteFix)
    } catch (e: Exception) {
        return add("backup-ref", "fail", "cannot resolve the remote $shown: ${e.javaClass.simpleName}", remoteFix)
    }

    // jgit's messages carry the URL without its password, so userinfo is cut first and one spelling is left to replace.
    fun redact(text: String): String {
        val plain = text.replace(URL_USERINFO, "://")
        val url = remote.replace(URL_USERINFO, "://")
        val cut = if (url.isBlank()) plain else plain.replace(url, shown)
        // An UnknownHostException names the host alone; behind a secret ref that is part of the hidden remote.
        val host = runCatching { URIish(remote).host }.getOrNull()
        return if (host.isNullOrBlank() || host in shown) cut else cut.replace(host, "(remote host)")
    }

    val tmp = Files.createTempDirectory("svod-restore-check-")
    // Ctrl-C or a kill skips `finally`; the copy holds the vault's notes, so it must not stay behind.
    val onExit = Thread { deleteTreeRetrying(tmp) }
    Runtime.getRuntime().addShutdownHook(onExit)
    try {
        val copy = tmp.resolve("vault")
        val ref = "refs/svod/backup/$id"
        val backup = try {
            // Not Git.init(): it reads GIT_DIR from the environment (set inside a git hook) and would fetch into that repository.
            FileRepositoryBuilder().setGitDir(copy.resolve(".git").toFile()).setWorkTree(copy.toFile()).build().use { repo ->
                repo.create(false)
                repo.config.apply {
                    // As SyncBootstrap does: a global autocrlf would rewrite the notes on check-out.
                    setBoolean("core", null, "autocrlf", false)
                    // As SyncGit does under denyPrivateRemotes: a redirect could lead past the host check.
                    if (config.denyPrivateRemotes) setString("http", null, "followRedirects", "false")
                    save()
                }
                Git(repo).fetch()
                    .setRemote(remote)
                    .setRefSpecs(RefSpec("+$ref:$ref"))
                    .setTimeout(SyncGit.TRANSPORT_TIMEOUT_SECONDS)
                    .call()
                val fetched = checkNotNull(repo.resolve(ref)) { "Remote does not have $ref" }
                RevWalk(repo).use { FetchedBackup(fetched, it.parseCommit(fetched).commitTime.toLong()) }
            }
        } catch (e: Exception) {
            val missing = (e is TransportException || e is IllegalStateException) &&
                e.message?.contains("Remote does not have") == true
            val message = if (missing) {
                "backup ref $ref not found on the remote"
            } else {
                "cannot fetch $ref from $shown: " + redact(SyncGit.describeFailure(e))
            }
            val fix = when {
                missing -> "check the backup remote, then $NEW_BACKUP"
                outOfSpace(e) -> TEMP_SPACE_FIX
                else -> remoteFix
            }
            return add("backup-ref", "fail", message, fix)
        }
        add("backup-ref", "ok", "$ref fetched from $shown", null)
        checkOpen(config, copy, backup, nowEpoch, add)
        checkFresh(root, backup, add)
    } finally {
        // A failed cleanup is reported, not thrown: it must not replace the results of every vault.
        if (!deleteTreeRetrying(tmp)) add("temp-copy", "warn", "cannot delete the temp folder $tmp", "delete it by hand; it holds a copy of the vault")
        runCatching { Runtime.getRuntime().removeShutdownHook(onExit) } // throws when the JVM is already shutting down
    }
}

private fun checkOpen(
    config: SvodConfig,
    copy: Path,
    backup: FetchedBackup,
    nowEpoch: Long,
    add: (check: String, level: String, message: String, fix: String?) -> Unit,
) {
    val openFix = "rehearse again; if it fails again and the live vault is intact, $NEW_BACKUP"
    try {
        Git.open(copy.toFile()).use { it.reset().setMode(ResetCommand.ResetType.HARD).setRef(backup.id.name).call() }
        // The engine writes its lock and scaffold under these paths; a link there would lead it outside the temp folder,
        // e.g. to the live vault's own lock file.
        val svodDir = copy.resolve(".svod")
        val link = listOf(svodDir, svodDir.resolve("lock"), copy.resolve(".trash")).firstOrNull { Files.isSymbolicLink(it) }
            ?.let { copy.relativize(it).toString().replace('\\', '/') }
        if (link != null) {
            return add(
                "restore-open", "fail", "not opened: $link is a symbolic link in the backup and may lead outside the copy",
                "stop tracking $link in the vault (git rm --cached, then commit) and run a new backup",
            )
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(copy, scope, SecretScanner(config.secretScanning)).use { engine ->
            runBlocking {
                val opened = "opened the restored copy at ${backup.id.name.take(12)}: ${engine.diskStats().notes} notes"
                // The reset put HEAD on the backup commit, so another HEAD is the engine's own recovery commit on open,
                // e.g. for a tracked `.svod/lock`. The backup restored all the same.
                if (engine.head() == backup.id.name) {
                    add("restore-open", "ok", opened, null)
                } else {
                    add("restore-open", "warn", "$opened; the engine added a recovery commit on open", "check that the vault's .gitignore lists .svod/")
                }
                try {
                    val lint = VaultLint.run(engine, 180, nowEpoch, scanSecrets = true)
                    val failing = lint.count { VaultLint.level(it.kind) == "fail" }
                    add(
                        "restore-lint", if (failing == 0) "ok" else "warn",
                        "lint: ${lint.size} findings, $failing failing",
                        if (failing == 0) null else "run svod-engine lint on the vault",
                    )
                } catch (e: Exception) {
                    // E.g. a note that is not UTF-8. Lint never decides whether a backup can be restored.
                    add("restore-lint", "warn", "lint could not run: ${e.javaClass.simpleName}", "run svod-engine lint on the vault")
                }
            }
        }
    } catch (e: Exception) {
        if (outOfSpace(e)) {
            add("restore-open", "fail", "not checked: no space left in the temp folder for the restored copy", TEMP_SPACE_FIX)
        } else {
            add("restore-open", "fail", "cannot open the restored copy: ${e.javaClass.simpleName}", openFix)
        }
    }
}

/** True when the temp folder ran full, which says nothing about the backup itself. */
private fun outOfSpace(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
    val m = it.message.orEmpty()
    "No space left on device" in m || "not enough space on the disk" in m
}

/** Compares the backup with the live HEAD, reading the live repository without the vault lock. */
private fun checkFresh(
    root: Path,
    backup: FetchedBackup,
    add: (check: String, level: String, message: String, fix: String?) -> Unit,
) {
    val time = "backup commit ${Instant.ofEpochSecond(backup.epochSeconds)}"
    // A backup force-pushes the live branch, so it is the right advice only when the live vault contains the backup.
    val keepFix = "do not run a backup yet, it would replace this one: find out why the live vault lacks this commit, and restore from the backup if the vault was lost"
    fun warn(message: String, fix: String = keepFix) = add("backup-fresh", "warn", "$message ($time)", fix)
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
                warn(
                    "backup is $behind ${if (behind == 1) "commit" else "commits"} behind the live HEAD",
                    "run a backup now and check the backup schedule",
                )
            }
        }
    } catch (e: Exception) {
        // Not only IOException: iterating a RevWalk wraps it in the unchecked RevWalkException, which would end the whole run.
        warn("cannot read the live vault: ${e.javaClass.simpleName}")
    }
}

/** [deleteTree], tried again when a file appears or vanishes during the walk; false when [dir] is still there. */
private fun deleteTreeRetrying(dir: Path): Boolean {
    repeat(5) { attempt ->
        if (attempt > 0) Thread.sleep(100)
        try {
            if (Files.exists(dir)) deleteTree(dir)
            return true
        } catch (_: IOException) {
            // next attempt
        }
    }
    return !Files.exists(dir)
}

/** Deletes the temp folder. The walk does not follow symlinks, so a link in a backup cannot lead outside it. */
private fun deleteTree(dir: Path) {
    fun remove(p: Path) {
        // Git object files are read-only, which blocks deletion on some file systems.
        if (!Files.isSymbolicLink(p)) p.toFile().setWritable(true)
        Files.deleteIfExists(p)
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
