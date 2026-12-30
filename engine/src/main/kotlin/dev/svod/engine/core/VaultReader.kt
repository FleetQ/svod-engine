package dev.svod.engine.core

import java.nio.file.Path

/**
 * Read-only view of a vault at the commit HEAD pointed to when it was opened.
 *
 * It sees committed state only: an edit in the working tree that is not committed yet is not visible. It takes no
 * vault lock and writes nothing, so it is safe beside a running engine: it holds its own repository handle, and git
 * allows many concurrent readers alongside the single writer (the same reasoning as `index/GitReader`).
 */
class VaultReader private constructor(private val git: GitRepo, private val head: String?) : AutoCloseable {

    /** Every committed `.md` note outside dot-directories and dot-files, one at a time. */
    fun forEachNote(action: (path: String, text: String) -> Unit) {
        head?.let { git.forEachMarkdown(it, action) }
    }

    /** The latest commit that touched [path], or null when there is none. */
    fun lastCommit(path: String): CommitInfo? = head?.let { git.latestCommitFrom(it, path) }

    /** Every commit that changed [path], renames followed (see [GitRepo.contributors]); empty when there is none. */
    fun contributors(path: String): List<CommitInfo> = head?.let { git.contributors(path, it) }.orEmpty()

    /** Position of every commit back from [head], a child always before its parents. */
    private val order: Map<String, Int> by lazy { head?.let(git::commitOrder).orEmpty() }

    /**
     * The commits of the note now at [path], each with its path there and in its parents; an earlier note that had the
     * same path is left out, unlike in [contributors] (see [GitRepo.versions]).
     * Newest first, a commit always before its ancestors, also when the note was moved away and back.
     */
    fun versions(path: String): List<GitRepo.NoteVersion> =
        head?.let { git.versions(path, it) }.orEmpty().sortedBy { order.getValue(it.commit.commit) }

    /** The text of [path] in the tree of [commit], or null when it was not there. */
    fun textAt(path: String, commit: String): String? =
        git.readAtRevision(path, commit, anySize = true)?.toString(Charsets.UTF_8)

    override fun close() = git.close()

    companion object {
        /** Throws [IllegalArgumentException] when [root] has no `.git` directory with a readable HEAD. */
        fun open(root: Path): VaultReader {
            val git = GitRepo.openExisting(root)
            return try {
                VaultReader(git, git.headId())
            } catch (t: Throwable) {
                git.close()
                throw t
            }
        }
    }
}
