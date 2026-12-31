package dev.svod.engine.sync

import dev.svod.engine.core.safeFs
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.revwalk.filter.RevFilter
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.treewalk.TreeWalk
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

/**
 * Read-only + network git access for sync: fetch/push over a remote, plus the ancestry and
 * tree reads the merge needs. Holds its OWN jgit handle (separate from the write-actor's
 * `GitRepo`); fetch writes only remote-tracking refs and push only reads, so neither races
 * the single writer. All ref-moving WRITES go back through the engine actor.
 *
 * Peer branches are fetched into the `refs/svodremote/` namespace so they never collide with
 * local refs.
 *
 * Every network call carries [timeoutSeconds]: jgit's default is 0 (wait forever), and a remote
 * that accepts the connection but never answers parks the thread in a blocking socket read that
 * coroutine cancellation cannot interrupt — the cycle, and every sync queued behind it, never ends.
 */
open class SyncGit(
    root: Path,
    private val timeoutSeconds: Int = TRANSPORT_TIMEOUT_SECONDS,
    /** False under `denyPrivateRemotes`: an HTTP redirect could lead past the host check. */
    followRedirects: Boolean = true,
) : AutoCloseable {

    companion object {
        /** Connect and per-read timeout for fetch/push (jgit applies it to both for HTTP). */
        const val TRANSPORT_TIMEOUT_SECONDS = 120
        private val log = LoggerFactory.getLogger(SyncGit::class.java)
        private val URL_USERINFO = Regex("""://[^/@\s]*@""")

        /**
         * One log line for a failed fetch/push: the root cause (e.g. `SocketTimeoutException: Read
         * timed out`), with any `user:token@` cut out of a URL that jgit put in the message.
         */
        internal fun describeFailure(e: Throwable): String {
            val cause = generateSequence(e) { it.cause }.last()
            return "${cause.javaClass.simpleName}: ${cause.message?.replace(URL_USERINFO, "://")}"
        }
    }

    private val repo: Repository = FileRepositoryBuilder()
        .setFS(safeFs(root.resolve(".git").toFile()))
        .setGitDir(root.resolve(".git").toFile())
        .setWorkTree(root.toFile())
        .build()
    private val git = Git(repo)

    init {
        // Persisted in the vault's .git/config, so turning the flag off again must take it back out.
        val pinned = repo.config.getString("http", null, "followRedirects") == "false"
        if (!followRedirects && !pinned) repo.config.apply { setString("http", null, "followRedirects", "false"); save() }
        if (followRedirects && pinned) repo.config.apply { unset("http", null, "followRedirects"); save() }
    }

    val branch: String get() = repo.branch

    /**
     * The plain branch sync runs through, or null for the default canonical ref `refs/svod/sync/<vaultId>`.
     * Set by [SyncEngine] at the start of each cycle (the vault's setting can change at runtime); every
     * fetch/push/[syncRef] below follows it. With a branch, the push is still non-force.
     */
    @Volatile
    var syncBranch: String? = null

    private fun canonicalRemoteRef(vaultId: String): String = syncBranch?.let { "refs/heads/$it" } ?: "refs/svod/sync/$vaultId"

    private fun trackingRef(vaultId: String): String = syncBranch?.let { "refs/svodremote/syncbranch/$it" } ?: "refs/svodremote/sync/$vaultId"

    fun fetch(remote: String) {
        git.fetch()
            .setRemote(remote)
            .setTimeout(timeoutSeconds)
            .setRefSpecs(RefSpec("+refs/heads/*:refs/svodremote/*"))
            .call()
    }

    /**
     * Fetch the canonical sync ref `refs/svod/sync/<vaultId>` into the local tracking ref
     * `refs/svodremote/sync/<vaultId>`. Force (`+`) only updates a tracking ref, never the vault.
     * A missing remote ref (no machine has pushed yet) is not an error — the tracking ref stays
     * absent and [syncRef] returns null.
     */
    open fun fetchSync(remote: String, vaultId: String) {
        syncBranch?.let { return fetchBranch(remote, it) }
        // A wildcard refspec matches zero refs without error when no machine has pushed the
        // canonical ref yet (first machine bootstrapping); a real transport failure still throws.
        git.fetch()
            .setRemote(remote)
            .setTimeout(timeoutSeconds)
            .setRefSpecs(RefSpec("+refs/svod/sync/*:refs/svodremote/sync/*"))
            .call()
    }

    /**
     * Fetch `refs/heads/[name]` into `refs/svodremote/syncbranch/[name]`. An explicit refspec fails when the
     * remote has no such branch (new or empty remote), which here means "nobody has pushed yet": the stale
     * tracking ref, if any, is dropped so [syncRef] returns null and the first push creates the branch.
     */
    private fun fetchBranch(remote: String, name: String) {
        try {
            git.fetch().setRemote(remote).setTimeout(timeoutSeconds)
                .setRefSpecs(RefSpec("+refs/heads/$name:refs/svodremote/syncbranch/$name"))
                .call()
        } catch (e: org.eclipse.jgit.api.errors.TransportException) {
            if (e.message?.contains("Remote does not have") != true) throw e
            repo.refDatabase.getRefsByPrefix("refs/svodremote/syncbranch/$name").firstOrNull { it.name == "refs/svodremote/syncbranch/$name" }?.let {
                repo.updateRef(it.name).apply { isForceUpdate = true }.delete()
            }
        }
    }

    /** The canonical sync head for [vaultId] as last fetched (null until a peer has pushed it). */
    fun syncRef(vaultId: String): String? = repo.resolve(trackingRef(vaultId))?.name

    /** Outcome of a canonical-ref push: pushed cleanly, rejected (a peer advanced it first), or a transport error. */
    enum class PushResult { OK, REJECTED, ERROR }

    /** Root cause of the last [pushSync] that ended [PushResult.ERROR] (credentials stripped); logged by [SyncEngine]. */
    @Volatile
    var lastPushFailure: String? = null
        protected set

    /**
     * Push [source] — the commit a sync cycle pinned (or a local branch name) — to the canonical sync
     * ref `refs/svod/sync/<vaultId>` on [remote], **non-force**: a non-fast-forward (another machine
     * pushed in between) is [PushResult.REJECTED] so the caller re-fetches/re-merges and retries. A
     * transport failure is [PushResult.ERROR]. Pushing the pinned commit, not the branch, keeps a
     * commit that landed after the cycle's snapshot out of this push; the next cycle sends it.
     */
    open fun pushSync(remote: String, source: String, vaultId: String): PushResult = try {
        val results = git.push().setRemote(remote).setTimeout(timeoutSeconds)
            .setRefSpecs(RefSpec("$source:${canonicalRemoteRef(vaultId)}"))
            .call()
        var ok = true
        for (result in results) for (update in result.remoteUpdates) {
            when (update.status) {
                RemoteRefUpdate.Status.OK, RemoteRefUpdate.Status.UP_TO_DATE -> {}
                else -> ok = false
            }
        }
        if (ok) PushResult.OK else PushResult.REJECTED
    } catch (e: Exception) {
        lastPushFailure = describeFailure(e)
        log.debug("push of sync ref for '$vaultId' failed: $lastPushFailure")
        PushResult.ERROR
    }

    /**
     * Best-effort mirror of the local [branch] to a browsable branch `refs/heads/main` on [remote],
     * force-updated. GitHub's web UI and desktop git clients (GitFox, etc.) list only heads + tags —
     * never the svod sync/backup refs (`refs/svod/sync/…`, `refs/svod/backup/…`) a vault actually
     * rides on — so without this a fully backed-up vault looks empty in the browser. Purely cosmetic
     * visibility: a failure is swallowed so it can never wedge or fail a cycle (the svod ref is truth).
     */
    fun mirrorToBrowsableBranch(remote: String, branch: String): Boolean = try {
        push(remote, "+refs/heads/$branch:refs/heads/main")
    } catch (_: Exception) {
        false
    }

    /** Push [refspec] to [remote]; true if every update was OK/UP_TO_DATE (not rejected). */
    fun push(remote: String, refspec: String): Boolean {
        val results = git.push().setRemote(remote).setTimeout(timeoutSeconds).setRefSpecs(RefSpec(refspec)).call()
        for (result in results) {
            for (update in result.remoteUpdates) {
                when (update.status) {
                    RemoteRefUpdate.Status.OK, RemoteRefUpdate.Status.UP_TO_DATE -> {}
                    else -> return false
                }
            }
        }
        return true
    }

    fun resolve(rev: String): String? = repo.resolve(rev)?.name

    /** Object id of a peer branch fetched under refs/svodremote/, or null. */
    fun remoteRef(branch: String): String? = repo.resolve("refs/svodremote/$branch")?.name

    /** Peer branches under refs/svodremote/<prefix>, as shortName → object id. */
    fun listRemoteBranches(prefix: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (ref in repo.refDatabase.getRefsByPrefix("refs/svodremote/$prefix")) {
            out[ref.name.removePrefix("refs/svodremote/")] = ref.objectId.name
        }
        return out
    }

    fun isAncestor(maybeAncestor: String, descendant: String): Boolean = RevWalk(repo).use { rw ->
        rw.isMergedInto(rw.parseCommit(ObjectId.fromString(maybeAncestor)), rw.parseCommit(ObjectId.fromString(descendant)))
    }

    fun mergeBase(a: String, b: String): String? = RevWalk(repo).use { rw ->
        rw.revFilter = RevFilter.MERGE_BASE
        rw.markStart(rw.parseCommit(ObjectId.fromString(a)))
        rw.markStart(rw.parseCommit(ObjectId.fromString(b)))
        rw.next()?.name
    }

    /** Tracked files at [commit] as path → blob id. */
    fun filesAt(commit: String): Map<String, String> {
        val tree = RevWalk(repo).use { it.parseCommit(ObjectId.fromString(commit)).tree }
        val out = LinkedHashMap<String, String>()
        TreeWalk(repo).use { tw ->
            tw.addTree(tree)
            tw.isRecursive = true
            while (tw.next()) out[tw.pathString] = tw.getObjectId(0).name
        }
        return out
    }

    fun read(commit: String, path: String): String? = readBytes(commit, path)?.let { String(it, UTF_8) }

    /** The exact blob bytes — what a merge must write, so an attachment is never round-tripped through text. */
    fun readBytes(commit: String, path: String): ByteArray? {
        val tree = RevWalk(repo).use { it.parseCommit(ObjectId.fromString(commit)).tree }
        TreeWalk.forPath(repo, path, tree)?.use { return repo.open(it.getObjectId(0)).bytes }
        return null
    }

    override fun close() {
        git.close()
        repo.close()
    }
}
