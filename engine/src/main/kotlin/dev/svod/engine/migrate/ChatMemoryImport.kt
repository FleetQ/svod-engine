package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.index.sha256Hex
import dev.svod.engine.memory.frontmatterFences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path

/**
 * Imports saved memories copied from ChatGPT or Claude.ai (a plain-text list, one memory per line or bullet, or a
 * simple JSON file) into Svod: one markdown note per memory at `‹into›/‹16 hex of SHA-256 of the trimmed text›.md`.
 * The path depends only on the memory text, so a re-run is idempotent like [Mem0Import]: identical notes are
 * `unchanged`, a note that differs locally is `skipped`. Malformed or duplicate entries are reported in `skipped` as
 * `entry i: reason` and do not abort the import.
 *
 * Text mode: each non-blank line, minus one leading bullet marker (`-`, `*`, `•`, `1.`, `1)`), is a memory; Markdown
 * headings (`# `, `## ` ...) and horizontal rules (`---`, `***`) are skipped, as are bare bullet markers. JSON mode
 * (a `.json` file, or a file whose first non-blank char is `[` or `{` and that parses as JSON; a text list whose
 * first memory starts with `[` stays text): an array of strings, an array of objects with a `content`, `memory` or
 * `text` field, or an object with a `memories` array.
 *
 * With `review` each note also gets `type: fact` and `status: provisional`, so it waits in the memory review queue.
 */
object ChatMemoryImport {

    enum class Source(val label: String, val defaultInto: String) {
        CHATGPT("chatgpt", "chatgpt-memory"),
        CLAUDE("claude-ai", "claude-ai-memory");

        companion object {
            /** `chatgpt`, `claude` or `claude-ai` (any case); null for anything else. */
            fun parse(value: String): Source? = when (value.lowercase()) {
                "chatgpt" -> CHATGPT
                "claude", "claude-ai" -> CLAUDE
                else -> null
            }
        }
    }

    private const val CHUNK = 512
    private const val MAX_BYTES = 64L * 1024 * 1024
    private val BULLET = Regex("""^(?:[-*•]|\d+[.)])(?:\s+|$)""")
    private val HEADING = Regex("""^#{1,6}(?:\s|$)""")
    private val RULE = Regex("""^([-*_])(?:\s*\1){2,}$""")
    private val FIELDS = listOf("content", "memory", "text")

    suspend fun import(
        file: Path,
        engine: BatchWriter,
        source: Source,
        author: Author = Author("chat-memory-import", "import@svod.localhost"),
        into: String = source.defaultInto,
        review: Boolean = false,
    ): ObsidianImport.Result {
        val bytes = try {
            require(Files.size(file) <= MAX_BYTES) { "chat memory export is larger than 64 MiB" }
            Files.readAllBytes(file)
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("cannot read chat memory export: ${e.message}", e)
        }
        val text = String(bytes, UTF_8).removePrefix(Char(0xFEFF).toString())
        val jsonFile = file.fileName?.toString()?.endsWith(".json", ignoreCase = true) == true
        val looksJson = text.trimStart().firstOrNull().let { it == '[' || it == '{' }
        // A text list whose first memory starts with `[` ("[Work] uses Kotlin") is not a broken JSON file.
        val root = if (jsonFile || looksJson) {
            try {
                Json.parseToJsonElement(text)
            } catch (e: Exception) {
                if (jsonFile) throw IllegalArgumentException("chat memory export is not valid JSON", e)
                null
            }
        } else {
            null
        }
        val raw: List<Raw> = if (root != null) fromJson(root) else fromText(text)

        val prefix = into.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val skipped = ArrayList<String>()
        val seen = HashSet<String>()
        val entries = ArrayList<Pending>()
        raw.forEachIndexed { i, r ->
            val memory = r.text?.trim()
            if (memory.isNullOrEmpty()) { skipped += "entry $i: blank memory"; return@forEachIndexed }
            val id = sha16(memory)
            if (!seen.add(id)) { skipped += "entry $i: duplicate memory"; return@forEachIndexed }
            entries += Pending(id, memory, r.created)
        }

        val imported = ArrayList<String>()
        val unchanged = ArrayList<String>()
        for (chunk in entries.chunked(CHUNK)) {
            val batch = chunk.map { BatchEntry.Text("$prefix${it.id}.md", noteText(it, source, review)) }
            val r = engine.importBatch(batch, author, "import: ${source.label} memory, ${batch.size} memories")
            imported += r.written; unchanged += r.unchanged; skipped += r.skipped
        }
        return ObsidianImport.Result(imported.distinct().sorted(), unchanged.distinct().sorted(), skipped.distinct().sorted())
    }

    private class Raw(val text: String?, val created: String? = null)

    private class Pending(val id: String, val memory: String, val created: String?)

    private fun fromText(text: String): List<Raw> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !HEADING.containsMatchIn(it) && !RULE.matches(it) }
        .map { it.replace(BULLET, "").trim() }
        .filter { it.isNotEmpty() }
        .map { Raw(it) }
        .toList()

    private fun fromJson(root: JsonElement): List<Raw> {
        val items: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root["memories"] as? JsonArray
                ?: throw IllegalArgumentException("chat memory export must be an array or an object with a memories array")
            else -> throw IllegalArgumentException("chat memory export must be an array or an object with a memories array")
        }
        return items.map { el ->
            when (el) {
                is JsonPrimitive -> Raw(el.takeIf { it.isString }?.content)
                is JsonObject -> Raw(
                    FIELDS.firstNotNullOfOrNull { f ->
                        (el[f] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    },
                    (el["created_at"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                        ?: (el["created"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() },
                )
                else -> Raw(null)
            }
        }
    }

    private fun sha16(text: String): String = sha256Hex(text).take(16)

    private fun noteText(p: Pending, source: Source, review: Boolean): String {
        // Cut at 80 chars without splitting a surrogate pair (an emoji at the boundary).
        val title = p.memory.lineSequence().first().trim().let { line ->
            val cut = line.take(80)
            if (cut.length < line.length && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
        }
        val fm = linkedMapOf<String, Any?>(
            "title" to title,
            "source" to source.label,
            "chat_memory_id" to p.id,
        )
        if (review) {
            fm["type"] = "fact"
            fm["status"] = "provisional"
            fm[dev.svod.engine.memory.ReviewCauses.KEY] = dev.svod.engine.memory.ReviewCauses.IMPORT
        }
        p.created?.let { fm["created"] = it }
        fm["tags"] = listOf("chat-memory", source.label)
        return frontmatterFences(fm) + p.memory + "\n"
    }
}
