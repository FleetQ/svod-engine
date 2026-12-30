package dev.svod.engine.memory

import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.VaultReader
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc

/**
 * Every approve, decline and reopen decision in the git history of the vault's current, non-private memories, for the
 * `reviews.json` part of `evidence-pack`. A decision is a commit that changed `reviewed_at` of an existing note.
 * Read-only; no note text, title, subject, review reason or email leaves this object.
 *
 * It is a record, not proof: git authorship is not signed. Deleted notes are not listed, and a decision on a side of a
 * merge that git's history simplification drops can be missing.
 */
object ReviewLog {

    data class Decision(
        val path: String,
        val decision: String,
        val reviewer: String,
        val decidedByAgent: String?,
        val decidedAt: Long,
        val reviewedAt: String?,
        val commit: String,
        val proposedBy: String?,
    )

    /** [untracedPaths]: notes whose present `reviewed_at` matches no listed decision. */
    data class Log(val decisions: List<Decision>, val untracedPaths: List<String>)

    /** [sinceEpoch] filters decisions on commit time, not [Log.untracedPaths]. */
    fun build(vault: VaultReader, identify: (CommitInfo) -> String?, sinceEpoch: Long?, shallow: Boolean): Log {
        val decisions = ArrayList<Decision>()
        val untraced = ArrayList<String>()
        vault.forEachNote note@{ path, text ->
            if (path.startsWith(SESSIONS_PREFIX)) return@note
            val doc = MarkdownChunker.parse(text)
            if (doc.private || listOf("status", "type", "reviewed_at").none { it in doc.frontmatter }) return@note
            val found = HashSet<Any>()
            val versions = vault.versions(path)
            for ((i, version) in versions.withIndex()) {
                val then = vault.textAt(version.path, version.commit.commit)?.let(MarkdownChunker::parse) ?: continue
                val reviewed = reviewedKey(then) ?: continue
                val before = version.parents.map { p ->
                    p.path?.let { vault.textAt(it, p.commit) }?.let(MarkdownChunker::parse)
                }
                if (before.all { it == null } || before.any { it != null && reviewedKey(it) == reviewed }) continue
                if (then.private) continue
                val decision = decisionOf(then) ?: continue
                found += reviewed
                // In a shallow clone a commit without parents seems to have written every older note.
                val earlier = versions.drop(i + 1).filterNot { shallow && it.parents.isEmpty() }.map { it.commit }
                decisions += Decision(
                    path = path,
                    decision = decision,
                    reviewer = version.commit.authorName,
                    decidedByAgent = identify(version.commit),
                    decidedAt = version.commit.epochSeconds,
                    reviewedAt = ReviewStats.reviewedInstant(then)?.toString(),
                    commit = version.commit.commit,
                    proposedBy = ReviewStats.newestAgent(earlier, identify),
                )
            }
            val present = reviewedKey(doc)
            if (present != null && present !in found) untraced += path
        }
        return Log(
            decisions.filter { sinceEpoch == null || it.decidedAt >= sinceEpoch }
                .sortedWith(compareBy<Decision> { it.decidedAt }.thenBy { it.path }.thenBy { it.commit }),
            untraced.sorted(),
        )
    }

    /** `reviewed_at` for comparison: the instant when it parses, else the value as loaded. */
    private fun reviewedKey(doc: ParsedDoc): Any? = ReviewStats.reviewedInstant(doc) ?: doc.frontmatter["reviewed_at"]

    private fun decisionOf(doc: ParsedDoc): String? = when {
        doc.status == "active" -> "approved"
        doc.status == "revoked" && doc.supersededBy == null -> "declined"
        doc.status == "provisional" -> "reopened"
        else -> null
    }
}
