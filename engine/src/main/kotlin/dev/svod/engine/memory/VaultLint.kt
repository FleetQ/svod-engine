package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.ChangeEntry
import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.graph.LinkGraph
import dev.svod.engine.graph.LinkResolver
import dev.svod.engine.graph.Relations
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc
import java.time.Instant

/**
 * `svod-engine lint`: a read-only health report of the default vault. It finds notes past `expires_at` (and rules near it,
 * warn), `contradicts` links whose target is missing or both active, stale approved notes, notes awaiting review
 * longer than `reviewDays`, broken `[[wikilinks]]`, duplicate active notes, `scanSecrets` (CLI only) leaked secrets,
 * `codeRoot` (`--code-root`) missing repo-relative files (`codeHistory`: or committed over a day after the note, warn)
 * and `orphans` notes (warn), `requireApproved` (CLI only) notes under a folder that no person's approval covers, and
 * `unrecalled` (CLI only, warn) old typed memories `context_pack` did not deliver. `GET /api/v1/lint` omits secrets.
 * Writes nothing; findings hold paths, link targets, dates, rule ids, never note text. Skips messy/, dot-folders.
 */
object VaultLint {

    enum class Kind { EXPIRED, EXPIRING_SOON, DANGLING_CONTRADICTS, UNRESOLVED_CONTRADICTION, STALE, PENDING_REVIEW, BROKEN_LINK, DUPLICATE, MISSING_CODE_REF, CHANGED_CODE_REF, SECRET, ORPHAN, UNAPPROVED, UNRECALLED }

    data class Finding(val kind: Kind, val path: String, val detail: String)

    /** Asks for [Kind.UNRECALLED]: [delivered] are the paths `context_pack` delivered in the last [days] days. */
    class Unrecalled(val days: Int, val delivered: Set<String>)

    private const val DAY_SECONDS = 86_400L

