package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.FileContent
import dev.svod.engine.core.GuardedWrite
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.core.takeWhole
import dev.svod.engine.graph.LinkResolver
import dev.svod.engine.graph.Relations
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc
import dev.svod.engine.index.SearchFilters
import java.time.LocalDate
import java.time.ZoneOffset

/** [fm] serialized as a `---` fenced YAML block, key order kept. */
fun frontmatterFences(fm: Map<String, Any?>): String {
    val opts = org.yaml.snakeyaml.DumperOptions().apply {
        defaultFlowStyle = org.yaml.snakeyaml.DumperOptions.FlowStyle.BLOCK
        isAllowUnicode = true
    }
    val yaml = org.yaml.snakeyaml.Yaml(opts).dump(fm).trimEnd('\n')
    return "---\n$yaml\n---\n"
}

private val FRONTMATTER_BLOCK = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
private val TOP_LEVEL_KEY = Regex("^([A-Za-z_][A-Za-z0-9_-]*)\\s*:(.*)$")
private val PLAIN_SCALAR = Regex("^[a-z]+$")

/**
 * [raw] with top-level frontmatter keys in [set] replaced (or appended) and keys in [remove] deleted,
 * line by line, so every other byte stays as written. Re-dumping the whole map instead rewrote lines the
 * caller never touched: SnakeYAML loads an unquoted `created: 2026-09-01T10:00:00Z` as a Date and dumps
 * it in another form, and comments are lost. Returns null when the patch is not unambiguous (a touched
 * key repeated, or holding a block, multi-line or flow value) or the result does not parse back to
 * exactly the expected frontmatter and body; the caller then falls back to [frontmatterFences].
 */
fun patchFrontmatter(raw: String, set: Map<String, String>, remove: Set<String>): String? {
    val m = FRONTMATTER_BLOCK.find(raw) ?: return null
    val block = m.groups[1]!!
    val newline = if (raw.substring(0, block.range.first).endsWith("\r\n")) "\r\n" else "\n"
    val lines = block.value.split("\n").map { it.removeSuffix("\r") }.toMutableList()
    val touched = set.keys + remove

    val index = HashMap<String, Int>()
    for ((i, line) in lines.withIndex()) {
        val key = TOP_LEVEL_KEY.find(line)?.groupValues?.get(1) ?: continue
        if (key !in touched) continue
        if (index.put(key, i) != null) return null
        val value = TOP_LEVEL_KEY.find(line)!!.groupValues[2].trim()
        val continued = lines.getOrNull(i + 1)?.let { it.startsWith(" ") || it.startsWith("\t") || it.startsWith("-") } == true
        if (value.isEmpty() || value[0] in "|>[{&*!" || continued) return null
    }

    fun scalar(v: String) = if (PLAIN_SCALAR.matches(v) && org.yaml.snakeyaml.Yaml().load<Any?>(v) is String) v else "'" + v.replace("'", "''") + "'"
    for ((key, value) in set) index[key]?.let { lines[it] = "$key: ${scalar(value)}" }
    for (i in index.filterKeys { it in remove }.values.sortedDescending()) lines.removeAt(i)
    for ((key, value) in set) if (key !in index) lines += "$key: ${scalar(value)}"

    val patched = raw.substring(0, block.range.first) + lines.joinToString(newline) + raw.substring(block.range.last + 1)
    val before = MarkdownChunker.parse(raw)
    val after = MarkdownChunker.parse(patched)
    val expected = LinkedHashMap(before.frontmatter).apply { keys.removeAll(remove); putAll(set) }
    return patched.takeIf { after.frontmatter == expected && after.body == before.body }
}

/**
 * The review queue for agent-written memory. `remember` stores fact/policy/procedure as `provisional`, which the
 * default recall filter hides, so without a person confirming them most memories never reach an agent.
 * Approval has no MCP tool, which keeps review with a person for agents that follow the defaults. It is not a security
 * boundary: `remember` honors a caller's `status` only where review does not hold the memory, and
 * `write`/`edit` can change frontmatter (`memory.protectReviewed` stops that once reviewed).
 */
