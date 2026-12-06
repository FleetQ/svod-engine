package dev.svod.engine.core

/**
 * Incident recovery for one agent (`svod-engine undo-agent`): find every commit since a point that belongs to the
 * agent and plan how to put each path it touched back the way it was just before the agent first touched it (so
 * earlier edits by others in the window are kept). [plan] only reads; [apply] makes
 * ONE new commit through [SvodEngine.applyUndo]. History is never rewritten and nothing is hard-deleted: a file the
 * agent created goes to `.trash/`, a file it soft-deleted comes back from there.
 *
 * Paths that anyone else changed after the agent first touched them are skipped, not merged: the plan lists them
 * with the later commit so a person can decide.
 */
object AgentUndo {

    /** A commit belongs to the agent when its `Svod-Agent` trailer is [agentId] or its author email is in [emails]. */
    data class AgentMatcher(val agentId: String, val emails: Set<String> = emptySet()) {
        fun matches(e: ChangeEntry): Boolean = e.agent == agentId || e.authorEmail in emails
    }

    /** A path left alone because [authorName] changed it later in commit [commit] (short id). */
    data class Skip(val path: String, val authorName: String, val commit: String)

    data class UndoPlan(
        val agent: String,
        val since: String,
        /** HEAD the plan was computed against; [apply] refuses when it has moved. Null for an empty repository. */
        val headAtPlan: String?,
        /** The commit the window starts after; null when it starts before the first commit. */
        val base: String?,
        /** The agent's commits in the window, oldest first. */
        val commits: List<String>,
        /** Sorted by path. */
        val actions: List<UndoAction>,
        /** Sorted by path. */
        val skipped: List<Skip>,
    )

    private const val TRASH = ".trash/"

    /** Paths undo never plans on its own: engine state, git internals and trashed copies (only moved back by a restore). */
    private fun plannable(p: String): Boolean {
        val top = p.substringBefore('/')
        return top != ".svod" && top != ".git" && !p.startsWith(TRASH) && VaultPath.ofOrNull(p) != null
    }

    /** Read-only: the actions that would undo [matcher]'s commits since [since] (commit id/ref or ISO instant/date). */
    suspend fun plan(engine: SvodEngine, matcher: AgentMatcher, since: String): UndoPlan {
        val window = engine.undoWindow(since)
        val commits = window.commits
        val mine = commits.filter(matcher::matches)
        val head = window.head
        if (mine.isEmpty() || head == null) {
            return UndoPlan(matcher.agentId, since, head, window.baseCommit, emptyList(), emptyList(), emptyList())
        }

        // Every path the agent touched (both sides of a move), with the window index of its first touch.
        val firstTouch = LinkedHashMap<String, Int>()
        // The agent's soft deletes: original path → `.trash/` path (the latest one wins).
        val trashedBy = HashMap<String, String>()
        commits.forEachIndexed { i, c ->
            if (!matcher.matches(c)) return@forEachIndexed
            for (pc in c.paths) {
                for (p in listOfNotNull(pc.path, pc.oldPath)) if (plannable(p)) firstTouch.putIfAbsent(p, i)
                if (pc.kind == ChangeKind.DELETE && pc.oldPath != null && pc.path.startsWith(TRASH)) trashedBy[pc.oldPath] = pc.path
            }
        }

        // The window index of the newest commit by anyone else that touched each path (both sides of a move).
        val lastOther = HashMap<String, Int>()
        commits.forEachIndexed { i, c ->
            if (matcher.matches(c)) return@forEachIndexed
            for (pc in c.paths) for (p in listOfNotNull(pc.path, pc.oldPath)) lastOther[p] = i
        }

        val actions = ArrayList<UndoAction>()
        val skipped = ArrayList<Skip>()
        for ((path, first) in firstTouch) {
            val laterIdx = lastOther[path]
            if (laterIdx != null && laterIdx > first) {
                val later = commits[laterIdx]
                skipped += Skip(path, later.authorName, later.commit.take(7))
                continue
            }
            // The content just before the agent's first touch, so earlier edits by others in the window are kept.
            val before = if (first == 0) window.baseCommit else "${commits[first].commit}^"
            val baseBytes = before?.let { engine.bytesAtRevision(path, it) }
            val headBytes = engine.bytesAtRevision(path, head)
            when {
                baseBytes == null && headBytes == null -> {}
                baseBytes == null -> actions += UndoAction(path, UndoKind.TRASH)
                headBytes == null -> {
                    val trashPath = trashedBy[path]
                    val usable = trashPath != null && engine.bytesAtRevision(trashPath, head)?.contentEquals(baseBytes) == true
                    actions += if (usable) UndoAction(path, UndoKind.RESTORE_FROM_TRASH, baseBytes, trashPath)
                    else UndoAction(path, UndoKind.RESTORE_CONTENT, baseBytes)
                }
                !baseBytes.contentEquals(headBytes) -> actions += UndoAction(path, UndoKind.RESTORE_CONTENT, baseBytes)
            }
        }
        return UndoPlan(
            agent = matcher.agentId,
            since = since,
            headAtPlan = head,
            base = window.baseCommit,
            commits = mine.map { it.commit },
            actions = actions.sortedBy { it.path },
            skipped = skipped.sortedBy { it.path },
        )
    }

    /** `undo-agent: <agent> since <since> (<n> paths)`, then the reverted commits and the skipped paths. */
    fun message(plan: UndoPlan): String = buildString {
        append("undo-agent: ${plan.agent} since ${plan.since} (${plan.actions.size} paths)\n\n")
        append("Reverted commits:\n")
        plan.commits.forEach { append("- ").append(it).append('\n') }
        if (plan.skipped.isNotEmpty()) {
            append("\nSkipped (changed later by someone else):\n")
            plan.skipped.forEach { append("- ${it.path} (${it.authorName}, ${it.commit})\n") }
        }
    }.trimEnd()

    /** Apply [plan] in one commit by [author]; [UndoOutcome.Stale] when HEAD moved since [plan] was made. */
    suspend fun apply(engine: SvodEngine, plan: UndoPlan, author: Author = Author.UNDO, message: String = message(plan)): UndoOutcome {
        val head = plan.headAtPlan ?: return UndoOutcome.NothingToDo
        return engine.applyUndo(plan.actions, head, author, message)
    }
}
