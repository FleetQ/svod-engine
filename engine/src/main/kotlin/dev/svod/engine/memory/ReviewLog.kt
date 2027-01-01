package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.VaultReader
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc
import java.time.Duration
import java.time.Instant

/**
 * Every approve, decline and reopen decision in the git history of the vault's current, non-private memories, for the
 * `reviews.json` part of `evidence-pack`. A decision is a commit that set `reviewed_at` of an existing note to a value
 * the note never had before; a commit that puts an earlier value back, as `undo-agent` does, is not one.
 * Read-only; no note text, title, subject, review reason or email leaves this object.
 *
 * It is a record, not proof: git authorship is not signed. Deleted notes are not listed, not even under a new note at
 * the same path, and a decision on a side of a merge that git's history simplification drops can be missing.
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

    /** [untracedPaths]: notes whose present `reviewed_at` matches no listed decision or cannot be read. */
    data class Log(val decisions: List<Decision>, val untracedPaths: List<String>)

    /** [sinceEpoch] filters decisions on commit time, not [Log.untracedPaths]. */
    fun build(vault: VaultReader, identify: (CommitInfo) -> String?, sinceEpoch: Long?, shallow: Boolean): Log {
        val decisions = ArrayList<Decision>()
        val untraced = ArrayList<String>()
        vault.forEachNote { path, text ->
            val note = trace(vault, path, text, identify, shallow)
            decisions += note.decisions
            if (note.untraced) untraced += path
        }
        return Log(
            decisions.filter { sinceEpoch == null || it.decidedAt >= sinceEpoch }
                .sortedWith(compareBy<Decision> { it.decidedAt }.thenBy { it.path }.thenBy { it.commit }),
            untraced.sorted(),
        )
    }

    /** The decisions [build] lists for the note at [path], whose current text is [text]. */
    fun forNote(
        vault: VaultReader, path: String, text: String, identify: (CommitInfo) -> String?, shallow: Boolean,
    ): List<Decision> = trace(vault, path, text, identify, shallow).decisions

    private data class Trace(val decisions: List<Decision>, val untraced: Boolean)

    private val NOTHING = Trace(emptyList(), untraced = false)

    private fun trace(
        vault: VaultReader, path: String, text: String, identify: (CommitInfo) -> String?, shallow: Boolean,
    ): Trace {
        if (path.startsWith(SESSIONS_PREFIX)) return NOTHING
        val doc = MarkdownChunker.parse(text)
        if (doc.private) return NOTHING
        // Frontmatter that is not valid YAML parses as empty; its earlier decisions still count.
        val unreadable = doc.frontmatter.isEmpty() && MemoryReview.isReviewed(text)
        if (!unreadable && listOf("status", "type", "reviewed_at").none { it in doc.frontmatter }) return NOTHING
        val decisions = ArrayList<Decision>()
        val found = HashSet<Any>()
        val versions = vault.versions(path)
        // Oldest first. A review always stamps a new `reviewed_at`, so a value the note had before (in a parent, or
        // further back) was put back by an undo, a restore or an old copy: nobody decided anything in that commit.
        val seen = HashSet<Any>()
        for ((i, version) in versions.withIndex().reversed()) {
            val then = vault.textAt(version.path, version.commit.commit)?.let(MarkdownChunker::parse) ?: continue
            val reviewed = reviewedKey(then) ?: continue
            val before = version.parents.mapNotNull { p ->
                p.path?.let { vault.textAt(it, p.commit) }?.let(MarkdownChunker::parse)
            }
            before.mapNotNullTo(seen, ::reviewedKey)
            val putBack = seen.any { sameReview(it, reviewed) }
            seen += reviewed
            if (putBack || before.isEmpty() || then.private) continue
            // The value an undo puts back can be older than the history of a shallow clone.
            if (version.commit.authorEmail == Author.UNDO.email) continue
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
        return Trace(decisions, unreadable || (present != null && found.none { sameReview(it, present) }))
    }

    /** `reviewed_at` for comparison: the instant when it parses, else the value as loaded. */
    private fun reviewedKey(doc: ParsedDoc): Any? = ReviewStats.reviewedInstant(doc) ?: doc.frontmatter["reviewed_at"]

    /**
     * Whether two [reviewedKey]s are one review. A sync merge writes the quoted instant back unquoted, and SnakeYAML
     * loads that as a Date rounded to milliseconds, so instants less than one apart are the same.
     */
    private fun sameReview(a: Any, b: Any): Boolean =
        if (a is Instant && b is Instant) Duration.between(a, b).abs() < Duration.ofMillis(1) else a == b

    private fun decisionOf(doc: ParsedDoc): String? = when {
        doc.status == "active" -> "approved"
        doc.status == "revoked" && doc.supersededBy == null -> "declined"
        doc.status == "provisional" -> "reopened"
        else -> null
    }
}
