package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.index.sha256Hex
import dev.svod.engine.memory.MemoryExtractor
import dev.svod.engine.memory.frontmatterFences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path

/**
 * Imports a JSON Lines file (one JSON object per line, one memory per object) into Svod: one markdown note per
 * memory at `‹into›/‹id›.md`. Fields: `text` (required, non-blank string), and optional `id` (string or integer,
 * `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`), `title`, `tags` (array of strings or one string), `created` and `type`.
 * Without an `id` the id is the first 16 hex chars of the SHA-256 of the trimmed text.
 *
 * The path depends only on the id and the note text is built deterministically, so a re-run is idempotent: identical
 * notes are `unchanged`, a note that differs locally is `skipped`, never overwritten. Bad lines are reported in
 * `skipped` as `line N: reason` (1-based, in file order) and do not abort the import. A single JSON array and
 * pretty-printed JSON (a first line that is a lone `{`) are refused.
 *
 * With `review` each note gets `type` (the line's `type` if it is one of [MemoryExtractor.TYPES], else `fact`) and
 * `status: provisional`, so it waits in the memory review queue. Without it `type` is written only when valid.
 */
object JsonlImport {

    private const val CHUNK = 512
    private const val MAX_BYTES = 64L * 1024 * 1024
    private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

    suspend fun import(
        file: Path,
        engine: BatchWriter,
        author: Author = Author("jsonl-import", "import@svod.localhost"),
        into: String = "jsonl",
        review: Boolean = false,
    ): ObsidianImport.Result {
        val bytes = try {
            require(Files.size(file) <= MAX_BYTES) { "jsonl file is larger than 64 MiB" }
            Files.readAllBytes(file)
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("cannot read jsonl file: ${e.message}", e)
        }
        val content = String(bytes, UTF_8).removePrefix(Char(0xFEFF).toString())
        // First non-blank char, without copying the (up to 64 MiB) content the way trimStart() would.
        require(content.firstOrNull { !it.isWhitespace() } != '[') {
            "jsonl file must have one JSON object per line, not a JSON array (convert it with: jq -c '.[]' in.json > out.jsonl)"
        }
        // A lone `{` line is never a JSONL record: the file is pretty-printed JSON (jq without -c), not one per line.
        require(content.lineSequence().firstOrNull { it.isNotBlank() }?.trim() != "{") {
            "jsonl file must have one JSON object per line, not pretty-printed JSON (write it with: jq -c)"
        }

        val prefix = into.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val skipped = ArrayList<String>()
        val seen = HashSet<String>()
        val entries = ArrayList<Pending>()
        content.lineSequence().forEachIndexed { idx, raw ->
            val n = idx + 1
            if (raw.isBlank()) return@forEachIndexed
            val el = try {
                Json.parseToJsonElement(raw)
            } catch (e: Exception) {
                skipped += "line $n: not valid JSON"; return@forEachIndexed
            }
            val obj = el as? JsonObject ?: run { skipped += "line $n: not an object"; return@forEachIndexed }
            // A line without a `text` string (say `content` from an unmapped export) is not a blank memory.
            val textEl = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }
                ?: run { skipped += "line $n: no text string"; return@forEachIndexed }
            val text = textEl.content.trim()
            if (text.isEmpty()) { skipped += "line $n: blank text"; return@forEachIndexed }
            val idEl = obj["id"]
            val id = when {
                idEl == null || idEl is JsonNull -> sha256Hex(text).take(16)
                idEl !is JsonPrimitive -> { skipped += "line $n: unsafe id"; return@forEachIndexed }
                idEl.isString -> idEl.content
                // Any JSON integer, also one beyond Long (an unsigned 64-bit id); its digits are the id.
                idEl.content.toBigIntegerOrNull() != null -> idEl.content
                else -> { skipped += "line $n: unsafe id"; return@forEachIndexed }
            }
            if (!SAFE_ID.matches(id)) { skipped += "line $n: unsafe id"; return@forEachIndexed }
            if (!seen.add(id.lowercase())) { skipped += "line $n: duplicate"; return@forEachIndexed }
            entries += pending(id, text, obj)
        }

        val imported = ArrayList<String>()
        val unchanged = ArrayList<String>()
        val notWritten = ArrayList<String>()
        for (chunk in entries.chunked(CHUNK)) {
            val batch = chunk.map { BatchEntry.Text("$prefix${it.id}.md", noteText(it, review)) }
            val r = engine.importBatch(batch, author, "import: jsonl, ${batch.size} memories")
            imported += r.written; unchanged += r.unchanged; notWritten += r.skipped
        }
        // Bad lines stay in file order (a string sort would put `line 10` before `line 2`), then the sorted write skips.
        return ObsidianImport.Result(
            imported.distinct().sorted(),
            unchanged.distinct().sorted(),
            skipped + notWritten.distinct().sorted(),
        )
    }

    /** Only the fields a note uses: holding each line's whole [JsonObject] would keep unused fields (embeddings) alive. */
    private class Pending(
        val id: String,
        val text: String,
        val title: String?,
        val type: String?,
        val created: String?,
        val tags: List<String>,
    )

    private fun pending(id: String, text: String, obj: JsonObject): Pending {
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.trim()?.lowercase()?.takeIf { it in MemoryExtractor.TYPES }
        val raw: List<JsonElement> = when (val t = obj["tags"]) {
            is JsonArray -> t
            is JsonPrimitive -> listOf(t)
            else -> emptyList()
        }
        val tags = raw.mapNotNull { c ->
            (c as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.trim()?.removePrefix("#")?.trim()?.replace(' ', '-')?.takeIf { it.isNotEmpty() }
        }
        return Pending(id, text, str(obj["title"])?.trim(), type, str(obj["created"]), tags)
    }

    private fun noteText(p: Pending, review: Boolean): String {
        val title = p.title ?: p.text.lineSequence().first().trim().let { line ->
            val cut = line.take(80)
            if (cut.length < line.length && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
        }
        val fm = linkedMapOf<String, Any?>(
            "title" to title,
            "source" to "jsonl",
            "import_id" to p.id,
        )
        if (review) {
            fm["type"] = p.type ?: "fact"
            fm["status"] = "provisional"
            fm[dev.svod.engine.memory.ReviewCauses.KEY] = dev.svod.engine.memory.ReviewCauses.IMPORT
        } else if (p.type != null) {
            fm["type"] = p.type
        }
        p.created?.let { fm["created"] = it }
        fm["tags"] = (listOf("jsonl-import") + p.tags).distinct()
        return frontmatterFences(fm) + p.text + "\n"
    }

    /** A JSON scalar as a non-blank string; null for JSON null, arrays and objects. */
    private fun str(el: JsonElement?): String? =
        (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
}
