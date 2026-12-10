package dev.svod.engine.memory

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.graph.LinkGraph
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc
import java.time.Instant

/**
 * `svod-engine lint`: a read-only health report of the default vault. It finds notes past `expires_at`, `contradicts`
 * links whose target is missing or both active, approved notes with no commit for a number of days, notes awaiting
 * review longer than `reviewDays`, broken `[[wikilinks]]`, and duplicate active notes (same normalized text).
 * With `unrecalledDays` it also lists active, non-private notes older than that which `context_pack` has not returned
 * in that many days ([RecallStats]); this stays quiet until recall tracking has run that long.
 *
 * Nothing is written. Findings hold only paths, link targets and dates, never note bodies, so a `<private>` span
 * cannot reach the output. Notes under messy/ or a dot-folder are skipped, as in [RulesExport.collect].
 */
object VaultLint {

    enum class Kind { EXPIRED, DANGLING_CONTRADICTS, UNRESOLVED_CONTRADICTION, STALE, PENDING_REVIEW, BROKEN_LINK, DUPLICATE, UNRECALLED }

    data class Finding(val kind: Kind, val path: String, val detail: String)

    private const val DAY_SECONDS = 86_400L

    /** Findings sorted by kind, then path, then detail. */
    suspend fun run(
        engine: SvodEngine,
        staleDays: Int,
        nowEpoch: Long = System.currentTimeMillis() / 1000,
        reviewDays: Int = DEFAULT_REVIEW_DAYS,
        unrecalledDays: Int? = null,
    ): List<Finding> {
        val all = engine.readAllNotes()
        val notes = all.filterKeys { path -> !path.startsWith("messy/") && path.split('/').none { it.startsWith(".") } }
        val docs = notes.mapValues { MarkdownChunker.parse(it.value) }
        val out = ArrayList<Finding>()

        for ((path, doc) in docs) {
            if (doc.expiresAt != null && doc.expiresAt <= nowEpoch && doc.status != "revoked" && doc.supersededBy == null) {
                out += Finding(Kind.EXPIRED, path, "expired ${Instant.ofEpochSecond(doc.expiresAt)}")
            }
        }

        for ((path, doc) in docs) {
            for (raw in contradictsTargets(doc)) {
                // A target under messy/ exists (it is not missing), it is just not linted.
                val target = when {
                    raw in all -> raw
                    "$raw.md" in all -> "$raw.md"
                    else -> null
                }
                if (target == null) {
                    out += Finding(Kind.DANGLING_CONTRADICTS, path, "contradicts $raw (missing)")
                    continue
                }
                val other = docs[target] ?: continue
                if (target == path || !active(doc, nowEpoch) || !active(other, nowEpoch)) continue
                val (a, b) = if (path < target) path to target else target to path
                out += Finding(Kind.UNRESOLVED_CONTRADICTION, a, "contradicts $b (both active)")
            }
        }

        for ((path, doc) in docs) {
            if (doc.status != "active") continue
            val epoch = engine.history(path, 1).firstOrNull()?.epochSeconds ?: continue
            val age = nowEpoch - epoch
            if (age > staleDays.toLong() * DAY_SECONDS) {
                out += Finding(Kind.STALE, path, "unchanged for ${age / DAY_SECONDS} days")
            }
        }

        for ((path, doc) in docs) {
            if (!awaitsReview(doc, nowEpoch)) continue
            val epoch = engine.history(path, 1).firstOrNull()?.epochSeconds ?: continue
            val age = nowEpoch - epoch
            if (age > reviewDays.toLong() * DAY_SECONDS) {
                out += Finding(Kind.PENDING_REVIEW, path, "awaiting review for ${age / DAY_SECONDS} days")
            }
        }

        // Resolve over every vault file, as the link tool does (a link into messy/ or to an attachment such as
        // `![[diagram.png]]` works); report only linted sources. Link targets are printed, so they come from
        // private-stripped text, and a `private: true` note links nothing.
        val linkText = engine.list().associateWith { "" } + all.mapValues { (path, raw) ->
            val hidden = docs[path]?.private ?: MarkdownChunker.isPrivateNote(raw)
            if (hidden) "" else MarkdownChunker.stripPrivateSpans(raw)
        }
        for ((source, target) in LinkGraph.build(linkText).unresolvedEdges()) {
            if (source !in notes) continue
            // `[[#Heading]]` points into the note itself; there is no other note to miss.
            if (target.substringBefore('#').substringBefore('|').isBlank()) continue
            out += Finding(Kind.BROKEN_LINK, source, "[[$target]]")
        }

        // Active, non-private notes whose body matches after dropping private spans and normalizing case,
        // punctuation and whitespace; reported once per group under the smallest path, listing only the other paths.
        val groups = HashMap<String, MutableList<String>>()
        for ((path, doc) in docs) {
            if (doc.private || !active(doc, nowEpoch)) continue
            val key = FactClassifier.normalize(MarkdownChunker.stripPrivateSpans(doc.body))
            if (key.isEmpty()) continue
            groups.getOrPut(key) { ArrayList() } += path
        }
        for (paths in groups.values) {
            if (paths.size < 2) continue
            val sorted = paths.sorted()
            out += Finding(Kind.DUPLICATE, sorted.first(), "same text as " + sorted.drop(1).joinToString(", "))
        }

        // Opt-in: active notes `context_pack` has not returned for N days. Quiet until tracking has run N days, and
        // a note younger than N days has had no chance to be recalled yet.
        if (unrecalledDays != null) {
            val cutoff = nowEpoch - unrecalledDays.toLong() * DAY_SECONDS
            val stats = RecallStats.load(engine.root)
            if (stats != null && stats.since > 0 && stats.since <= cutoff) {
                for ((path, doc) in docs) {
                    if (doc.private || !active(doc, nowEpoch)) continue
                    val entry = stats.notes[path]
                    // Recalled within the window: no finding, so skip the git history lookup.
                    if (entry != null && entry.lastAt >= cutoff) continue
                    val epoch = engine.history(path, 1).firstOrNull()?.epochSeconds ?: continue
                    if (epoch >= cutoff) continue
                    if (entry == null) out += Finding(Kind.UNRECALLED, path, "never recalled")
                    else out += Finding(Kind.UNRECALLED, path, "last recalled ${Instant.ofEpochSecond(entry.lastAt)}")
                }
            }
        }

        return out.distinct().sortedWith(compareBy<Finding>({ it.kind }, { it.path }, { it.detail }))
    }

