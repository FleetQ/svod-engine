package dev.svod.engine.memory

import dev.svod.engine.core.ChangeKind
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.MarkdownChunker

/**
 * `svod-engine agent-report`: a read-only per-agent summary of the default vault since a point in time. It counts each
 * agent's commits and the notes it created, changed, deleted, moved and restored, the distinct paths it touched, its
 * first and last commit, the notes it last changed that now wait for review, and (passed in as plain counts, so this
 * package needs nothing from mcp) its audit-log outcomes. Commits that [build]'s `identify` cannot match to an agent
 * are counted as one `otherCommits` number. Nothing is written.
 */
object AgentReport {

    data class Row(
        val agent: String,
        val configured: Boolean,
        val commits: Int,
        val created: Int,
        val changed: Int,
        val deleted: Int,
        val moved: Int,
        val restored: Int,
        val paths: Int,
        val firstEpoch: Long?,
        val lastEpoch: Long?,
        val held: List<String>,
        val audit: Map<String, Int>,
    )

    data class Report(val since: String?, val rows: List<Row>, val otherCommits: Int, val auditSkipped: Int)

    private fun ignored(path: String) = path.startsWith(".svod/") || path.startsWith(".git/")

    private class Acc {
        var commits = 0
        var created = 0
        var changed = 0
        var deleted = 0
        var moved = 0
        var restored = 0
        val paths = HashSet<String>()
        var first: Long? = null
        var last: Long? = null
    }

    suspend fun build(
        engine: SvodEngine,
        identify: (dev.svod.engine.core.ChangeEntry) -> String?,
        configuredAgents: List<String>,
        since: String?,
        audit: Map<String, Map<String, Int>>,
        auditSkipped: Int = 0,
        nowEpoch: Long,
    ): Report {
        val window = engine.undoWindow(since ?: "1970-01-01")
        val accs = HashMap<String, Acc>()
        val lastBy = HashMap<String, String>() // path -> agent that made the last change in the window (or "" for others)
        var others = 0
        for (c in window.commits) { // oldest first
            val agent = identify(c)
            if (agent == null) others++
            val acc = agent?.let { accs.getOrPut(it) { Acc() } }
            if (acc != null) {
                acc.commits++
                acc.first = minOf(acc.first ?: c.epochSeconds, c.epochSeconds)
                acc.last = maxOf(acc.last ?: c.epochSeconds, c.epochSeconds)
            }
            for (p in c.paths) {
                // A soft delete moves the note to .trash/; the note's own path is the old one.
                val path = if (p.kind == ChangeKind.DELETE) p.oldPath ?: p.path else p.path
                if (ignored(path) || ignored(p.path)) continue
                lastBy[path] = agent ?: ""
                if (acc == null) continue
                acc.paths += path
                when (p.kind) {
                    ChangeKind.ADD -> acc.created++
                    ChangeKind.MODIFY -> acc.changed++
                    ChangeKind.DELETE -> acc.deleted++
                    ChangeKind.RENAME -> acc.moved++
                    ChangeKind.RESTORE -> acc.restored++
                }
            }
        }
        val held = HashMap<String, MutableList<String>>()
        for ((path, agent) in lastBy.entries.sortedBy { it.key }) {
            // Session transcripts never enter the review queue (MemoryReview), so they are never held either.
            if (agent.isEmpty() || !path.endsWith(".md") || path.startsWith(".trash/") || path.startsWith(SESSIONS_PREFIX)) continue
            val text = engine.read(path)?.text ?: continue
            if (VaultLint.awaitsReview(MarkdownChunker.parse(text), nowEpoch)) held.getOrPut(agent) { ArrayList() } += path
        }
        val ids = (configuredAgents + accs.keys + audit.keys).toSortedSet()
        val rows = ids.map { id ->
            val a = accs[id]
            Row(
                agent = id,
                configured = id in configuredAgents,
                commits = a?.commits ?: 0,
                created = a?.created ?: 0,
                changed = a?.changed ?: 0,
                deleted = a?.deleted ?: 0,
                moved = a?.moved ?: 0,
                restored = a?.restored ?: 0,
                paths = a?.paths?.size ?: 0,
                firstEpoch = a?.first,
                lastEpoch = a?.last,
                held = held[id].orEmpty(),
                audit = audit[id].orEmpty(),
            )
        }
        return Report(since, rows, others, auditSkipped)
    }
}
