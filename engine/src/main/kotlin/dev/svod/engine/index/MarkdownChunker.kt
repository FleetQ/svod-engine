package dev.svod.engine.index

import dev.svod.engine.core.sliceWhole
import org.yaml.snakeyaml.Yaml
import java.security.MessageDigest

internal fun sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Frontmatter + body extracted from a markdown file. */
data class ParsedDoc(
    val frontmatter: Map<String, Any?>,
    val tags: List<String>,
    val title: String?,
    /** epoch seconds from frontmatter created/date, or null. */
    val created: Long?,
    /** epoch seconds from frontmatter modified/updated, or null. */
    val modified: Long?,
    /** Memory typing/lifecycle (frontmatter): type, status, superseded_by id/path, expires_at epoch. */
    val type: String?,
    val status: String?,
    val supersededBy: String?,
    val expiresAt: Long?,
    /** `needs-review: true` — classification could not settle this memory, or the self-containment check flagged it; a person has to look at it. */
    val needsReview: Boolean,
    /** `private: true` frontmatter — the whole note is kept out of the index (FTS + embeddings). */
    val private: Boolean,
    /** RAW body, private spans intact — used for re-serialization/dedup, NOT for indexing. */
    val body: String,
    /** Index-facing chunks, with `<private>…</private>` spans stripped. Empty when [private]. */
    val chunks: List<Chunk>,
    /** Repo-relative paths from frontmatter `files` (a list or one string), normalized; invalid entries skipped. */
    val files: List<String> = emptyList(),
)

/** One indexable section of a document, at heading granularity. */
data class Chunk(
    val ordinal: Int,
    val heading: String,
    val text: String,
) {
    /** Stable hash of the embedding-relevant text; identical text ⇒ embedding reuse. */
    val contentHash: String = sha256Hex("$heading\n$text")
}

/**
 * Splits a markdown document into heading-level chunks and parses YAML frontmatter.
 *
 * Chunking: content before the first heading is the "preamble" chunk; each ATX heading
 * (`#`..`######`) starts a new chunk that runs until the next heading. This gives
 * section/article granularity that survives edits elsewhere in the file (so unchanged
 * sections keep their hash and skip re-embedding).
 */
object MarkdownChunker {

    private val PRIVATE_LINE =
        Regex("""^[ \t]*["']?(?i:private)["']?[ \t]*:[ \t]*["']?(?i:true|yes|1|on)["']?[ \t]*(?:#.*)?$""", RegexOption.MULTILINE)
    private val FRONTMATTER = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")

