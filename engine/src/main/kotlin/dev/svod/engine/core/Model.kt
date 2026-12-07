package dev.svod.engine.core

/** Identity attributed to a mutation; becomes the git author/committer. */
data class Author(val name: String, val email: String, val agent: String? = null) {
    companion object {
        val SYSTEM = Author("svod", "svod@localhost")
        val RECOVERY = Author("svod-recovery", "recovery@svod.localhost")
        val EXTERNAL = Author("external", "external@svod.localhost")

        /** Author of the single commit `svod-engine undo-agent --apply` makes; no agent, so no `Svod-Agent` trailer. */
        val UNDO = Author("svod-undo", "undo@svod.localhost")
    }
}

/**
 * A revision is the git blob object id (hex) of a file's exact bytes.
 *
 * It is content-addressed, so it is stable and identical whether computed from
 * the working-tree bytes or from content a client is about to write. That is the
 * basis for optimistic concurrency: compare the client's expected revision to the
 * current file's blob id; a mismatch is a conflict.
 */
typealias Revision = String

/** Result of any mutating engine operation. Failures are values, not exceptions. */
sealed interface WriteOutcome {

    /** The mutation was applied and committed. */
    data class Success(
        val path: String,
        val revision: Revision,
        val commit: String,
    ) : WriteOutcome

    /**
     * The caller's expected revision did not match the current state; nothing was
     * written. [current] is the live revision (null if the file does not exist) and
     * [currentContent] is the live content so the caller/UI can perform a 3-way merge.
     */
    data class Conflict(
        val path: String,
        val expected: Revision?,
        val current: Revision?,
        val currentContent: String?,
    ) : WriteOutcome

    /** The target did not exist. */
    data class NotFound(val path: String) : WriteOutcome

    /** The write was refused because [findings] (e.g. leaked secrets) were detected; nothing committed. */
    data class Blocked(val path: String, val findings: List<String>) : WriteOutcome
}

/**
 * Result of [SvodEngine.writeGuarded] — a multi-file write whose precondition was checked on the
 * write-actor, immediately before applying.
 */
sealed interface GuardedWrite {

    /** Every guard held; all files were written and committed together. */
    data class Applied(val commit: String, val revisions: Map<String, Revision>) : GuardedWrite

    /**
     * A guarded path no longer matched the revision the caller planned against — nothing was
     * written. The caller re-plans against live state rather than clobbering it.
     */
    data class Stale(val path: String, val expected: Revision?, val current: Revision?) : GuardedWrite

    /** Refused because [findings] (e.g. leaked secrets) were detected in one of the files. */
    data class Blocked(val path: String, val findings: List<String>) : GuardedWrite
}

/** A file's content together with its current revision. */
data class FileContent(
    val path: String,
    val revision: Revision,
    val text: String,
)

/** Result of a move that also rewrote backlinks; [rewrittenBacklinks] are the touched notes. */
data class TransactionalMove(
    val outcome: WriteOutcome,
    val rewrittenBacklinks: List<String> = emptyList(),
)

/**
 * Result of [CrossVaultMove.apply]. On success [outcome] is the target vault's write (path at the
 * target, its revision, the target commit), [sourceTrashPath] is where the source copy went in the
 * source vault's `.trash/`, and [rewrittenBacklinks] are the source-vault notes whose links now point
 * at the qualified `[[toVault:to]]`.
 */
data class CrossVaultMoveResult(
    val outcome: WriteOutcome,
    val targetRevision: String? = null,
    val sourceTrashPath: String? = null,
    val rewrittenBacklinks: List<String> = emptyList(),
    /** The source vault's `move-out` commit, when the move succeeded. */
    val sourceCommit: String? = null,
    /** True when a failed [outcome] came from the target vault (e.g. a note already at `to`), false for the source. */
    val failedInTarget: Boolean = false,
)

/** One entry in a file's (or the vault's) history. */
data class CommitInfo(
    val commit: String,
    val authorName: String,
    val authorEmail: String,
    val epochSeconds: Long,
    val message: String,
    /** `Svod-Agent:` trailer of the commit message (ADR-0020), null when absent. */
    val agent: String? = null,
)

/** One line of a note at HEAD with the commit that last changed it (line-level blame). [line] is 1-based. */
data class BlameLine(
    val line: Int,
    val text: String,
    val commit: String,
    val authorName: String,
    val authorEmail: String,
    val epochSeconds: Long,
    /** `Svod-Agent:` trailer of that commit (ADR-0020), null when absent. */
    val agent: String? = null,
)

/** How a commit touched a path in the change feed. A soft delete into `.trash/` is DELETE, a move out of it RESTORE. */
enum class ChangeKind { ADD, MODIFY, DELETE, RENAME, RESTORE }

/** One changed path of a commit; [oldPath] is set for RENAME, DELETE (to `.trash/`) and RESTORE. */
data class PathChange(val path: String, val kind: ChangeKind, val oldPath: String? = null)

/** One commit of the vault-wide change feed, with its changed paths (capped; see [pathsTruncated]). */
data class ChangeEntry(
    val commit: String,
    val authorName: String,
    val authorEmail: String,
    val epochSeconds: Long,
    val message: String,
    /** `Svod-Agent:` trailer of the commit message (ADR-0020), null when absent. */
    val agent: String?,
    val paths: List<PathChange>,
    /** Number of changed paths before the per-commit cap. */
    val pathCount: Int,
    val pathsTruncated: Boolean,
)

/** A page of the change feed, newest first. [nextCursor] is the `before` value for the next (older) page. */
data class ChangesPage(val head: String?, val changes: List<ChangeEntry>, val nextCursor: String?)

/**
 * The commits since a point (oldest first, every changed path listed) and the commit to compare against: [baseCommit]
 * is the `since` commit, or for a date the newest commit before it (null when there is none). [head] is the HEAD the
 * window was read from (null for an empty repository).
 */
data class UndoWindow(val head: String?, val baseCommit: String?, val commits: List<ChangeEntry>)

/** What `undo-agent` does to one path. */
enum class UndoKind {
    /** Write the base content back (the path exists now, or its trashed copy cannot be used). */
    RESTORE_CONTENT,

    /** The agent created the path: soft-delete it into `.trash/`. */
    TRASH,

    /** The agent soft-deleted the path: move its trashed copy back. */
    RESTORE_FROM_TRASH,
}

/** One planned undo step. [content] is the base bytes (also the fallback of RESTORE_FROM_TRASH); [trashPath] is that copy. */
class UndoAction(val path: String, val kind: UndoKind, val content: ByteArray? = null, val trashPath: String? = null) {
    override fun toString(): String = "UndoAction($path, $kind${trashPath?.let { ", $it" } ?: ""})"
}

/** Result of [SvodEngine.applyUndo]. */
sealed interface UndoOutcome {
    /** Every action was applied in ONE commit; [paths] are all paths it touched, `.trash/` ones included. */
    data class Applied(val commit: String, val paths: List<String>) : UndoOutcome

    /** HEAD moved since the plan was made; nothing was touched. */
    data class Stale(val expected: String?, val current: String?) : UndoOutcome

    /** Nothing to revert; no commit. */
    data object NothingToDo : UndoOutcome
}

/** Who a note's creation / last change is attributed to; derived from git only. */
data class Attribution(val name: String, val email: String, val agent: String? = null)

class VaultLockedException(root: Any) : IllegalStateException("vault already locked by another instance: $root")
