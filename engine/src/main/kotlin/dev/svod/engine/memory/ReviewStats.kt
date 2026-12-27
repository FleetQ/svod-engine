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
 * Limits: only the latest decision stored on a note is known. A reviewed note later revoked by hand counts as declined,
 * and a declined note given `superseded_by` by hand counts as approved. Deleted notes and notes whose frontmatter cannot
 * be parsed are not counted. The proposer is the newest agent commit no later than `reviewed_at`, so host clocks that
 * disagree can leave a note without an agent.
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
            val group = groupOf(doc, nowEpoch) ?: return@note
            val reviewedAt = if (group == Group.WAITING) null else reviewedEpoch(doc)
            if (group != Group.WAITING && sinceEpoch != null && (reviewedAt == null || reviewedAt < sinceEpoch)) return@note
            // Not the latest commit: after a review that is the reviewer's, and a later agent may have superseded the note.
            val agent = vault.contributors(path)
                .filter { (reviewedAt == null || it.epochSeconds <= reviewedAt) && identify(it) != null }
                .maxByOrNull { it.epochSeconds }
                ?.let(identify)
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
        // Revoked with superseded_by: approved, then replaced.
        doc.frontmatter["reviewed_at"] != null && doc.status != "provisional" &&
            (doc.status != "revoked" || doc.supersededBy != null) -> Group.APPROVED
        else -> null
    }

    /** `reviewed_at` in epoch seconds: an unquoted YAML timestamp, an ISO instant or an ISO date; else null. */
    private fun reviewedEpoch(doc: ParsedDoc): Long? {
        val value = doc.frontmatter["reviewed_at"]
        if (value is java.util.Date) return value.toInstant().epochSecond
        val text = value?.toString()?.trim() ?: return null
        return runCatching { java.time.Instant.parse(text).epochSecond }
            .recoverCatching { java.time.LocalDate.parse(text).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }
            .getOrNull()
    }
}
