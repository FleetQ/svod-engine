package dev.svod.engine.memory

import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.VaultReader
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc

/**
 * `svod-engine review-stats`: per proposing agent, how many memories are approved, declined and waiting, and the paths
 * of the declined ones. It reads the committed state through a [VaultReader], so it works beside a running engine.
 * Nothing is written, and no note text or review reason leaves this object.
 *
 * Limits: only the latest decision stored on a note is known. A reviewed note later revoked by hand counts as declined.
 * A superseded note counts as what it was before that, read from its history at its current path; when that path has no
 * earlier version (it was moved afterwards) it counts as approved. Deleted notes and notes whose frontmatter cannot be
 * parsed are not counted. The proposer is the newest agent commit no later than `reviewed_at`, so host clocks that
 * disagree can leave a note without an agent, and an agent that moved the note or one it links to counts as its proposer.
 */
object ReviewStats {

    data class Row(val agent: String?, val approved: Int, val declined: Int, val waiting: Int, val declinedPaths: List<String>)

    data class Stats(val rows: List<Row>, val approved: Int, val declined: Int, val waiting: Int)

    private enum class Group { APPROVED, DECLINED, WAITING }

    private class Counts {
        var approved = 0
        var declined = 0
        var waiting = 0
        val declinedPaths = ArrayList<String>()
    }

    /** [sinceEpoch] filters approved and declined notes on `reviewed_at`; waiting notes are never filtered. */
    fun build(vault: VaultReader, identify: (CommitInfo) -> String?, sinceEpoch: Long?, nowEpoch: Long): Stats {
        val byAgent = HashMap<String?, Counts>()
        vault.forEachNote note@{ path, text ->
            if (path.startsWith(SESSIONS_PREFIX)) return@note
            val doc = MarkdownChunker.parse(text)
            if (doc.private) return@note
            val current = groupOf(doc, nowEpoch) ?: return@note
            val reviewedAt = if (current == Group.WAITING) null else reviewedEpoch(doc)
            if (current != Group.WAITING && sinceEpoch != null && (reviewedAt == null || reviewedAt < sinceEpoch)) return@note
            val commits = vault.contributors(path)
            val group = if (current == Group.APPROVED && doc.status == "revoked") {
                groupBeforeSuperseded(vault, path, doc, commits) ?: return@note
            } else current
            // A bare date (midnight UTC) does not say when on that day the review was, so the whole day counts.
            val decidedBy = reviewedAt?.let { if (it % DAY_SECONDS == 0L) it + DAY_SECONDS - 1 else it }
            // Not the latest commit: after a review that is the reviewer's, and a later agent may have superseded the note.
            val agent = newestAgent(commits.filter { decidedBy == null || it.epochSeconds <= decidedBy }, identify)
            val counts = byAgent.getOrPut(agent) { Counts() }
            when (group) {
                Group.APPROVED -> counts.approved++
                Group.DECLINED -> {
                    counts.declined++
                    counts.declinedPaths += path
                }
                Group.WAITING -> counts.waiting++
            }
        }
        val rows = byAgent.map { (agent, c) -> Row(agent, c.approved, c.declined, c.waiting, c.declinedPaths.sorted()) }
            .sortedWith(compareBy<Row> { it.agent == null }.thenByDescending { it.declined }.thenBy { it.agent })
        return Stats(rows, rows.sumOf { it.approved }, rows.sumOf { it.declined }, rows.sumOf { it.waiting })
    }

    private fun groupOf(doc: ParsedDoc, nowEpoch: Long): Group? = when {
        VaultLint.awaitsReview(doc, nowEpoch) -> Group.WAITING
        MemoryReview.isDeclined(doc) -> Group.DECLINED
        // Revoked with superseded_by: approved, then replaced, unless [groupBeforeSuperseded] finds otherwise.
        doc.frontmatter["reviewed_at"] != null && doc.status != "provisional" &&
            (doc.status != "revoked" || doc.supersededBy != null) -> Group.APPROVED
        else -> null
    }

    /**
     * What the superseded [doc] was under the same review before it was replaced. `remember` with `supersedes` also
     * retires a declined note, or a reopened one (null: nobody decided on it), and overwrites its status.
     */
    private fun groupBeforeSuperseded(vault: VaultReader, path: String, doc: ParsedDoc, commits: List<CommitInfo>): Group? {
        val before = commits.asSequence()
            .mapNotNull { vault.textAt(path, it.commit)?.let(MarkdownChunker::parse) }
            .firstOrNull { it.supersededBy == null && it.frontmatter["reviewed_at"] == doc.frontmatter["reviewed_at"] }
        return when (before?.status) {
            "provisional" -> null
            "revoked" -> Group.DECLINED
            else -> Group.APPROVED
        }
    }

    private const val DAY_SECONDS = 86_400L

    /** The agent of the newest of [commits] that [identify] gives one; the first listed wins a tie. */
    internal fun newestAgent(commits: List<CommitInfo>, identify: (CommitInfo) -> String?): String? =
        commits.filter { identify(it) != null }.maxByOrNull { it.epochSeconds }?.let(identify)

    private fun reviewedEpoch(doc: ParsedDoc): Long? = reviewedInstant(doc)?.epochSecond

    /** `reviewed_at` as an instant: an unquoted YAML timestamp, an ISO instant or an ISO date; else null. */
    internal fun reviewedInstant(doc: ParsedDoc): java.time.Instant? {
        val value = doc.frontmatter["reviewed_at"]
        if (value is java.util.Date) return value.toInstant()
        val text = value?.toString()?.trim() ?: return null
        return runCatching { java.time.Instant.parse(text) }
            .recoverCatching { java.time.LocalDate.parse(text).atStartOfDay(java.time.ZoneOffset.UTC).toInstant() }
            .getOrNull()
    }
}
