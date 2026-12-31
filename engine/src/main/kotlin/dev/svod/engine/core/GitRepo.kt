package dev.svod.engine.core

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEditor
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.treewalk.WorkingTreeIterator
import org.eclipse.jgit.treewalk.filter.AndTreeFilter
import org.eclipse.jgit.treewalk.filter.PathFilter
import org.eclipse.jgit.treewalk.filter.PathFilterGroup
import org.eclipse.jgit.treewalk.filter.TreeFilter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Thin durability layer over jgit. The working tree is the live state; git is the
 * append-only history that guarantees a "lost" file is always recoverable.
 *
 * Not thread-safe by design: the writing instance is invoked exclusively from the single
 * write-actor thread, which serializes all access. A separate read-only instance
 * ([openExisting], see [VaultReader]) may be used beside the writer.
 */
/** Commit trailer naming the agent that acted for a person (ADR-0020). */
private const val AGENT_TRAILER = "Svod-Agent:"

/** Every line ending a caller could use; the trailer filter must see at least what any reader splits on. */
private val LINE_BREAK = Regex("\r\n|\r|\n")

class GitRepo private constructor(
    private val repo: Repository,
    private val git: Git,
    /**
     * Identity recorded as the git *committer* on every commit (the *author* stays the caller —
     * the agent/UI that made the change). On a synced machine this is the host id, so history and
     * the conflict UI can show "edited on machineA vs machineB". Null ⇒ committer = author.
     */
    private val committer: Author? = null,
) : AutoCloseable {

    private fun agentTrailer(message: String): String? =
        message.trim().substringAfterLast("\n\n").split('\n')
            .firstOrNull { it.startsWith(AGENT_TRAILER) }?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * The `Svod-Agent` trailer is engine-owned: a line with that key arriving inside caller-built text
     * (a path with a newline ends up in "write: <path>") is dropped, so a client cannot fake whose
     * agent made a commit (ADR-0020). Messages without such a line are untouched byte for byte.
     */
    private fun withAgentTrailer(message: String, author: Author): String {
        val clean = if (!message.contains(AGENT_TRAILER, ignoreCase = true)) message
        else message.split(LINE_BREAK).filterNot { it.trimStart().startsWith(AGENT_TRAILER, ignoreCase = true) }.joinToString("\n")
        return if (author.agent == null) clean else "$clean\n\n$AGENT_TRAILER ${author.agent}"
    }

    private fun committerIdent(author: Author): PersonIdent =
        committer?.let { PersonIdent(it.name, it.email) } ?: PersonIdent(author.name, author.email)

    /**
     * Content-addressed blob id of [bytes] — identical to `git hash-object`. Computed
     * without writing anything, so it is safe to call for revision comparisons.
     */
    fun blobId(bytes: ByteArray): Revision =
        repo.newObjectInserter().use { it.idFor(Constants.OBJ_BLOB, bytes).name() }

    fun headId(): String? = repo.resolve(Constants.HEAD)?.name

    /**
     * Stage the entire working tree (additions, modifications and deletions) and commit
     * with [author] as both author and committer. Returns the new commit id, or the
     * current HEAD if there was nothing to commit. Temp files and `.svod/` are ignored
     * via `.gitignore`, so they are never staged.
     */
    fun commitAll(message: String, author: Author): String? {
        stageAll()
        val status = status()
        val nothingStaged = status.added.isEmpty() && status.changed.isEmpty() && status.removed.isEmpty()
        if (nothingStaged) return headId()

        val commit = git.commit()
            .setAuthor(PersonIdent(author.name, author.email))
            .setCommitter(committerIdent(author))
            .setMessage(withAgentTrailer(message, author))
            .setSign(false)
            .call()
        return commit.name
    }

    /**
     * Stages the whole working tree. jgit reads every file through its filter, changed or not, and reports a refused
     * one only as "Exception caught during execution of add command", so the reason is put in front.
     */
    private fun stageAll() {
        try {
            git.add().addFilepattern(".").call()                 // new + modified
            git.add().setUpdate(true).addFilepattern(".").call() // deletions of tracked paths
        } catch (e: Exception) {
            val refused = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is RefusedFilterException } ?: throw e
            throw IllegalStateException(refused.message, e)
        }
    }

    /** The subset of [paths] that is untracked (no index entry), a regular file, and ignored by git's rules. */
    private fun ignoredUntracked(paths: Collection<String>, dirCache: DirCache): Set<String> {
        val workTree = repo.workTree.toPath()
        val candidates = paths.filter { dirCache.getEntry(it) == null && Files.isRegularFile(workTree.resolve(it)) }.toSet()
        if (candidates.isEmpty()) return emptySet()
        val ignored = HashSet<String>()
        TreeWalk(repo).use { walk ->
            walk.addTree(FileTreeIterator(repo))
            walk.filter = PathFilterGroup.createFromStrings(candidates)
            walk.isRecursive = false
            while (walk.next()) {
                val path = walk.pathString
                val isIgnored = walk.getTree(0, WorkingTreeIterator::class.java).isEntryIgnored
                if (walk.isSubtree) {
                    // An ignored directory ignores everything under it (git does not descend into it).
                    if (isIgnored) candidates.filterTo(ignored) { it.startsWith("$path/") } else walk.enterSubtree()
                } else if (path in candidates && isIgnored) {
                    ignored.add(path)
                }
            }
        }
        return ignored
    }

    /**
     * Commit exactly [paths] (additions, modifications, and deletions OF those paths). Returns the
     * new commit id, or the current HEAD when [paths] introduced nothing to commit.
     *
     * Unlike [commitAll], the cost is O(changed paths), NOT O(working tree). The high-level
     * `git add` / `git status` (what [commitAll] uses) both run a `FileTreeIterator` that **stats
     * every tracked file** regardless of any path filter — ~37s on a 70k-file vault, paid by every
     * write/delete/sync. Here we edit the index (DirCache) in memory: read only the changed files,
     * splice their blobs into the existing index, write the tree, and move HEAD — no working-tree
     * walk at all. `.gitignore` is ignored by default because engine callers only pass real vault
     * paths (the same paths they just wrote); `.svod/` and temp files are never among them. With
     * [skipIgnoredUntracked] (the watcher's ingest of arbitrary on-disk paths), a path that has no
     * index entry and that `.gitignore` lists is skipped, as `git add` would. Tracked paths always commit.
     */
    fun commitPaths(paths: Collection<String>, message: String, author: Author, skipIgnoredUntracked: Boolean = false): String? {
        var distinct = paths.toSet()
        if (distinct.isEmpty()) return headId()
        val workTree = repo.workTree.toPath()
        val head: ObjectId? = repo.resolve(Constants.HEAD)
        val dirCache = repo.lockDirCache()
        var locked = true
        try {
            if (skipIgnoredUntracked) distinct = distinct - ignoredUntracked(distinct, dirCache)
            val editor = dirCache.editor()
            val commitId = repo.newObjectInserter().use { inserter ->
                var changed = false
                for (p in distinct) {
                    val f = workTree.resolve(p)
                    if (Files.isRegularFile(f)) {
                        val bytes = Files.readAllBytes(f)
                        val blob = inserter.insert(Constants.OBJ_BLOB, bytes)
                        if (dirCache.getEntry(p)?.objectId != blob) {
                            val mtime = Files.getLastModifiedTime(f).toInstant()
                            editor.add(object : DirCacheEditor.PathEdit(p) {
                                override fun apply(ent: DirCacheEntry) {
                                    ent.fileMode = FileMode.REGULAR_FILE
                                    ent.setObjectId(blob)
                                    ent.setLength(bytes.size.toLong())
                                    ent.setLastModified(mtime)
                                }
                            })
                            changed = true
                        }
                    } else if (dirCache.getEntry(p) != null) {
                        editor.add(DirCacheEditor.DeletePath(p)); changed = true
                    }
                }
                if (!changed) return@use null
                editor.finish()
                val treeId = dirCache.writeTree(inserter)
                val cb = CommitBuilder().apply {
                    setTreeId(treeId)
                    if (head != null) setParentId(head)
                    setAuthor(PersonIdent(author.name, author.email))
                    setCommitter(committerIdent(author))
                    setMessage(withAgentTrailer(message, author))
                }
                inserter.insert(cb).also { inserter.flush() }
            }
            if (commitId == null) return headId()
            dirCache.write()                                    // serialize entries to the .lock file …
            if (!dirCache.commit()) throw IllegalStateException("could not write index for: $message") // … then rename it onto .git/index
            locked = false
            val ru = repo.updateRef(Constants.HEAD)
            ru.setNewObjectId(commitId)
            head?.let { ru.setExpectedOldObjectId(it) }
            ru.setRefLogMessage("commit: $message", false)
            ru.update()
            return commitId.name
        } finally {
            if (locked) runCatching { dirCache.unlock() }
        }
    }

    /**
     * True when the working tree matches the index and HEAD. Uncommitted edits inside a submodule do not count,
     * a submodule at another commit does.
     */
    fun isClean(): Boolean = status().isClean

    /**
     * jgit's status without looking into submodule working trees: there it would run the filters named in the
     * submodule's own config, which the vault's [safeFs] does not check.
     */
    private fun status(): org.eclipse.jgit.api.Status =
        git.status().setIgnoreSubmodules(org.eclipse.jgit.submodule.SubmoduleWalk.IgnoreSubmoduleMode.DIRTY).call()

    /** Current branch name (e.g. "master"). */
    fun branch(): String = repo.branch

    fun resolveRev(rev: String): String? = repo.resolve(rev)?.name

    /**
     * Fast-forward the current branch to [commit] as a compare-and-swap: the ref moves only if it
     * still points at [expectedOld] (a JGit [RefUpdate] with the expected old id), then the index and
     * working tree follow. False — nothing touched — when the ref moved meanwhile (e.g. a `git commit`
     * run by hand in the vault; engine writes are already excluded by the write-actor).
     */
    fun fastForwardTo(commit: String, expectedOld: String?): Boolean {
        // Checked before the ref moves: a reset that failed afterwards would leave the old files to be committed
        // over the new ones on the next open.
        repoFilterSetting(repo.directory)?.let { throw RefusedFilterException(it) }
        val ru = repo.updateRef(Constants.HEAD)
        ru.setNewObjectId(ObjectId.fromString(commit))
        expectedOld?.let { ru.setExpectedOldObjectId(ObjectId.fromString(it)) }
        ru.setRefLogMessage("sync: fast-forward", false)
        when (ru.update()) {
            RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.NEW, RefUpdate.Result.NO_CHANGE -> {}
            else -> return false
        }
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(commit).call()
        return true
    }

    /**
     * Commit the current working tree as a MERGE commit with parents [expectedHead, theirs].
     * Caller has already written the merged file contents into the working tree. The branch moves
     * by compare-and-swap against [expectedHead] (current HEAD when null); null when it moved.
     */
    fun commitMerge(message: String, author: Author, theirs: String, expectedHead: String?): String? {
        stageAll()
        val ours = ObjectId.fromString(expectedHead ?: headId() ?: return null)
        val commitId = repo.newObjectInserter().use { inserter ->
            val cb = CommitBuilder().apply {
                setTreeId(repo.readDirCache().writeTree(inserter))
                setParentIds(ours, ObjectId.fromString(theirs))
                setAuthor(PersonIdent(author.name, author.email))
                setCommitter(committerIdent(author))
                setMessage(withAgentTrailer(message, author))
            }
            inserter.insert(cb).also { inserter.flush() }
        }
        val ru = repo.updateRef(Constants.HEAD)
        ru.setNewObjectId(commitId)
        ru.setExpectedOldObjectId(ours)
        ru.setRefLogMessage("commit (merge): $message", false)
        return when (ru.update()) {
            RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.NEW -> commitId.name
            else -> null
        }
    }

    /**
     * History for a single path (most recent first), or vault-wide when [path] is null,
     * capped at [max] commits.
     *
     * Uses native `git log -n <max>` rather than jgit's [Git.log]: jgit's path-filtered
     * RevWalk re-diffs every commit's tree along the path and cannot use commit-graph /
     * changed-path bloom filters, so on a large vault it walks the whole ancestry — a
     * single call measured ~12.7s. Native git does the same path-scoped walk in <0.1s.
     * Renames are NOT followed (no `--follow`), matching the previous jgit behaviour.
     * Falls back to the jgit walk if the git subprocess can't be run.
     */
    /**
     * The commit that ADDED [path] (`git log --diff-filter=A -n 1`). A path deleted and re-added
     * reports the latest add. Renames are not followed. Null when the path was never added.
     */
    fun added(path: String): CommitInfo? {
        if (headId() == null) return null
        return try {
            nativeLog(path, 1, listOf("--diff-filter=A")).firstOrNull()
        } catch (_: Exception) {
            jgitAdded(path)
        }
    }

    private fun jgitAdded(path: String): CommitInfo? =
        RevWalk(repo).use { rw ->
            jgitLog(path, Int.MAX_VALUE).firstOrNull { ci ->
                val c = rw.parseCommit(ObjectId.fromString(ci.commit))
                c.parentCount == 0 || TreeWalk.forPath(repo, path, rw.parseCommit(c.getParent(0)).tree) == null
            }
        }

    /**
     * For each of [trashPaths], the original path and the commit time (ISO-8601) of the soft delete that put it
     * there, read from the `delete: <orig> -> <trashRel>` message [SvodEngine] writes. One walk from HEAD,
     * newest first, stopping once every path is found; a path with no such commit (moved in by hand, or a
     * shallow history) is simply absent.
     */
    fun trashOrigins(trashPaths: Set<String>): Map<String, Pair<String, String>> {
        val head = repo.resolve(Constants.HEAD) ?: return emptyMap()
        val out = HashMap<String, Pair<String, String>>()
        if (trashPaths.isEmpty()) return out
        RevWalk(repo).use { rw ->
            rw.markStart(rw.parseCommit(head))
            for (c in rw) {
                val msg = c.shortMessage
                if (!msg.startsWith("delete: ")) continue
                val arrow = msg.lastIndexOf(" -> ")
                if (arrow < 0) continue
                val trashRel = msg.substring(arrow + 4)
                if (trashRel in trashPaths && trashRel !in out) {
                    out[trashRel] = msg.substring("delete: ".length, arrow) to java.time.Instant.ofEpochSecond(c.commitTime.toLong()).toString()
                    if (out.size == trashPaths.size) break
                }
            }
        }
        return out
    }

    /** History from HEAD. */
    fun log(path: String?, max: Int): List<CommitInfo> {
        if (headId() == null) return emptyList()
        return try {
            nativeLog(path, max)
        } catch (_: Exception) {
            jgitLog(path, max)
        }
    }

    /**
     * Every commit that changed [path], uncapped, renames followed: where a commit adds the path by renaming
     * another one, the log of the old path from that commit's parent is included too. Not `git log --follow`, which
     * also takes a new note for a copy of any similar one. Each commit is read through jgit: [nativeLog] splits
     * fields on a byte a path may hold, which would cut off the `Svod-Agent` trailer. A read error propagates.
     * The walk begins at the commit [start], or at HEAD when it is null.
     */
    fun contributors(path: String, start: String? = null): List<CommitInfo> {
        val head = start ?: headId() ?: return emptyList()
        return walkVersions(path, head, sameNoteOnly = false).map { it.commit }
    }

    /** A note as one commit left it: its [path] in that commit and in each parent. */
    data class NoteVersion(val commit: CommitInfo, val path: String, val parents: List<ParentPath>)

    /** A parent commit's id and the note's path in it; null when the note was not there. */
    data class ParentPath(val commit: String, val path: String?)

    /**
     * The commits of [contributors] from [head] back that belong to the note now at [path], each with its paths. Unlike
     * [contributors], it leaves out an earlier note that had the same path before it was deleted or moved away.
     */
    fun versions(path: String, head: String): List<NoteVersion> = walkVersions(path, head, sameNoteOnly = true)

    private fun walkVersions(path: String, head: String, sameNoteOnly: Boolean): List<NoteVersion> {
        val out = LinkedHashMap<String, NoteVersion>()
        val pending = ArrayDeque(listOf(path to head))
        val seen = pending.toHashSet()
        RevWalk(repo).use { rw ->
            DiffFormatter(org.eclipse.jgit.util.io.DisabledOutputStream.INSTANCE).use { df ->
                df.setRepository(repo)
                df.setDetectRenames(true)
                while (pending.isNotEmpty()) {
                    val (name, start) = pending.removeFirst()
                    val ids = commitIds(name, start)
                    for (id in if (sameNoteOnly) sinceAdded(rw, name, start, ids) else ids) {
                        val c = rw.parseCommit(ObjectId.fromString(id))
                        val parents = c.parents.map { parent ->
                            val p = rw.parseCommit(parent)
                            val old = renamedFrom(df, p, c, name)
                            if (old != null) (old to parent.name).let { if (seen.add(it)) pending.add(it) }
                            ParentPath(parent.name, if (has(p, name)) name else old)
                        }
                        out.getOrPut(id) { NoteVersion(commitInfo(c), name, parents) }
                    }
                }
            }
        }
        return out.values.toList()
    }

    /**
     * Those of [ids], the log of [path] from [start], that are reached without passing a commit where [path] is
     * missing. Like `git log`, a merge that took the file unchanged from one parent is followed to that parent only.
     */
    private fun sinceAdded(rw: RevWalk, path: String, start: String, ids: List<String>): List<String> {
        // The log lists the commit that removed the path, so without one there is no earlier note and no need to walk.
        if (ids.all { has(rw.parseCommit(ObjectId.fromString(it)), path) }) return ids
        fun blob(c: org.eclipse.jgit.revwalk.RevCommit) = TreeWalk.forPath(repo, path, c.tree)?.use { it.getObjectId(0) }
        val reached = HashSet<String>()
        val pending = ArrayDeque(listOf(start))
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id in reached) continue
            val c = rw.parseCommit(ObjectId.fromString(id))
            val content = blob(c) ?: continue
            reached += id
            val same = c.parents.firstOrNull { blob(rw.parseCommit(it)) == content }
            if (same != null) pending += same.name else c.parents.mapTo(pending) { it.name }
        }
        return ids.filter { it in reached }
    }

    /** The position of every commit reachable from [head], a child always before its parents. */
    fun commitOrder(head: String): Map<String, Int> = RevWalk(repo).use { rw ->
        rw.sort(org.eclipse.jgit.revwalk.RevSort.TOPO)
        rw.markStart(rw.parseCommit(ObjectId.fromString(head)))
        rw.withIndex().associate { (i, c) -> c.name to i }
    }

    private fun has(commit: org.eclipse.jgit.revwalk.RevCommit, path: String) =
        TreeWalk.forPath(repo, path, commit.tree)?.use { true } ?: false

    /** The path [c] renamed to [path] against [parent]; null when [path] was already there or is not a rename. */
    private fun renamedFrom(
        df: DiffFormatter, parent: org.eclipse.jgit.revwalk.RevCommit, c: org.eclipse.jgit.revwalk.RevCommit, path: String,
    ): String? {
        if (!has(c, path) || has(parent, path)) return null
        return df.scan(parent.tree, c.tree).firstOrNull {
            it.newPath == path && (it.changeType == org.eclipse.jgit.diff.DiffEntry.ChangeType.RENAME ||
                it.changeType == org.eclipse.jgit.diff.DiffEntry.ChangeType.COPY)
        }?.oldPath
    }

    /**
     * Ids of every commit from [start] back that changed [path], newest first. Native git for speed (see [log]);
     * jgit when it fails or finds nothing, as in [latestCommitFrom]. A user's log.follow or log.showSignature
     * would change the output, so both are switched off.
     */
    private fun commitIds(path: String, start: String): List<String> {
        val native = try {
            val proc = safeGit(repo.workTree, listOf("log", "--no-follow", "--no-show-signature", "--format=%H", start, "--", path))
                .start()
            val out = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); throw IOException("git log timed out") }
            if (proc.exitValue() != 0) throw IOException("git log exited ${proc.exitValue()}")
            out.lines().filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
        return native.ifEmpty { jgitLog(path, Int.MAX_VALUE, start).map { it.commit } }
    }

    /**
     * The latest commit touching [path], a path in the tree of [start], from that commit back. Without a UTF-8
     * locale (cron) the JVM cannot pass a non-ASCII path to the git subprocess, which then finds nothing and still
     * exits 0; such a path has a commit, so an empty native answer is asked again through jgit. Only the id is taken
     * from the native output: a separator byte in a client's path ("write: <path>") would cut the message off before
     * the `Svod-Agent` trailer and hide whose agent wrote the note.
     */
    fun latestCommitFrom(start: String, path: String): CommitInfo? {
        val native = try {
            nativeLog(path, 1, listOf(start)).firstOrNull()?.let { found ->
                RevWalk(repo).use { commitInfo(it.parseCommit(ObjectId.fromString(found.commit))) }
            }
        } catch (_: Exception) {
            null
        }
        return native ?: jgitLog(path, 1, start).firstOrNull()
    }

    /**
     * Every regular `.md` file in the tree of [commit], handed to [action] one at a time as path and UTF-8 text.
     * A path with a segment starting with `.` is skipped, as in [SvodEngine]'s working-tree walk; so are symlinks
     * and gitlinks.
     */
    fun forEachMarkdown(commit: String, action: (path: String, text: String) -> Unit) {
        val tree = RevWalk(repo).use { it.parseCommit(ObjectId.fromString(commit)).tree }
        TreeWalk(repo).use { tw ->
            tw.addTree(tree)
            tw.isRecursive = false
            while (tw.next()) {
                if (tw.nameString.startsWith(".")) continue
                if (tw.isSubtree) {
                    tw.enterSubtree()
                } else if (tw.nameString.endsWith(".md") && (tw.getRawMode(0) and FileMode.TYPE_MASK) == FileMode.TYPE_FILE) {
                    // Not `.bytes`: that throws LargeObjectException from jgit's 50 MB streaming threshold on.
                    val bytes = repo.open(tw.getObjectId(0)).getBytes(Int.MAX_VALUE)
                    action(tw.pathString, String(bytes, StandardCharsets.UTF_8))
                }
            }
        }
    }

    /**
     * The latest commit touching each of [paths], from ONE native `git log` over all of them; a path with no
     * commit is absent. The batched form of `log(path, 1)`, merges included. Renames are not followed. When the
     * git subprocess can't be run (or [useNative] is false) the same single walk reads the trees itself. A path
     * whose history can't be read is absent too, never an exception.
     *
     * The newest listed commit naming a path is not always the answer: over several paths git walks both sides
     * of a merge, even for a path whose merged content came from one side only, and it lists no names for the
     * merge itself. So [followHistory] walks from HEAD and picks the side to follow for each path on its own.
     */
    fun latestCommits(paths: Collection<String>, useNative: Boolean = true): Map<String, CommitInfo> {
        val wanted = paths.toSet()
        val head = repo.resolve(Constants.HEAD)
        if (wanted.isEmpty() || head == null) return emptyMap()
        val touching = if (!useNative) null else try {
            nativeTouching(head, wanted)
        } catch (_: Exception) {
            null
        }
        return followHistory(head, wanted, touching)
    }

    /** Every path [commit] changed against its first parent (all its paths for a root commit), renames as two paths. */
    fun changedPaths(commit: String): List<String> = RevWalk(repo).use { rw ->
        val c = rw.parseCommit(ObjectId.fromString(commit))
        TreeWalk(rw.objectReader).use { tw ->
            if (c.parentCount > 0) tw.addTree(rw.parseCommit(c.getParent(0)).tree) else tw.addTree(org.eclipse.jgit.treewalk.EmptyTreeIterator())
            tw.addTree(c.tree)
            tw.isRecursive = true
            tw.filter = TreeFilter.ANY_DIFF
            buildList { while (tw.next()) add(tw.pathString) }
        }
    }

    /**
     * The content of each of [paths] at HEAD, or for a path that is gone the content it had right before the
     * commit that removed it. A path whose last content cannot be found is absent.
     */
    fun lastContents(paths: Collection<String>): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        for (p in paths) readAtRevision(p, Constants.HEAD)?.let { out[p] = it }
        for ((p, c) in latestCommits(paths.filter { it !in out })) {
            runCatching { readAtRevision(p, "${c.commit}^") }.getOrNull()?.let { out[p] = it }
        }
        return out
    }

    /**
     * Git's history simplification, applied to each path separately but walked together: at a merge a path goes
     * to the first parent that has the same content, and the merge is its latest commit when no parent has.
     * [touching] says which paths each single-parent commit changed, so trees are read only at merges and roots;
     * when it is null they are read at every commit.
     */
    private fun followHistory(head: ObjectId, paths: Set<String>, touching: Map<String, Set<String>>?): Map<String, CommitInfo> {
        val latest = HashMap<String, CommitInfo>()
        RevWalk(repo).use { rw ->
            rw.isRetainBody = false
            val pending = ArrayDeque<Pair<ObjectId, Set<String>>>()
            pending.add(head to paths)
            while (pending.isNotEmpty()) {
                val (id, group) = pending.removeLast()
                try {
                    pending += followCommit(rw, rw.parseCommit(id), group, touching, latest)
                } catch (_: Exception) {
                    // History that can't be read from here on (a missing object, say): these paths stay absent and
                    // the ones already found, or on another side of a merge, are still answered.
                }
            }
        }
        return latest
    }

    /** One step of [followHistory]: puts the paths [c] decides into [latest], returns where the others go on. */
    private fun followCommit(
        rw: RevWalk, c: org.eclipse.jgit.revwalk.RevCommit, group: Set<String>,
        touching: Map<String, Set<String>>?, latest: MutableMap<String, CommitInfo>,
    ): List<Pair<ObjectId, Set<String>>> {
        fun decide(paths: Collection<String>) {
            if (paths.isEmpty()) return
            rw.parseBody(c)
            val commit = commitInfo(c)
            for (p in paths) latest[p] = commit
        }
        if (touching != null && c.parentCount == 1) {
            val names = touching[c.name] ?: return listOf(c.getParent(0) to group)
            val (changed, rest) = group.partition { it in names }
            decide(changed)
            return if (rest.isEmpty()) emptyList() else listOf(c.getParent(0) to rest.toSet())
        }
        val sameParent = sameParents(rw, c, group)
        decide(sameParent.filterValues { it == null }.keys)
        if (c.parentCount == 0) return emptyList()
        // A path that differs from no parent is not in the map: it follows the first one.
        return group.filter { it !in sameParent || sameParent[it] != null }
            .groupBy { sameParent[it] ?: 0 }
            .map { (parent, rest) -> c.getParent(parent) to rest.toSet() }
    }

    /**
     * For each of [paths] that [c] has different from at least one parent (from nothing, for a root commit): the
     * index of the first parent with the same content, null when there is none.
     */
    private fun sameParents(rw: RevWalk, c: org.eclipse.jgit.revwalk.RevCommit, paths: Set<String>): Map<String, Int?> {
        val out = HashMap<String, Int?>()
        TreeWalk(rw.objectReader).use { tw ->
            tw.addTree(c.tree)
            for (p in c.parents) tw.addTree(rw.parseCommit(p).tree)
            tw.isRecursive = true
            tw.filter = AndTreeFilter.create(PathFilterGroup.createFromStrings(paths), TreeFilter.ANY_DIFF)
            while (tw.next()) {
                val path = tw.pathString
                if (path !in paths) continue
                out[path] = (1..c.parentCount)
                    .firstOrNull { tw.getRawMode(it) == tw.getRawMode(0) && tw.idEqual(it, 0) }?.minus(1)
            }
        }
        return out
    }

    /** Every non-merge commit reachable from [head] that changed one of [paths], by id, with the paths it changed. */
    private fun nativeTouching(head: ObjectId, paths: Set<String>): Map<String, Set<String>> {
        // Only ids and names, NUL-separated and unquoted because of -z. A git path never starts with '/', so that
        // marks an id. Messages and author names stay out: a client's path ends up in "write: <path>", and any
        // separator byte in it would shift the fields and hide or fake who changed a note.
        // A user's log.showSignature would print text in front of the id, so it is switched off.
        val args = listOf(
            "log", "--full-history", "--no-merges", "--no-renames", "--no-show-signature", "--name-only", "-z",
            "--format=/%H", head.name, "--",
        ) + paths
        val proc = safeGit(repo.workTree, args).start()
        val out = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); throw IOException("git log timed out") }
        if (proc.exitValue() != 0) throw IOException("git log exited ${proc.exitValue()}")
        val touching = HashMap<String, Set<String>>()
        var names = HashSet<String>()
        for (token in out.split('\u0000')) {
            if (token.startsWith('/')) {
                names = HashSet()
                touching[token.substring(1)] = names
            } else if (token.isNotEmpty()) {
                // git puts one newline between the id and the first name.
                names.add(if (names.isEmpty()) token.removePrefix("\n") else token)
            }
        }
        return touching
    }

    /**
     * True only when native `git status --porcelain` DEFINITIVELY reports a clean working tree.
     *
     * Any doubt — git missing, non-zero exit, timeout — answers false, so the caller falls back to
     * doing the full work. The fail-safe direction is "do more", never "skip".
     *
     * Exists because jgit's `add`/`status` (what [commitAll] uses) run a `FileTreeIterator` that
     * stats every tracked file: measured 15.3 s at boot on a 3,370-note vault, versus **20 ms** for
     * the same question asked natively.
     *
     * `git status` runs a repository's filters, so with any filter outside the user and system config the answer
     * is false without asking. A submodule's working tree is not looked into: git would use its own config there.
     */
    fun isDefinitelyClean(): Boolean = try {
        if (!onlyTrustedFilters()) false
        else {
            val proc = safeGit(repo.workTree, listOf("status", "--porcelain", "--ignore-submodules=dirty")).start()
            val out = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); false }
            else proc.exitValue() == 0 && out.isBlank()
        }
    } catch (_: Exception) {
        false
    }

    private fun onlyTrustedFilters(): Boolean {
        val proc = safeGit(repo.workTree, listOf("config", "--show-scope", "--name-only", "--get-regexp", "^filter\\."))
            .start()
        val out = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); return false }
        return when (proc.exitValue()) {
            1 -> true // no filter is configured
            0 -> out.lines().filter { it.isNotEmpty() }.all { it.substringBefore('\t') in setOf("system", "global") }
            else -> false
        }
    }

    private fun nativeLog(path: String?, max: Int, extra: List<String> = emptyList()): List<CommitInfo> {
        // %x1f (unit sep) between fields, %x1e (record sep) between commits — bytes that
        // never occur in commit metadata, so parsing survives multi-line messages.
        val args = mutableListOf<String>(
            "log", "-n", max.toString(),
            "--format=%H%x1f%an%x1f%ae%x1f%at%x1f%B%x1e",
        ) .also { it.addAll(extra) }
        if (path != null) { args += "--"; args += path }
        val proc = safeGit(repo.workTree, args).start() // literal path match, no glob magic
        val out = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); throw IOException("git log timed out") }
        if (proc.exitValue() != 0) throw IOException("git log exited ${proc.exitValue()}")
        return out.split('')
            .asSequence()
            .map { it.trim('\n') }
            .filter { it.isNotEmpty() }
            .map { rec ->
                val f = rec.split('')
                CommitInfo(f[0], f[1], f[2], f[3].toLong(), f[4].trim(), agentTrailer(f[4]))
            }
            .toList()
    }

    private fun jgitLog(path: String?, max: Int, start: String? = null): List<CommitInfo> {
        val cmd = git.log().setMaxCount(max)
        if (start != null) cmd.add(ObjectId.fromString(start))
        if (path != null) cmd.addPath(path)
        return cmd.call().map(::commitInfo)
    }

    private fun commitInfo(c: org.eclipse.jgit.revwalk.RevCommit) = CommitInfo(
        commit = c.name,
        authorName = c.authorIdent.name,
        authorEmail = c.authorIdent.emailAddress,
        epochSeconds = c.authorIdent.whenAsInstant.epochSecond,
        message = c.fullMessage.trim(),
        agent = agentTrailer(c.fullMessage),
    )

    /**
     * Vault-wide change feed, newest first (jgit only, no subprocess). Walks from HEAD — skipping through
     * [before] when given — back to [since]: a commit id/ref (that commit and its ancestors are left out) or an
     * ISO-8601 instant / date (start of that UTC day; the walk stops at the first older commit). At most [max]
     * commits; [ChangesPage.nextCursor] is the last returned commit when older ones remain. Each commit's paths
     * are diffed against its first parent with rename detection: a rename into `.trash/` is a DELETE, one out of
     * it a RESTORE. Unparsable [since] or unknown [before] throws [IllegalArgumentException].
     */
    fun changes(since: String?, before: String?, max: Int): ChangesPage {
        val sinceRaw = since?.trim()?.takeIf { it.isNotEmpty() }
        val beforeRaw = before?.trim()?.takeIf { it.isNotEmpty() }
        val sinceCommit = sinceRaw?.let { resolveCommitOrNull(it) }
        val sinceEpoch = if (sinceRaw != null && sinceCommit == null) sinceEpoch(sinceRaw) else null
        val beforeCommit = beforeRaw?.let { resolveCommitOrNull(it) ?: throw IllegalArgumentException("unknown revision: $beforeRaw") }
        val head = repo.resolve(Constants.HEAD) ?: return ChangesPage(null, emptyList(), null)

        val out = ArrayList<ChangeEntry>()
        var more = false
        DiffFormatter(org.eclipse.jgit.util.io.DisabledOutputStream.INSTANCE).use { df ->
            df.setRepository(repo)
            df.setDetectRenames(true)
            /** One walk from [starts], skipping commits through [skipThrough]; false when that cursor was never met. */
            fun walk(skipThrough: ObjectId?, starts: (RevWalk) -> List<ObjectId>): Boolean = RevWalk(repo).use { rw ->
                starts(rw).forEach { rw.markStart(rw.parseCommit(it)) }
                sinceCommit?.let { rw.markUninteresting(rw.parseCommit(it)) }
                var skipping = skipThrough != null
                for (c in rw) {
                    if (skipping) {
                        if (c == skipThrough) skipping = false
                        continue
                    }
                    if (sinceEpoch != null && c.commitTime.toLong() < sinceEpoch) break
                    if (out.size == max) { more = true; break }
                    out += changeEntry(rw, df, c, CHANGES_MAX_PATHS)
                }
                !skipping
            }
            // Page by re-walking from HEAD and skipping through the cursor: starting at the cursor's parents would
            // drop the commits of a merged side branch that sort after the cursor but are not its ancestors. Only when
            // that walk never meets the cursor (history rewritten, or the cursor is behind `since`) does a second walk
            // start at its parents. One walk in the common case, instead of an isMergedInto walk plus this one.
            if (!walk(beforeCommit) { listOf(head) } && beforeCommit != null) {
                walk(null) { rw -> rw.parseCommit(beforeCommit).parents.toList() }
            }
        }
        return ChangesPage(head.name, out, if (more) out.lastOrNull()?.commit else null)
    }

    /**
     * Every commit reachable from HEAD since [since], oldest first, with ALL changed paths (no per-commit cap), plus
     * the base to compare against. [since] is resolved as in [changes]: a commit id/ref (base = that commit, which is
     * left out of the window) or an ISO-8601 instant / date (start of that UTC day; base = the newest commit older
     * than it, null when there is none). Paths are classified exactly as in [changes]. Unparsable [since] throws
     * [IllegalArgumentException].
     */
    fun undoWindow(since: String): UndoWindow {
        val raw = since.trim()
        require(raw.isNotEmpty()) { "since must be a commit id or an ISO-8601 instant or date" }
        val sinceCommit = resolveCommitOrNull(raw)
        val epoch = if (sinceCommit == null) sinceEpoch(raw) else null
        val head = repo.resolve(Constants.HEAD) ?: return UndoWindow(null, null, emptyList())
        var base: String? = sinceCommit?.name
        val out = ArrayList<ChangeEntry>()
        DiffFormatter(org.eclipse.jgit.util.io.DisabledOutputStream.INSTANCE).use { df ->
            df.setRepository(repo)
            df.setDetectRenames(true)
            RevWalk(repo).use { rw ->
                // A commit outside HEAD's history would make an unrelated tree the base every path is put back to.
                sinceCommit?.let {
                    require(rw.isMergedInto(rw.parseCommit(it), rw.parseCommit(head))) { "since commit ${it.name} is not in the history of HEAD" }
                    rw.reset()
                }
                rw.markStart(rw.parseCommit(head))
                sinceCommit?.let { rw.markUninteresting(rw.parseCommit(it)) }
                for (c in rw) {
                    if (epoch != null && c.commitTime.toLong() < epoch) { base = c.name; break }
                    out += changeEntry(rw, df, c, Int.MAX_VALUE)
                }
            }
        }
        return UndoWindow(head.name, base, out.asReversed().toList())
    }

    /** Every commit reachable from HEAD in which [path] has content that none of its parents have there, oldest first. */
    fun introductions(path: String): List<ChangeEntry> {
        val head = repo.resolve(Constants.HEAD) ?: return emptyList()
        val out = ArrayList<ChangeEntry>()
        DiffFormatter(org.eclipse.jgit.util.io.DisabledOutputStream.INSTANCE).use { df ->
            df.setRepository(repo)
            df.setDetectRenames(true)
            RevWalk(repo).use { rw ->
                fun blob(c: org.eclipse.jgit.revwalk.RevCommit) = TreeWalk.forPath(rw.objectReader, path, c.tree)?.use { it.getObjectId(0) }
                rw.markStart(rw.parseCommit(head))
                for (c in rw) {
                    val here = blob(c) ?: continue
                    if (c.parents.none { blob(rw.parseCommit(it)) == here }) out += changeEntry(rw, df, c, Int.MAX_VALUE)
                }
            }
        }
        return out.asReversed()
    }

    private fun sinceEpoch(raw: String): Long =
        runCatching { java.time.Instant.parse(raw).epochSecond }
            .recoverCatching { java.time.LocalDate.parse(raw).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }
            .getOrElse { throw IllegalArgumentException("since must be a commit id or an ISO-8601 instant or date, got '$raw'") }

    /** [c] diffed against its first parent with rename detection, listing at most [maxPaths] paths. */
    private fun changeEntry(rw: RevWalk, df: DiffFormatter, c: org.eclipse.jgit.revwalk.RevCommit, maxPaths: Int): ChangeEntry {
        val parentTree = if (c.parentCount > 0) rw.parseCommit(c.getParent(0)).tree else null
        val all = df.scan(parentTree, c.tree).map(::pathChange)
        return ChangeEntry(
            commit = c.name,
            authorName = c.authorIdent.name,
            authorEmail = c.authorIdent.emailAddress,
            epochSeconds = c.authorIdent.whenAsInstant.epochSecond,
            message = c.fullMessage.trim(),
            agent = agentTrailer(c.fullMessage),
            paths = all.take(maxPaths),
            pathCount = all.size,
            pathsTruncated = all.size > maxPaths,
        )
    }

    private fun resolveCommitOrNull(rev: String): ObjectId? = try {
        repo.resolve(rev)?.let { id -> RevWalk(repo).use { it.parseCommit(id).id } }
    } catch (_: Exception) {
        null
    }

    private fun pathChange(e: org.eclipse.jgit.diff.DiffEntry): PathChange = when (e.changeType) {
        org.eclipse.jgit.diff.DiffEntry.ChangeType.ADD -> PathChange(e.newPath, ChangeKind.ADD)
        org.eclipse.jgit.diff.DiffEntry.ChangeType.MODIFY -> PathChange(e.newPath, ChangeKind.MODIFY)
        org.eclipse.jgit.diff.DiffEntry.ChangeType.DELETE -> PathChange(e.oldPath, ChangeKind.DELETE)
        else -> {
            // RENAME or COPY (rename detection pairs one deleted source with several adds as one RENAME plus COPYs,
            // so a soft delete can come back as the COPY): the move into/out of `.trash/` decides first.
            val toTrash = e.newPath.startsWith(TRASH_PREFIX)
            val fromTrash = e.oldPath.startsWith(TRASH_PREFIX)
            val kind = when {
                toTrash && !fromTrash -> ChangeKind.DELETE
                fromTrash && !toTrash -> ChangeKind.RESTORE
                e.changeType == org.eclipse.jgit.diff.DiffEntry.ChangeType.COPY -> ChangeKind.ADD
                else -> ChangeKind.RENAME
            }
            PathChange(e.newPath, kind, e.oldPath)
        }
    }

    /** Content of [path] as it existed at [revision] (a commit id, ref, or "HEAD"). */
    fun readAtRevision(path: String, revision: String, anySize: Boolean = false): ByteArray? {
        val id = repo.resolve(revision) ?: return null
        RevWalk(repo).use { rw ->
            val tree = rw.parseCommit(id).tree
            TreeWalk.forPath(repo, path, tree)?.use { tw ->
                val blob = repo.open(tw.getObjectId(0))
                // `.bytes` throws LargeObjectException from jgit's 50 MB streaming threshold on.
                return if (anySize) blob.getBytes(Int.MAX_VALUE) else blob.bytes
            }
        }
        return null
    }

    /**
     * Line-level blame of [path] at HEAD: each line with the commit, author and `Svod-Agent` trailer that last
     * changed it. Null when [path] does not exist at HEAD. Reads committed history only, never the working tree
     * (every engine write is a commit). Renames are not followed.
     */
    fun blame(path: String): List<BlameLine>? {
        val head = repo.resolve(Constants.HEAD) ?: return null
        // Only a regular file at HEAD: jgit's recursive path filter would otherwise blame the first file
        // under a directory path and report it as [path].
        val isFile = RevWalk(repo).use { rw ->
            TreeWalk.forPath(repo, path, rw.parseCommit(head).tree)
                ?.use { (it.getRawMode(0) and FileMode.TYPE_MASK) == FileMode.TYPE_FILE } ?: false
        }
        if (!isFile) return null
        // jgit follows renames by default; the documented contract is that blame does not.
        val result = git.blame().setFilePath(path).setStartCommit(head).setFollowFileRenames(false).call() ?: return null
        val contents = result.resultContents
        val sources = (0 until contents.size()).map { result.getSourceCommit(it) }
        // associateWith keeps null values, so commits without a trailer are parsed once too.
        val agents = sources.distinct().associateWith { agentTrailer(it.fullMessage) }
        return sources.mapIndexed { i, src ->
            val author = result.getSourceAuthor(i)
            BlameLine(
                line = i + 1,
                text = contents.getString(i).removeSuffix("\r"),
                commit = src.name,
                authorName = author.name,
                authorEmail = author.emailAddress,
                epochSeconds = author.whenAsInstant.epochSecond,
                agent = agents[src],
            )
        }
    }

    /** Unified diff of [path] between two revisions (commit ids/refs). Empty if unchanged. */
    fun diff(path: String, fromRevision: String, toRevision: String): String {
        val from = repo.resolve(fromRevision) ?: throw IllegalArgumentException("unknown revision: $fromRevision")
        val to = repo.resolve(toRevision) ?: throw IllegalArgumentException("unknown revision: $toRevision")
        val out = ByteArrayOutputStream()
        DiffFormatter(out).use { df ->
            df.setRepository(repo)
            df.pathFilter = PathFilter.create(path)
            df.format(treeParser(from), treeParser(to))
        }
        return out.toString(StandardCharsets.UTF_8)
    }

    private fun treeParser(commit: ObjectId): CanonicalTreeParser {
        val tree = RevWalk(repo).use { it.parseCommit(commit).tree }
        return CanonicalTreeParser().also { p ->
            repo.newObjectReader().use { reader -> p.reset(reader, tree) }
        }
    }

    override fun close() {
        git.close()
        repo.close()
    }

    companion object {
        /** macOS ships git at this stable path (Xcode CLT shim); avoids launchd PATH gaps. */
        internal const val GIT_BIN = "/usr/bin/git"

        /** Changed paths listed per commit in [changes]; the rest is counted, not listed. */
        private const val CHANGES_MAX_PATHS = 200
        private const val TRASH_PREFIX = ".trash/"

        /** Opens the repository at [root] as it is: nothing is created and the config is neither changed nor saved. */
        fun openExisting(root: Path): GitRepo {
            val gitDir = root.resolve(".git").toFile()
            require(gitDir.isDirectory) { "not a vault (no .git directory): $root" }
            // jgit reports a missing or unreachable HEAD as a repository without commits, which would read as an empty vault.
            require(Files.isReadable(gitDir.toPath().resolve(Constants.HEAD))) {
                "cannot read the git repository of $root (no readable .git/HEAD): check that this user may read it"
            }
            val repo = FileRepositoryBuilder()
                .setFS(safeFs(gitDir))
                .setGitDir(gitDir)
                .setWorkTree(root.toFile())
                .build()
            return GitRepo(repo, Git(repo))
        }

        fun openOrInit(root: Path, committer: Author? = null): GitRepo {
            val gitDir = root.resolve(".git").toFile()
            val existed = gitDir.isDirectory
            val repo = FileRepositoryBuilder()
                .setFS(safeFs(gitDir))
                .setGitDir(gitDir)
                .setWorkTree(root.toFile())
                .build()
            if (!existed) repo.create(false)

            repo.config.apply {
                setBoolean("core", null, "quotepath", false) // raw UTF-8 paths (Cyrillic)
                setBoolean("core", null, "autocrlf", false)   // never rewrite bytes under us
                setString("i18n", null, "commitEncoding", "UTF-8")
                setString("i18n", null, "logOutputEncoding", "UTF-8")
                save()
            }
            return GitRepo(repo, Git(repo), committer)
        }
    }
}