object MemoryReview {

    /** The viewer link to the stored [path] under [base]; MCP results and `review-digest --links` share it. */
    internal fun reviewLink(base: String, path: String): String {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8).replace("+", "%20").replace("%2F", "/")
        return "$base#review=$encoded"
    }

    data class ReviewItem(
        val path: String,
        val title: String,
        val excerpt: String,
        val type: String?,
        val status: String?,
        val subject: String?,
        val confidence: Double?,
        val source: String?,
        val created: String?,
        val contradicts: String?,
        val supersedes: String?,
        val needsReview: Boolean,
        val revision: String,
        /** From the note's latest commit, as in [ReviewDigest]; all four null when it has none. */
        val agent: String? = null,
        val author: String? = null,
        val changedAt: String? = null,
        val waitDays: Long? = null,
        /** Why the engine held the note ([ReviewCauses]); empty when nothing is recorded. */
        val reviewCauses: List<String> = emptyList(),
        /** The `YYYY-MM-DD` this memory was set aside until; null once that day has come. */
        val deferredUntil: String? = null,
    )

    /** A memory a person approved or declined; only the latest decision is in the frontmatter. */
    data class DecidedItem(
        val path: String,
        val title: String,
        val excerpt: String,
        val type: String?,
        val status: String,
        val subject: String?,
        val revision: String,
        val reviewedAt: String,
        val reviewedBy: String?,
        val reviewReason: String?,
    )

    data class RulebookItem(val path: String, val title: String, val type: String, val subject: String?, val summary: String)

    /** [items] is cut at the requested limit; [total] is how many rules there are. */
    data class Rulebook(val items: List<RulebookItem>, val total: Int, val awaitingReview: Int)

    enum class Action(val wire: String, val status: String?) {
        APPROVE("approve", "active"),
        DECLINE("decline", "revoked"),
        REOPEN("reopen", "provisional"),
        /** Sets a waiting memory aside until a date; its status stays. */
        DEFER("defer", null);

        companion object {
            fun of(wire: String): Action? = entries.firstOrNull { it.wire == wire }
        }
    }

    sealed interface ReviewOutcome {
        /** The engine's write result; only [WriteOutcome.Success] means the new [status] is stored. */
        data class Written(val outcome: WriteOutcome, val status: String) : ReviewOutcome
        data class NotMemory(val path: String) : ReviewOutcome
        data class Missing(val path: String) : ReviewOutcome
        data class Superseded(val path: String, val supersededBy: String) : ReviewOutcome
        /** [agent], bound to the reviewer, wrote or changed the note. */
        data class OwnAgentProposal(val path: String, val agent: String) : ReviewOutcome
        /** The reviewer is not an approver of [path]'s folder. */
        data class NotApprover(val path: String) : ReviewOutcome
        /** Only a memory in the review queue can be deferred. */
        data class NotWaiting(val path: String) : ReviewOutcome
    }

    /** How far ahead a memory can be set aside. */
    const val MAX_DEFER_DAYS = 365L

    private val ISO_DAY = Regex("\\d{4}-\\d{2}-\\d{2}")

    private fun utcDay(epochSeconds: Long): LocalDate = java.time.Instant.ofEpochSecond(epochSeconds).atZone(ZoneOffset.UTC).toLocalDate()

    private fun inDeferWindow(date: LocalDate, nowEpoch: Long): Boolean {
        val today = utcDay(nowEpoch)
        return date > today && date <= today.plusDays(MAX_DEFER_DAYS)
    }

    private fun isoDay(raw: String): LocalDate? =
        raw.takeIf(ISO_DAY::matches)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** [raw] as a date to defer until: `YYYY-MM-DD`, after today in UTC and at most [MAX_DEFER_DAYS] ahead; null otherwise. */
    fun parseDeferUntil(raw: String?, nowEpoch: Long = System.currentTimeMillis() / 1000): LocalDate? =
        raw?.let(::isoDay)?.takeIf { inDeferWindow(it, nowEpoch) }

    /**
     * The `deferred_until` still ahead of [nowEpoch]; a hand-written unquoted date loads as a Date. Any write can set
     * the key, so a broken or far-future value has no effect.
     */
    private fun deferredUntil(doc: ParsedDoc, nowEpoch: Long): LocalDate? = when (val v = doc.frontmatter["deferred_until"]) {
        is java.util.Date -> utcDay(v.time.floorDiv(1000))
        is String -> isoDay(v)
        else -> null
    }?.takeIf { inDeferWindow(it, nowEpoch) }

    const val DEFAULT_LIMIT = 200
    const val MAX_LIMIT = 500
    const val DECIDED_DEFAULT_LIMIT = 50
    const val RULEBOOK_DEFAULT_LIMIT = 40
    const val RULEBOOK_MAX_LIMIT = 200
    val RULEBOOK_DEFAULT_TYPES = listOf("policy", "preference")

    private const val EXCERPT_CHARS = 280
    private const val SUMMARY_CHARS = 160
    private const val TITLE_CHARS = 80

    /** Upper bound on notes read per call; `total` saturates here. */
    private const val SCAN_CAP = 10_000

    private val HEADING = Regex("^#{1,6}\\s+(.*)$")
    private val FENCE = Regex("^(`{3,}|~{3,})")
    private val BOLD_LINE = Regex("^(\\*\\*|__)(.+)\\1$")
    private val WHITESPACE = Regex("\\s+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    /** Up to [limit] queue items in review order (design D4), plus the full count. */
    suspend fun list(
        engine: SvodEngine, index: IndexService, limit: Int, nowEpoch: Long = System.currentTimeMillis() / 1000,
    ): Pair<List<ReviewItem>, Int> {
        val resolver = LinkResolver(engine.list().toSet())
        val items = queue(NoteCache(engine), index, nowEpoch).map { (path, revision, doc) ->
            itemOf(path, revision, doc, resolver).copy(deferredUntil = deferredUntil(doc, nowEpoch)?.toString())
        }.toMutableList()
        // Set-aside memories go last, soonest return date first; nothing is hidden.
        items.sortWith(
            compareBy<ReviewItem> { it.deferredUntil != null }
                .thenBy { it.deferredUntil }
                .thenByDescending { it.needsReview || it.contradicts != null }
                .thenByDescending { it.created?.let(java.time.Instant::parse) }
                .thenBy { it.path },
        )
        val shown = items.take(limit.coerceIn(0, MAX_LIMIT))
        // One git call, and only for the rows that are returned.
        val commits = engine.latestCommits(shown.map { it.path })
        return shown.map { item ->
            val c = commits[item.path] ?: return@map item
            item.copy(
                agent = c.agent,
                author = c.authorName,
                changedAt = java.time.Instant.ofEpochSecond(c.epochSeconds).toString(),
                waitDays = maxOf(0L, (nowEpoch - c.epochSeconds) / 86400),
            )
        } to items.size
    }

    /**
     * Up to [limit] reviewed memories that are `active` or `revoked` and can be reopened, newest decision
     * first, plus the full count.
     */
    suspend fun decided(
        engine: SvodEngine, index: IndexService, limit: Int, nowEpoch: Long = System.currentTimeMillis() / 1000,
    ): Pair<List<DecidedItem>, Int> {
        val cache = NoteCache(engine)
        val paths = listOf("active", "revoked")
            .flatMap { index.enumerate(SearchFilters(status = it, includeAll = true), SCAN_CAP) }
            .distinct()
        val items = paths.mapNotNull { path ->
            val (revision, doc) = cache.get(path) ?: return@mapNotNull null
            // The index can lag a file that was just written; the file decides.
            val at = reviewedAt(doc) ?: return@mapNotNull null
            val status = doc.status?.takeIf { it == "active" || it == "revoked" } ?: return@mapNotNull null
            if (path.startsWith(SESSIONS_PREFIX) || doc.private || doc.supersededBy != null || expired(doc, nowEpoch) ||
                awaitsReview(path, doc, nowEpoch)
            ) return@mapNotNull null
            val masked = MarkdownChunker.stripPrivateSpans(doc.body)
            DecidedItem(
                path = path,
                title = titleOf(path, doc, proseLines(masked)),
                excerpt = excerptOf(masked),
                type = doc.type,
                status = status,
                subject = subjectOf(doc),
                revision = revision,
                reviewedAt = at,
                reviewedBy = maskedStringOf(doc, "reviewed_by"),
                reviewReason = maskedStringOf(doc, "review_reason"),
            )
        }.sortedWith(
            compareByDescending<DecidedItem> { runCatching { java.time.Instant.parse(it.reviewedAt) }.getOrNull() }
                .thenBy { it.path },
        )
        return items.take(limit.coerceIn(0, MAX_LIMIT)) to items.size
    }

    /** The queue size, i.e. `list(...).second`, without building excerpts or sorting. */
    suspend fun awaitingCount(engine: SvodEngine, index: IndexService): Int = queue(NoteCache(engine), index).size

    /** One read and parse per path per call, shared by the rule book and its queue count. */
    private class NoteCache(private val engine: SvodEngine) {
        private val notes = HashMap<String, Pair<String, ParsedDoc>?>()
        suspend fun get(path: String): Pair<String, ParsedDoc>? =
            if (path in notes) notes[path] else engine.read(path)?.let { it.revision to MarkdownChunker.parse(it.text) }.also { notes[path] = it }
    }

    private suspend fun queue(
        cache: NoteCache, index: IndexService, now: Long = System.currentTimeMillis() / 1000,
    ): List<Triple<String, String, ParsedDoc>> {
        return index.enumerateReview(SCAN_CAP).mapNotNull { path ->
            val (revision, doc) = cache.get(path) ?: return@mapNotNull null
            // The index can lag a file that was just written; the file decides.
            Triple(path, revision, doc).takeIf { awaitsReview(path, doc, now) }
        }
    }

    /**
     * Apply [action] to the memory at [path] as a frontmatter rewrite committed by [author]. Approving a
     * procedure, or a memory marked `supersede_on_approval: true` (a `remember` update that was deferred), also
     * revokes the live, reviewed memory of the same type its `supersedes` names ([liveProcedure]) with
     * superseded_by=[path], in the same commit; declining or reopening never touches it.
     * With [separateReviewer], approving is refused when an agent acting for [author] ever changed the note.
     * [mayReview] refuses every action on a note, and an approval that would revoke a note, it answers false for.
     * [Action.DEFER] needs [until] (see [parseDeferUntil]) and only records it; the other actions remove it.
     */
    suspend fun apply(engine: SvodEngine, path: String, action: Action, expectedRevision: String?, author: Author, reason: String? = null,
        separateReviewer: Boolean = false, until: LocalDate? = null, mayReview: (String) -> Boolean = { true },
    ): ReviewOutcome = apply(engine, path, action, expectedRevision, author, reason, separateReviewer, retried = false, until = until, mayReview = mayReview)

    private suspend fun apply(
        engine: SvodEngine, path: String, action: Action, expectedRevision: String?, author: Author, reason: String?,
        separateReviewer: Boolean, retried: Boolean, until: LocalDate? = null, mayReview: (String) -> Boolean = { true },
    ): ReviewOutcome {
        val current = engine.read(path) ?: return ReviewOutcome.Missing(path)
        val doc = MarkdownChunker.parse(current.text)
        if (path.startsWith(SESSIONS_PREFIX) || ("status" !in doc.frontmatter && "type" !in doc.frontmatter)) {
            return ReviewOutcome.NotMemory(path)
        }
        doc.supersededBy?.let { return ReviewOutcome.Superseded(path, it) }
        if (!mayReview(path)) return ReviewOutcome.NotApprover(path)
        // Read after the note, and the write is guarded by its revision: a commit landing in between conflicts.
        if (separateReviewer && action == Action.APPROVE) {
            // git trims the email it stores, so one configured with a stray space must be trimmed here too.
            val email = author.email.trim()
            engine.contributors(path)
                .firstOrNull { it.agent != null && it.authorEmail.trim().equals(email, ignoreCase = true) }
                ?.let { return ReviewOutcome.OwnAgentProposal(path, it.agent!!) }
        }

        if (action == Action.DEFER) {
            if (!awaitsReview(path, doc, System.currentTimeMillis() / 1000)) return ReviewOutcome.NotWaiting(path)
            val set = linkedMapOf("deferred_until" to requireNotNull(until).toString(), "deferred_by" to author.name)
            val text = patchFrontmatter(current.text, set, emptySet())
                ?: (frontmatterFences(LinkedHashMap<String, Any?>(MarkdownChunker.frontmatterForRewrite(current.text)).apply { putAll(set) }) + doc.body)
            val status = if (doc.status == "provisional") "provisional" else "active"
            return ReviewOutcome.Written(engine.write(path, text, expectedRevision ?: current.revision, author), status)
        }

        val status = requireNotNull(action.status)
        val set = linkedMapOf("status" to status, "reviewed_at" to java.time.Instant.now().toString(), "reviewed_by" to author.name).apply { normalizeReason(reason)?.let { put("review_reason", it) } }
        val remove = (if (action != Action.REOPEN) setOf("needs-review", "needsReview") + ReviewCauses.KEY else emptySet()) + listOfNotNull("review_reason".takeIf { it !in set }) + setOf("deferred_until", "deferred_by")
        // The body is never touched: a review changes the memory's state, never what it says.
        val text = patchFrontmatter(current.text, set, remove)
            ?: (frontmatterFences(LinkedHashMap<String, Any?>(MarkdownChunker.frontmatterForRewrite(current.text)).apply { keys.removeAll(remove); putAll(set) }) + doc.body)
        val expected = expectedRevision ?: current.revision

        // Approving a procedure version, or a marked memory, replaces the live one it names, in the same commit.
        val replaces = doc.type == FactClassifier.PROCEDURE_TYPE || doc.frontmatter["supersede_on_approval"] == true
        val live = if (action == Action.APPROVE && replaces) {
            liveProcedure(engine, path, supersedesOf(doc), doc.type)
        } else null
        if (live != null && !mayReview(live.first)) return ReviewOutcome.NotApprover(live.first)
        if (live != null) {
            val (target, old, oldDoc) = live
            val files = linkedMapOf(path to text, target to revoked(old.text, oldDoc, path))
            val guards = linkedMapOf<String, String?>(path to expected, target to old.revision)
            val outcome = when (val w = engine.writeGuarded(files, guards, author, "memory review: approve $path (supersedes $target)")) {
                is GuardedWrite.Applied -> WriteOutcome.Success(path, w.revisions[path]!!, w.commit)
                // Only the old version moved, not the note under review: re-read it once rather than
                // answering with a conflict on a path the reviewer never sent.
                is GuardedWrite.Stale -> if (w.path == target && !retried) {
                    return apply(engine, path, action, expectedRevision, author, reason, separateReviewer, retried = true, until = until, mayReview = mayReview)
                } else {
                    WriteOutcome.Conflict(w.path, w.expected, w.current, engine.read(w.path)?.text)
                }
                is GuardedWrite.Blocked -> WriteOutcome.Blocked(w.path, w.findings)
            }
            return ReviewOutcome.Written(outcome, status)
        }
        return ReviewOutcome.Written(engine.write(path, text, expected, author), status)
    }

    private fun supersedesOf(doc: ParsedDoc): String? =
        Relations.targets(doc.frontmatter["supersedes"]).firstOrNull()

    /**
     * The note [named] (the approved note's `supersedes`) when approving [path] should retire it:
     * a live, reviewed memory of the approved note's [type]. Null — approval then only activates [path] — when
     * the target is missing, is [path] itself, has another type, is already retired (revoked or superseded_by),
     * or is still `provisional`: a version no person approved is never retired by another version's approval.
     */
    private suspend fun liveProcedure(
        engine: SvodEngine, path: String, named: String?, type: String?,
    ): Triple<String, FileContent, ParsedDoc>? {
        if (named == null || type == null) return null
        val target = LinkResolver(engine.list().toSet()).resolvePath(named)
        if (target == null || target == path) return null
        val file = engine.read(target) ?: return null
        val d = MarkdownChunker.parse(file.text)
        if (d.type != type) return null
        if (d.status == "revoked" || d.status == "provisional" || d.supersededBy != null) return null
        return Triple(target, file, d)
    }

    /** [oldText] with status=revoked + superseded_by=[newPath]; other frontmatter lines and the body kept as written. */
    private fun revoked(oldText: String, oldDoc: ParsedDoc, newPath: String): String {
        val set = linkedMapOf("status" to "revoked", "superseded_by" to newPath)
        return patchFrontmatter(oldText, set, emptySet())
            ?: (frontmatterFences(LinkedHashMap<String, Any?>(MarkdownChunker.frontmatterForRewrite(oldText)).apply { putAll(set) }) + oldDoc.body.trimStart('\n'))
    }

    /**
     * The confirmed rule book: default-visible notes of [types] as one line each, sorted by type then
     * title. An index for a session start, not the notes themselves — the model reads one on demand.
     *
     * With [project] the rules about it (named in subject, tags or title) come first, then those whose
     * text mentions it, then the rest, each group newest first, so a cut-off list keeps what the session needs.
     */
    suspend fun rulebook(engine: SvodEngine, index: IndexService, types: List<String>, limit: Int, project: String? = null): Rulebook {
        val name = project?.let(::words)?.takeIf { it.isNotBlank() }
        val created = HashMap<String, Long>()
        val relevance = HashMap<String, Int>()
        val now = System.currentTimeMillis() / 1000
        val cache = NoteCache(engine)
        val items = ArrayList<RulebookItem>()
        for (type in types.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()) {
            for (path in index.enumerate(SearchFilters(type = type), SCAN_CAP)) {
                if (path.startsWith("messy/")) continue
                val (_, doc) = cache.get(path) ?: continue
                if (doc.private || doc.type != type || !recallVisible(doc, now)) continue
                val lines = proseLines(MarkdownChunker.stripPrivateSpans(doc.body))
                val title = titleOf(path, doc, lines)
                // The first line usually IS the title of a memory note; repeating it as the summary says nothing.
                val summary = lines.filterNot { HEADING.matches(it) }.map(::plain)
                    .firstOrNull { it != title }
                    .orEmpty().takeWhole(SUMMARY_CHARS)
                items += RulebookItem(path, title, type, subjectOf(doc), summary)
                if (name != null) {
                    created[path] = doc.created ?: 0L
                    relevance[path] = projectRelevance(path, doc, name)
                }
            }
        }
        items.sortWith(
            if (name == null) compareBy<RulebookItem> { it.type }.thenBy { it.title.lowercase() }.thenBy { it.path }
            else compareByDescending<RulebookItem> { relevance[it.path] }.thenByDescending { created[it.path] }.thenBy { it.path },
        )
        return Rulebook(items.take(limit.coerceIn(0, RULEBOOK_MAX_LIMIT)), items.size, queue(cache, index).size)
    }

    /**
     * How much the note is about [project]: 2 when its subject, title or a tag names it as whole words, 1 when
     * a prose line mentions it, else 0. A blank project matches nothing.
     */
    internal fun projectRelevance(path: String, doc: ParsedDoc, project: String): Int {
        // A macOS folder name can hold its accents as separate characters, which [words] would split at.
        val name = words(java.text.Normalizer.normalize(project, java.text.Normalizer.Form.NFC))
        if (name.isEmpty()) return 0
        val lines = proseLines(MarkdownChunker.stripPrivateSpans(doc.body))
        val about = listOfNotNull(subjectOf(doc), titleOf(path, doc, lines)) + doc.tags
        return when {
            about.any { name in words(it) } -> 2
            lines.any { name in words(it) } -> 1
            else -> 0
        }
    }

    /** Lower-case words of [s] with single spaces and one at each end, so a name matches whole words only. */
    private fun words(s: String): String =
        s.lowercase().replace(NON_WORD, " ").trim().let { if (it.isEmpty()) "" else " $it " }

    internal fun awaitsReview(path: String, doc: ParsedDoc, now: Long): Boolean =
        !path.startsWith(SESSIONS_PREFIX) && !doc.private &&
            (doc.status == "provisional" || doc.needsReview) &&
            doc.status != "revoked" && doc.supersededBy == null && !expired(doc, now)

    internal fun recallVisible(doc: ParsedDoc, now: Long): Boolean =
        doc.status != "provisional" && doc.status != "revoked" && doc.supersededBy == null && !expired(doc, now)

    private fun expired(doc: ParsedDoc, now: Long): Boolean = doc.expiresAt != null && doc.expiresAt <= now

    private fun itemOf(path: String, revision: String, doc: ParsedDoc, resolver: LinkResolver): ReviewItem {
        val masked = MarkdownChunker.stripPrivateSpans(doc.body)
        return ReviewItem(
            path = path,
            title = titleOf(path, doc, proseLines(masked)),
            excerpt = excerptOf(masked),
            type = doc.type,
            status = doc.status,
            subject = subjectOf(doc),
            confidence = when (val c = doc.frontmatter["confidence"]) {
                is Number -> c.toDouble()
                is String -> c.trim().toDoubleOrNull()
                else -> null
            },
            source = stringOf(doc, "source"),
            created = doc.created?.let { java.time.Instant.ofEpochSecond(it).toString() },
            contradicts = relatedOf(doc, "contradicts", resolver::resolveRelation),
            supersedes = relatedOf(doc, "supersedes", resolver::resolvePath),
            needsReview = doc.needsReview,
            revision = revision,
            reviewCauses = ReviewCauses.parse(doc.frontmatter[ReviewCauses.KEY]),
        )
    }

    /** The note [key] names, as the path clients open, or `[a.md, b.md]` for several; a missing one as written. */
    private fun relatedOf(doc: ParsedDoc, key: String, resolve: (String) -> String?): String? {
        val targets = Relations.targets(doc.frontmatter[key]).map { resolve(it) ?: it }
        return targets.singleOrNull() ?: targets.takeIf { it.isNotEmpty() }?.toString()
    }

    private fun excerptOf(masked: String): String = masked.replace(WHITESPACE, " ").trim().takeWhole(EXCERPT_CHARS)

    private fun maskedStringOf(doc: ParsedDoc, key: String): String? =
        stringOf(doc, key)?.let(MarkdownChunker::stripPrivateSpans)?.trim()?.takeIf { it.isNotEmpty() }

    /** `reviewed_at` as written; a hand-written unquoted timestamp loads as a Date. */
    private fun reviewedAt(doc: ParsedDoc): String? = when (val v = doc.frontmatter["reviewed_at"]) {
        null -> null
        is java.util.Date -> v.toInstant().toString()
        else -> v.toString()
    }

    /**
     * Frontmatter title, else the body's first line — its text when it is a heading, without bold
     * markers otherwise — else the file name. Only the FIRST line can be a heading title: a heading
     * further down names a section, not the note.
     */
    internal fun titleOf(
        path: String, doc: ParsedDoc, lines: List<String> = proseLines(MarkdownChunker.stripPrivateSpans(doc.body)),
    ): String {
        doc.title?.let(MarkdownChunker::stripPrivateSpans)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val first = lines.firstOrNull() ?: return path.substringAfterLast('/').removeSuffix(".md")
        HEADING.find(first)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        return plain(first).takeWhole(TITLE_CHARS)
    }

    internal fun subjectOf(doc: ParsedDoc): String? =
        doc.frontmatter["subject"]?.toString()?.let(MarkdownChunker::stripPrivateSpans)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Trimmed non-empty lines outside fenced code blocks. A `# comment` in a shell sample is not a
     * heading: on the live vault it became the title of a deploy policy.
     */
    private fun proseLines(body: String): List<String> {
        val out = ArrayList<String>()
        var fence: String? = null
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            val marker = FENCE.find(line)?.groupValues?.get(1)
            if (fence == null) {
                if (marker != null) fence = marker else if (line.isNotEmpty()) out += line
            } else if (marker != null && marker[0] == fence[0] && marker.length >= fence.length && line == marker) {
                fence = null
            }
        }
        return out
    }

    private fun plain(line: String): String = BOLD_LINE.matchEntire(line)?.groupValues?.get(2)?.trim() ?: line

    private fun stringOf(doc: ParsedDoc, key: String): String? =
        doc.frontmatter[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * A person approved or declined the note [raw] and has not reopened it: what `memory.protectReviewed` guards.
     * Frontmatter that is not valid YAML parses as empty; a `reviewed_at` line in it still counts, so a broken
     * header (a hand edit, or a link in it rewritten by a move) does not lift the protection.
     */
    fun isReviewed(raw: String): Boolean {
        val doc = MarkdownChunker.parse(raw)
        if (doc.frontmatter.isNotEmpty()) return doc.frontmatter["reviewed_at"] != null && doc.status != "provisional"
        val block = FRONTMATTER_BLOCK.find(raw)?.groupValues?.get(1) ?: return false
        return block.lineSequence().any { TOP_LEVEL_KEY.find(it)?.groupValues?.get(1) == "reviewed_at" }
    }

    /**
     * A person declined [doc]: revoked, reviewed, and not replaced by another note. A reviewed note that was later
     * revoked by hand matches too; the frontmatter does not tell the two apart.
     */
    fun isDeclined(doc: ParsedDoc): Boolean =
        doc.status == "revoked" && doc.frontmatter["reviewed_at"] != null && doc.supersededBy == null

    const val REASON_MAX_CHARS = 500

    private val REASON_GAP = Regex("[\\p{Cc}\\s\\u2028\\u2029]+")

    private val REASON_LINK = Regex("\\[{2,}([^\\[\\]]+)]{2,}")

    private val REASON_PRIVATE_TAG = Regex("<(/?private)>", RegexOption.IGNORE_CASE)

    /**
     * A reviewer's reason as one line; null when there is nothing left. `[[x]]` becomes `[x]`: a move rewrites
     * wikilinks in the raw note, and a new name with an apostrophe would end the quoted YAML value, so the
     * frontmatter would stop parsing and a declined memory would lose its `status: revoked`.
     * `<private>` becomes `[private]`: recall strips private spans from the raw note, and an opening tag left
     * unclosed in the frontmatter would hide the whole body of an approved memory.
     */
    fun normalizeReason(raw: String?): String? =
        raw?.replace(REASON_GAP, " ")
            ?.replace(REASON_PRIVATE_TAG) { "[${it.groupValues[1]}]" }
            ?.replace(REASON_LINK) { "[${it.groupValues[1]}]" }
            ?.trim()?.takeIf { it.isNotEmpty() }

    data class ReviewNote(val reason: String, val by: String?, val at: String)

    /**
     * The reason of the latest review of the note [raw]; null without `review_reason` and `reviewed_at`, and for a
     * superseded note, whose stored reason explained an approval that no longer holds.
     */
    fun reviewNote(raw: String): ReviewNote? {
        val doc = MarkdownChunker.parse(raw)
        if (doc.supersededBy != null) return null
        val reason = stringOf(doc, "review_reason") ?: return null
        val at = reviewedAt(doc) ?: return null
        return ReviewNote(reason, stringOf(doc, "reviewed_by"), at)
    }
}