    /** The `contradicts` targets: one path, or a YAML list of paths. */
    private fun contradictsTargets(doc: ParsedDoc): List<String> = when (val v = doc.frontmatter["contradicts"]) {
        null -> emptyList()
        is Collection<*> -> v.mapNotNull { it?.toString()?.trim() }
        else -> listOf(v.toString().trim())
    }.filter { it.isNotEmpty() }

    /** Same rule as recall visibility: not provisional or revoked, not superseded, not expired. */
    private fun active(doc: ParsedDoc, now: Long): Boolean =
        doc.status != "provisional" && doc.status != "revoked" && doc.supersededBy == null &&
            !(doc.expiresAt != null && doc.expiresAt <= now)

    /**
     * The Memory review queue's rule (provisional or needs-review, not revoked, superseded, expired or private);
     * unlike the queue, lint never sees `messy/` drafts.
     */
    private fun awaitsReview(doc: ParsedDoc, now: Long): Boolean =
        (doc.status == "provisional" || doc.needsReview) && doc.status != "revoked" && doc.supersededBy == null &&
            !(doc.expiresAt != null && doc.expiresAt <= now) && !doc.private

    /** Days a note may wait for review before [Kind.PENDING_REVIEW] reports it (`--review-days`). */
    const val DEFAULT_REVIEW_DAYS = 7
}