    /** Findings sorted by kind, then path, then detail. */
    suspend fun run(
        engine: SvodEngine,
        staleDays: Int,
        nowEpoch: Long = System.currentTimeMillis() / 1000,
        reviewDays: Int = DEFAULT_REVIEW_DAYS,
        codeRoot: java.nio.file.Path? = null, scanSecrets: Boolean = false, orphans: Boolean = false,
        codeHistory: CodeHistory? = null,
        requireApproved: String? = null, agentEmails: Set<String> = emptySet(),
        unrecalled: Unrecalled? = null,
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

        // Rules that recall and export-rules serve today and will hide soon; private ones are never served.
        for ((path, doc) in docs) {
            if (doc.type !in RulesExport.RULE_TYPES || doc.private || !active(doc, nowEpoch)) continue
            val at = doc.expiresAt ?: continue
            if (at <= nowEpoch + EXPIRING_SOON_DAYS * DAY_SECONDS) {
                out += Finding(Kind.EXPIRING_SOON, path, "expires ${Instant.ofEpochSecond(at)}")
            }
        }

        val resolver = LinkResolver(all.keys)
        for ((path, doc) in docs) {
            for (raw in contradictsTargets(doc)) {
                // A target under messy/ exists (it is not missing), it is just not linted.
                val target = resolver.resolveRelation(raw)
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
        val graph = LinkGraph.build(linkText)
        for ((source, target) in graph.unresolvedEdges()) {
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

        // Opt-in drift check: active, non-private notes naming a repo-relative file (inline code, private spans
        // dropped) that is not under the code root, or (codeHistory) was committed over a day after the note. Only the
        // note path, the named path and dates are reported.
        if (codeRoot != null) {
            val root = codeRoot.toAbsolutePath().normalize()
            val exists = HashMap<String, Boolean>()
            for ((path, doc) in docs) {
                if (doc.private || !active(doc, nowEpoch)) continue
                var noteEpoch: Long? = null
                var noteRead = false
                for (ref in codeRefs(MarkdownChunker.stripPrivateSpans(doc.body))) {
                    val found = exists.getOrPut(ref) {
                        val target = runCatching { root.resolve(ref).normalize() }.getOrNull()
                        target != null && target.startsWith(root) && java.nio.file.Files.exists(target)
                    }
                    if (!found) {
                        out += Finding(Kind.MISSING_CODE_REF, path, "$ref (missing)")
                    } else if (codeHistory != null && java.nio.file.Files.isRegularFile(root.resolve(ref))) { // not a dir like docs/v1.2
                        if (!noteRead) {
                            noteEpoch = engine.history(path, 1).firstOrNull()?.epochSeconds
                            noteRead = true
                        }
                        val noted = noteEpoch ?: continue
                        val changed = codeHistory.lastChangedEpoch(ref) ?: continue
                        if (changed > noted + DAY_SECONDS) {
                            out += Finding(
                                Kind.CHANGED_CODE_REF, path,
                                "$ref (changed ${utcDate(changed)}, note last changed ${utcDate(noted)})",
                            )
                        }
                    }
                }
            }
        }

        // CLI only (scanSecrets): leaked secrets in the raw text, frontmatter and private spans included so lines match
        // the file, whatever the status: a revoked or private note still holds the key in the tree and git history.
        if (scanSecrets) for ((path, raw) in notes) {
            for (f in SCANNER.scan(raw)) out += Finding(Kind.SECRET, path, "${f.rule} on line ${f.line}")
        }

        // Opt-in: active, non-private, non-digest notes with no incoming link from another note outside messy/
        // (private notes and private spans link nothing, see linkText; a digest index.md does count).
        if (orphans) {
            for ((path, doc) in docs) {
                if (doc.private || !active(doc, nowEpoch) || isDigest(doc)) continue
                val incoming = graph.backlinks(path).filter { it != path && !it.startsWith("messy/") }
                if (incoming.isEmpty()) out += Finding(Kind.ORPHAN, path, "no incoming links")
            }
        }

        // Opt-in: every active, non-private note under the folder, whatever its type, needs a person's approval of its
        // current text. An agent can type the digest marker, so only a digest the engine itself last wrote is skipped.
        if (requireApproved != null) {
            val required = docs.filter { (path, doc) ->
                path.startsWith("$requireApproved/") && !doc.private && active(doc, nowEpoch) &&
                    !(isDigest(doc) && engine.history(path, 1).firstOrNull()?.authorEmail == Author.SYSTEM.email)
            }
            val commits = commitsByPath(engine, required.filterValues { it.frontmatter["reviewed_at"] != null }.keys)
            for ((path, doc) in required) {
                unapprovedReason(engine, path, doc, commits[path].orEmpty(), agentEmails, nowEpoch)
                    ?.let { out += Finding(Kind.UNAPPROVED, path, it) }
            }
        }

        // Opt-in: active, non-private typed memories with no commit and no recorded delivery in the last days.
        if (unrecalled != null) {
            for ((path, doc) in docs) {
                if (doc.type !in MemoryExtractor.TYPES || doc.private || !active(doc, nowEpoch)) continue
                if (path in unrecalled.delivered) continue
                val epoch = engine.history(path, 1).firstOrNull()?.epochSeconds ?: continue
                if (nowEpoch - epoch > unrecalled.days.toLong() * DAY_SECONDS) {
                    out += Finding(Kind.UNRECALLED, path, "not delivered by context_pack in the last ${unrecalled.days} days")
                }
            }
        }

        return out.distinct().sortedWith(compareBy<Finding>({ it.kind }, { it.path }, { it.detail }))
    }

    /**
     * Every commit that changed each of [paths], oldest first, from one walk of the whole history. Not history() or
     * contributors(): git log leaves out one side of a merge when the note is the same on both, which would hide a
     * decline undone on another machine. history() also splits git output on bytes a path may hold, so a crafted path
     * in a commit message could drop the Svod-Agent trailer or add a made-up entry.
     */
    private suspend fun commitsByPath(engine: SvodEngine, paths: Set<String>): Map<String, List<ChangeEntry>> {
        if (paths.isEmpty()) return emptyMap()
        val out = HashMap<String, MutableList<ChangeEntry>>()
        for (c in engine.undoWindow("1970-01-01").commits) {
            for (p in c.paths.flatMap { listOfNotNull(it.path, it.oldPath) }.toSet()) {
                if (p in paths) out.getOrPut(p) { ArrayList() } += c
            }
        }
        return out
    }

    /** Why git history does not show a person approving [doc]'s current text; null when it does. No names or text. */
    private suspend fun unapprovedReason(
        engine: SvodEngine, path: String, doc: ParsedDoc, touching: List<ChangeEntry>, agentEmails: Set<String>, now: Long,
    ): String? {
        val reviewedAt = doc.frontmatter["reviewed_at"] ?: return "no approval record"
        val untraceable = "approval cannot be traced (note moved or created with it)"
        fun approvedNow(v: ParsedDoc?) = v != null && active(v, now) && v.frontmatter["reviewed_at"] == reviewedAt
        val commits = touching.associateBy { it.commit }
        // Oldest first; a commit that removed the note has no version.
        val versions = touching.map { c ->
            c.commit to engine.getRevision(path, c.commit)?.let { MarkdownChunker.parse(it.text) }
        }
        val since = versions.dropWhile { it.second?.frontmatter?.get("reviewed_at") != reviewedAt }
        val (approval, approved) = since.firstOrNull() ?: return untraceable
        if (!byPerson(commits[approval], agentEmails)) return "approval was not made by a person"
        if (approved?.status != "active") return "the last review did not approve it"
        if (engine.getRevision(path, "$approval^") == null) return untraceable
        // A later decline, reopen, revoke, supersede, removal, expiry or newer review ends this approval, so the commit
        // that last made the note active with this reviewed_at must be a person's as well. Each commit is compared with
        // its own parents (both, for a merge), not with the commit before it in time, which can be on another machine.
        val restored = since.lastOrNull { (commit, v) ->
            approvedNow(v) && (1..2).none { n ->
                approvedNow(engine.getRevision(path, "$commit^$n")?.let { MarkdownChunker.parse(it.text) })
            }
        }?.first
        if (!byPerson(commits[restored], agentEmails)) return "approval had ended and was restored, not by a person"
        // A person must have written the text and made it active under this approval: text a person wrote while the note
        // was revoked, or under a review that declined it, is not approved.
        // The oldest commit with the current body. When a person's commit changed only link targets in it, as moving
        // another note does (here or in another vault, where the commit reads like any write), that person need not
        // have read the text, so the search goes on with the body before it. The approval itself always counts.
        suspend fun source(accept: (ParsedDoc?) -> Boolean): String? {
            var body = doc.body
            var candidates = since
            while (true) {
                val i = candidates.indexOfFirst { (_, v) -> v?.body == body && accept(v) }
                val commit = candidates.getOrNull(i)?.first ?: return null
                if (commit == approval || !byPerson(commits[commit], agentEmails)) return commit
                val before = engine.getRevision(path, "$commit^")?.let { MarkdownChunker.parse(it.text).body }
                if (before == null || before == body || !onlyLinkTargetsDiffer(before, body)) return commit
                body = before
                candidates = candidates.take(i)
            }
        }
        val live = source(::approvedNow)
        if (!byPerson(commits[source { true }], agentEmails) || !byPerson(commits[live], agentEmails)) {
            return "text changed after approval, not by a person"
        }
        // The text came in with a move onto this path, so who wrote it is not in this path's history.
        if (engine.getRevision(path, "$live^") == null) return untraceable
        return null
    }

    /**
     * Whether git shows that a person wrote the body [path] has at [last], its latest commit. Every commit that brought
     * this body to the path must be a person's, whatever their order, so restoring or reverting to an agent's text does
     * not make it a person's. Two kinds of commit do not show who wrote it: a move onto the path, and one that changed
     * only link targets, as moving a linked note does under the mover's name; there the body before it must pass too.
     */
    internal suspend fun bodyByPerson(engine: SvodEngine, path: String, last: CommitInfo, agentEmails: Set<String>): Boolean {
        if (!byPerson(last.agent, last.authorEmail, agentEmails)) return false
        suspend fun body(revision: String) = engine.getRevision(path, revision)?.let { MarkdownChunker.parse(it.text).body }
        val commits = engine.introductions(path).map { it to body(it.commit) }
        val pending = ArrayDeque(listOf(body(last.commit) ?: return false))
        val seen = pending.toMutableSet()
        while (pending.isNotEmpty()) {
            val wanted = pending.removeFirst()
            var traced = false
            for ((commit, _) in commits.filter { it.second == wanted }) {
                val before = (1..2).mapNotNull { body("${commit.commit}^$it") }
                if (wanted in before) continue
                if (!byPerson(commit, agentEmails)) return false
                if (commit.paths.any { it.path == path && it.oldPath != null }) continue
                val relinked = before.filter { onlyLinkTargetsDiffer(it, wanted) }
                pending += relinked.filter { seen.add(it) }
                traced = true
            }
            if (!traced) return false
        }
        return true
    }

    private val LINK_TARGET = Regex("""\[\[([^\[\]#|]+)[^\[\]]*]]""")

    /**
     * Whether [after] is [before] with other wikilink targets: the text between the targets, `#heading` and `|alias`
     * included, is all there in order. The links of [after] are not parsed, because a new note name may hold `#`, `|`,
     * `[` or `]`; so an edit that reads like such a name counts as a link change too, the side that reports more.
     */
    private fun onlyLinkTargetsDiffer(before: String, after: String): Boolean {
        val between = ArrayList<String>()
        var end = 0
        for (m in LINK_TARGET.findAll(before)) {
            val target = m.groups[1]!!.range
            between += before.substring(end, target.first)
            end = target.last + 1
        }
        val tail = before.substring(end)
        if (between.isEmpty()) return before == after
        if (!after.startsWith(between.first())) return false
        var at = between.first().length
        for (text in between.drop(1)) {
            val i = after.indexOf(text, at)
            if (i < 0) return false
            at = i + text.length
        }
        return after.length - tail.length >= at && after.endsWith(tail)
    }

    /** No `Svod-Agent` trailer and an author email that is neither an agent's nor the engine's own. */
    private fun byPerson(c: ChangeEntry?, agentEmails: Set<String>): Boolean =
        c != null && byPerson(c.agent, c.authorEmail, agentEmails)

    internal fun byPerson(agent: String?, authorEmail: String, agentEmails: Set<String>): Boolean {
        if (agent != null) return false
        val email = authorEmail.trim().lowercase()
        return email != Author.SYSTEM.email && !email.endsWith("@agents.svod.local") && !email.endsWith("@svod.localhost") &&
            agentEmails.none { it.trim().equals(email, ignoreCase = true) }
    }

    private fun utcDate(epoch: Long): String =
        Instant.ofEpochSecond(epoch).atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString()

    /** The `contradicts` targets: one note, or a YAML list of notes, as a path or a `[[link]]`. */
    internal fun contradictsTargets(doc: ParsedDoc): List<String> = Relations.targets(doc.frontmatter["contradicts"])

    private fun isDigest(doc: ParsedDoc): Boolean =
        doc.frontmatter["generated"]?.toString()?.trim() == FolderDigest.MARKER.substringAfter(':').trim()

    /** Same rule as recall visibility: not provisional or revoked, not superseded, not expired. */
    private fun active(doc: ParsedDoc, now: Long): Boolean =
        doc.status != "provisional" && doc.status != "revoked" && doc.supersededBy == null &&
            !(doc.expiresAt != null && doc.expiresAt <= now)

    /**
     * The Memory review queue's rule (provisional or needs-review, not revoked, superseded, expired or private);
     * unlike the queue, lint never sees `messy/` drafts.
     */
    internal fun awaitsReview(doc: ParsedDoc, now: Long): Boolean =
        (doc.status == "provisional" || doc.needsReview) && doc.status != "revoked" && doc.supersededBy == null &&
            !(doc.expiresAt != null && doc.expiresAt <= now) && !doc.private

    /** The check name a finding carries in the CLI and App API reports. */
    fun label(kind: Kind): String = when (kind) {
        Kind.EXPIRED -> "expired"
        Kind.EXPIRING_SOON -> "expiring-soon"
        Kind.DANGLING_CONTRADICTS -> "dangling-contradicts"
        Kind.UNRESOLVED_CONTRADICTION -> "contradiction"
        Kind.STALE -> "stale"
        Kind.PENDING_REVIEW -> "pending-review"
        Kind.BROKEN_LINK -> "broken-link"
        Kind.DUPLICATE -> "duplicate"
        Kind.MISSING_CODE_REF -> "missing-code-ref"
        Kind.CHANGED_CODE_REF -> "changed-code-ref"
        Kind.SECRET -> "secret"
        Kind.ORPHAN -> "orphan"
        Kind.UNAPPROVED -> "unapproved"
        Kind.UNRECALLED -> "unrecalled"
    }

    /** `warn` findings alone do not fail a lint run; every other kind is `fail`. */
    fun level(kind: Kind): String =
        if (kind == Kind.ORPHAN || kind == Kind.CHANGED_CODE_REF || kind == Kind.EXPIRING_SOON || kind == Kind.UNRECALLED) {
            "warn"
        } else {
            "fail"
        }

    /** One-line fix per kind; exhaustive, so a new kind cannot be left without one. */
    fun fix(kind: Kind): String = when (kind) {
        Kind.EXPIRED -> "renew expires_at or delete the note"
        Kind.EXPIRING_SOON -> "renew expires_at, or let the note lapse on purpose"
        Kind.DANGLING_CONTRADICTS -> "fix or remove the contradicts link"
        Kind.UNRESOLVED_CONTRADICTION -> "resolve the contradiction and supersede one note"
        Kind.STALE -> "review the note and re-approve it or archive it"
        Kind.PENDING_REVIEW -> "approve or decline it in Memory review"
        Kind.BROKEN_LINK -> "create the target note or fix the wikilink"
        Kind.DUPLICATE -> "keep one note and supersede or delete the other copies"
        Kind.MISSING_CODE_REF -> "update or retire the note: the file it names is gone from the code root"
        Kind.CHANGED_CODE_REF -> "check the note against the current file, then update it (any commit to the note clears this) or retire it"
        Kind.SECRET -> "rotate the credential, then remove it from the note; it stays in git history"
        Kind.ORPHAN -> "link the note from a related note or a folder index, or archive it"
        Kind.UNAPPROVED -> "approve it (again) in Memory review as a person, or revoke it"
        Kind.UNRECALLED -> "check that agents can find it (type, title, subject), or retire it if nobody needs it"
    }

    /** How many days ahead [Kind.EXPIRING_SOON] looks. */
    const val EXPIRING_SOON_DAYS = 14

    /** Days a note may wait for review before [Kind.PENDING_REVIEW] reports it (`--review-days`). */
    const val DEFAULT_REVIEW_DAYS = 7

    /**
     * Repo-relative file paths named in single-backtick inline code outside ``` and ~~~ fenced blocks, with a
     * `:line`, `:from-to`, `:line:col` or `#Lline(-Lline)` suffix dropped. A path needs a `/` and a file extension;
     * URLs, absolute, `~` and `..` paths, whitespace, `:` (`C:/x`, `git@host:org/repo.git`) and glob or template
     * characters are not paths.
     */
    internal fun codeRefs(body: String): Set<String> {
        val out = LinkedHashSet<String>()
        var fence: String? = null
        for (line in body.lines()) {
            val t = line.trim()
            val openFence = fence
            if (openFence != null) {
                if (t.length >= openFence.length && t.all { it == openFence[0] }) fence = null
                continue
            }
            val open = FENCE_OPEN.find(t)
            // A backtick fence's info string cannot hold a backtick, so "```x``` text" is inline code, not a fence.
            if (open != null && !(open.value[0] == '`' && '`' in t.substring(open.value.length))) {
                fence = open.value
                continue
            }
            for (m in INLINE_CODE.findAll(line)) {
                val ref = m.groupValues[1].trim().replace(LINE_SUFFIX, "")
                if (isCodePath(ref)) out += ref
            }
        }
        return out
    }

    private fun isCodePath(s: String): Boolean {
        if (s.isEmpty() || s.any { it.isWhitespace() || it in "*?{}<>\$|:" }) return false
        if (s.startsWith("/") || s.startsWith("~") || '/' !in s) return false
        val segments = s.split('/')
        return segments.none { it == ".." } && FILE_NAME.matches(segments.last())
    }

    private val FENCE_OPEN = Regex("^(`{3,}|~{3,})")
    private val INLINE_CODE = Regex("`([^`]+)`")
    private val LINE_SUFFIX = Regex("""(:\d+([-:]\d+)?|#L\d+(-L\d+)?)$""")
    private val FILE_NAME = Regex(""".+\.[A-Za-z0-9]+""")

    /** Always on: lint reports keys already in the vault whatever the `secretScanning` write setting is. */
    private val SCANNER = dev.svod.engine.security.SecretScanner(true)
}