    /**
     * `<private>…</private>` spans excluded from the index (leak guard); the committed bytes keep them.
     * An opening tag with no closing tag hides everything to the end of the text. Requiring the closing
     * tag failed open: a typo or a half-finished edit put the whole "private" tail into the index,
     * `context_pack`, graph summary prompts and `grep`.
     */
    private val PRIVATE_SPAN = Regex("<private>(?:.*?</private>|.*)", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    /**
     * Whether [text] holds an opening tag, found without running [PRIVATE_SPAN]. Kotlin compiles
     * IGNORE_CASE with UNICODE_CASE, so the regex lowercases every character it scans, and most notes
     * have no tag at all: on the live `personal` vault (46 M chars) 59 of 95 JFR samples of an MCP
     * `grep` call were in that scan, and 3 of 6 calls ran out of their 2 s budget. `regionMatches`
     * with ignoreCase accepts exactly the characters the regex does at each tag position (ASCII case
     * variants, plus `İ` and `ı` for `i`; checked for every code point), so a text it rejects has no span.
     */
    internal fun hasPrivateTag(text: String): Boolean {
        var i = text.indexOf('<')
        while (i >= 0) {
            if (text.regionMatches(i, "<private>", 0, 9, ignoreCase = true)) return true
            i = text.indexOf('<', i + 1)
        }
        return false
    }

    /** Remove `<private>…</private>` spans from [text]. Used before chunking AND by context_pack. */
    fun stripPrivateSpans(text: String): String = if (hasPrivateTag(text)) PRIVATE_SPAN.replace(text, "") else text

    /**
     * Blank out `<private>…</private>` spans but keep their line breaks, so a line number computed on
     * the result is the line in the raw file — MCP `grep` reports them to agents that may then `edit`.
     */
    fun maskPrivateSpans(text: String): String =
        if (hasPrivateTag(text)) PRIVATE_SPAN.replace(text) { m -> "\n".repeat(m.value.count { it == '\n' }) } else text

    /** `private: true` in [raw]'s frontmatter, without chunking the body the way [parse] does. */
    fun isPrivateNote(raw: String): Boolean = splitFrontmatter(raw).first?.let { isPrivate(it, parseYaml(it)) } ?: false

    /** [raw]'s frontmatter alone, empty when absent or unreadable, without chunking the body the way [parse] does. */
    fun frontmatterOf(raw: String): Map<String, Any?> = splitFrontmatter(raw).first?.let { parseYaml(it) } ?: emptyMap()

    /** A private note whose frontmatter is unreadable: a new block written above it must repeat `private: true`. */
    fun isPrivateByLineOnly(raw: String): Boolean =
        splitFrontmatter(raw).first?.let { parseYaml(it) == null && PRIVATE_LINE.containsMatchIn(it) } ?: false

    /**
     * One typo anywhere in the block makes the whole YAML unreadable, so then a `private: true` line
     * decides: a note its author marked private must not become searchable because of the typo.
     * The key counts in any letter case, for the same reason.
     */
    private fun isPrivate(fmText: String, fm: Map<String, Any?>?): Boolean =
        if (fm == null) PRIVATE_LINE.containsMatchIn(fmText)
        // Map<*, *>: a YAML key can be a number or null, and a typed read of it throws.
        else (fm as Map<*, *>).any { it.key.toString().equals("private", ignoreCase = true) && isTrue(it.value) }

    private fun isTrue(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is String -> v.trim().lowercase() in setOf("true", "yes", "1", "on")
        else -> false
    }

    /**
     * Max characters of body text per chunk. A long section (or heading-less note) is split into
     * several chunks so no single chunk overruns an embedder's context window — Ollama bge-m3 defaults
     * to num_ctx=2048 and returns HTTP 400 on a longer input, and e5-small caps at 512 tokens. ~2000
     * chars stays comfortably under ~1024 tokens even for multibyte/Cyrillic text (which tokenizes to
     * more tokens per char). Combined with the embedder's own truncate safety net, an oversized chunk
     * can no longer abort an embedding pass.
     */
    private const val MAX_CHUNK_CHARS = 2000

    fun parse(raw: String): ParsedDoc {
        val (fmText, body) = splitFrontmatter(raw)
        val parsed = fmText?.let { parseYaml(it) }
        val fm: Map<String, Any?> = parsed ?: emptyMap()

        val tags = extractTags(fm)
        val title = (fm["title"] as? String)?.trim()
        val created = firstEpoch(fm, "created", "date", "createdAt")
        val modified = firstEpoch(fm, "modified", "updated", "updatedAt")
        // Counted and filtered on by itself, so a `<private>` one must not get out that way.
        val open = if (fmText != null && hasPrivateTag(fmText)) frontmatterOf(stripPrivateSpans(raw)) else fm
        val type = (open["type"] as? Any?)?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val status = (fm["status"] as? Any?)?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val supersededBy = (fm["superseded_by"] ?: fm["supersededBy"])?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val expiresAt = firstEpoch(fm, "expires_at", "expiresAt", "expires")
        val needsReview = isTrue(fm["needs-review"] ?: fm["needsReview"])
        val private = fmText != null && isPrivate(fmText, parsed)

        // `.body` stays RAW (private spans intact) so re-serialization/dedup never mutate stored bytes;
        // chunks are built from a private-stripped body and dropped entirely for a `private: true` note.
        val chunks = if (private) emptyList() else chunk(stripPrivateSpans(body))
        return ParsedDoc(fm, tags, title, created, modified, type, status, supersededBy, expiresAt, needsReview, private, body, chunks, extractFiles(fm))
    }

    private fun extractFiles(fm: Map<String, Any?>): List<String> {
        val entries = when (val v = fm["files"]) {
            is List<*> -> v.filterIsInstance<String>()
            is String -> listOf(v)
            else -> emptyList()
        }
        return entries.mapNotNull(FileRefs::normalize).distinct()
    }

    private fun splitFrontmatter(raw: String): Pair<String?, String> {
        val m = FRONTMATTER.find(raw) ?: return null to raw
        return m.groupValues[1] to raw.substring(m.range.last + 1)
    }

    /** Null when [text] is not a YAML map: malformed frontmatter must not break indexing. */
    @Suppress("UNCHECKED_CAST")
    private fun parseYaml(text: String): Map<String, Any?>? = loadYaml(text)?.let { fm ->
        if ('*' !in text) return@let fm
        // Only the field that cannot be read goes: `private` and `status` beside it still count.
        val limit = MAX_YAML_GROWTH + 4L * text.length // without an alias, every value and character is in the text
        val sizes = java.util.IdentityHashMap<Any, Long>()
        fm.filter { e: Map.Entry<*, *> -> expandedSize(e.key, sizes) + expandedSize(e.value, sizes) <= limit }
    }

    private fun loadYaml(text: String): Map<String, Any?>? = try {
        Yaml().load(text) as? Map<String, Any?>
    } catch (_: Exception) {
        null
    }

    /** All of [raw]'s frontmatter, with the fields [parse] leaves out: only for writing a note back, never for reading it. */
    fun frontmatterForRewrite(raw: String): Map<String, Any?> = splitFrontmatter(raw).first?.let(::loadYaml) ?: emptyMap()

    /**
     * The values and characters in [v], an aliased one counted at each use; [ENDLESS] when a collection holds itself.
     * Aliases make both possible in a few lines, and a reader that walks or prints such a value would overflow or never end.
     */
    private fun expandedSize(v: Any?, done: java.util.IdentityHashMap<Any, Long>): Long {
        val children = when (v) {
            is Map<*, *> -> v.keys.toList() + v.values
            is Collection<*> -> v
            is String -> return 1L + v.length
            else -> return 1
        }
        done[v]?.let { return it }
        done[v] = ENDLESS // seen again below itself
        return children.fold(1L) { sum, c -> minOf(sum + expandedSize(c, done), ENDLESS) }.also { done[v] = it }
    }

    private const val MAX_YAML_GROWTH = 1_000_000L
    private const val ENDLESS = 1L shl 40

    private fun extractTags(fm: Map<String, Any?>): List<String> {
        val v = fm["tags"] ?: fm["tag"] ?: return emptyList()
        return when (v) {
            is List<*> -> v.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
            is String -> v.split(',', ' ').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    private fun firstEpoch(fm: Map<String, Any?>, vararg keys: String): Long? {
        for (k in keys) {
            val v = fm[k] ?: continue
            epochOf(v)?.let { return it }
        }
        return null
    }

    private fun epochOf(v: Any?): Long? = when (v) {
        is java.util.Date -> v.time / 1000
        is Number -> v.toLong()
        is String -> runCatching { java.time.Instant.parse(v).epochSecond }
            .recoverCatching { java.time.LocalDate.parse(v).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }
            .getOrNull()
        else -> null
    }

    private fun chunk(body: String): List<Chunk> {
        val lines = body.split("\n")
        val chunks = mutableListOf<Chunk>()
        var heading = ""
        val buf = StringBuilder()
        var ordinal = 0

        fun flush() {
            val text = buf.toString().trim()
            if (text.isNotEmpty() || heading.isNotEmpty()) {
                // Split an oversized section into budget-sized pieces; small sections stay as one chunk.
                val pieces = splitToBudget(text)
                if (pieces.isEmpty()) chunks.add(Chunk(ordinal++, heading, "")) // heading-only section
                else for (piece in pieces) chunks.add(Chunk(ordinal++, heading, piece))
            }
            buf.setLength(0)
        }

        for (line in lines) {
            val h = HEADING.find(line)
            if (h != null) {
                flush()
                heading = h.groupValues[2].trim()
            } else {
                buf.append(line).append('\n')
            }
        }
        flush()
        // A document with no headings and no text yields a single empty preamble; drop it.
        return chunks.ifEmpty { listOf(Chunk(0, "", body.trim())) }.filter { it.heading.isNotEmpty() || it.text.isNotEmpty() }
    }

    /**
     * Split [text] into pieces of at most [MAX_CHUNK_CHARS], breaking at paragraph boundaries first,
     * then (for an oversized single paragraph) at word boundaries, and only as a last resort mid-word
     * (a giant token like a URL or base64 blob). Returns an empty list for blank text.
     */
    private fun splitToBudget(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        if (text.length <= MAX_CHUNK_CHARS) return listOf(text)
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        fun emit() { if (cur.isNotBlank()) out.add(cur.toString().trim()); cur.setLength(0) }
        for (para in text.split(Regex("\\n{2,}"))) {
            if (para.isBlank()) continue
            if (cur.isNotEmpty() && cur.length + para.length + 2 > MAX_CHUNK_CHARS) emit()
            if (para.length > MAX_CHUNK_CHARS) {
                emit()
                for (w in splitWords(para)) out.add(w)
            } else {
                if (cur.isNotEmpty()) cur.append("\n\n")
                cur.append(para)
            }
        }
        emit()
        return out
    }

    /** Pack [para] into ≤[MAX_CHUNK_CHARS] pieces at word boundaries; hard-cuts a single oversized token. */
    private fun splitWords(para: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        fun emit() { if (cur.isNotBlank()) out.add(cur.toString()); cur.setLength(0) }
        for (word in para.split(Regex("\\s+"))) {
            if (word.isEmpty()) continue
            if (cur.isNotEmpty() && cur.length + word.length + 1 > MAX_CHUNK_CHARS) emit()
            if (word.length > MAX_CHUNK_CHARS) {
                emit()
                var i = 0
                while (i < word.length) word.sliceWhole(i, minOf(i + MAX_CHUNK_CHARS, word.length)).let { out.add(it); i += it.length }
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(word)
            }
        }
        emit()
        return out
    }
}
