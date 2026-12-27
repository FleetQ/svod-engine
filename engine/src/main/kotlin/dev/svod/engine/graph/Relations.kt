package dev.svod.engine.graph

import dev.svod.engine.index.MarkdownChunker
import org.yaml.snakeyaml.Yaml

/**
 * The frontmatter fields by which one memory names another. The engine writes them as plain paths, people and
 * other tools also as `[[wikilinks]]`; every reader goes through here so both forms mean the same note.
 */
object Relations {

    val MEMORY_KEYS = setOf("contradicts", "supersedes", "superseded_by", "supersededBy")

    /** The notes a frontmatter [value] names: one, or a list of them. */
    fun targets(value: Any?): List<String> = flatten(value, depth = 0)

    // YAML loads an unquoted `[[a/b]]` as a list in a list, so text at that depth is the inside of a link.
    private fun flatten(value: Any?, depth: Int): List<String> = when (value) {
        null -> emptyList()
        is Collection<*> -> value.flatMap { flatten(it, depth + 1) }
        else -> {
            val text = value.toString().trim()
            val link = WHOLE_LINK.matchEntire(text)?.groupValues?.get(1) ?: text.takeIf { depth >= 2 }
            listOf(link?.let { WikiLinks.clean(it).substringBefore('#') } ?: text)
        }
    }.filter { it.isNotEmpty() }

    /**
     * [content] with the plain [MEMORY_KEYS] values that [newTarget] maps (null = leave alone) replaced, every other
     * byte kept. Values in `[[ ]]` are not plain and stay. Returns [content] itself when nothing matched, or when the
     * edited frontmatter does not parse back to exactly the old one with those targets replaced.
     */
    fun rewritePlain(content: String, newTarget: (String) -> String?): String {
        val block = FRONTMATTER.find(content)?.groups?.get(1) ?: return content
        var inRelation = false
        var changed = false
        fun edit(value: String, flow: Boolean): String {
            val out = rewriteScalar(value, flow, newTarget) ?: return value
            changed = true
            return out
        }
        val lines = block.value.split("\n").map { line ->
            val key = KEY_LINE.matchEntire(line)
            val item = if (key == null && inRelation) ITEM_LINE.matchEntire(line) else null
            if (key != null) inRelation = key.groupValues[2] in MEMORY_KEYS
            val (prefix, value) = when {
                key != null && inRelation -> key.groupValues[1] to key.groupValues[3]
                item != null -> item.groupValues[1] to item.groupValues[2]
                else -> return@map line
            }
            val list = FLOW_LIST.matchEntire(value)
            if (list == null || value.trimStart().startsWith("[[")) prefix + edit(value, flow = false)
            else prefix + list.groupValues[1] + FLOW_ITEM.replace(list.groupValues[2]) { edit(it.value, flow = true) } + list.groupValues[3]
        }
        if (!changed) return content
        val out = content.replaceRange(block.range, lines.joinToString("\n"))
        val before = MarkdownChunker.parse(content)
        val after = MarkdownChunker.parse(out)
        val expected = before.frontmatter.mapValues { (k, v) -> if (k in MEMORY_KEYS) mapTargets(v, newTarget) else v }
        return if (before.frontmatter.isNotEmpty() && after.frontmatter == expected && after.body == before.body) out else content
    }

    private fun mapTargets(value: Any?, newTarget: (String) -> String?): Any? = when (value) {
        is Collection<*> -> value.map { if (it is Collection<*>) it else mapTargets(it, newTarget) }
        is String -> newTarget(value) ?: value
        else -> value
    }

    /** One YAML scalar with its surrounding blanks and comment, in the quoting it had; null when it is not mapped. */
    private fun rewriteScalar(raw: String, flow: Boolean, newTarget: (String) -> String?): String? {
        val m = SCALAR.matchEntire(raw) ?: return null
        val (lead, token, tail) = m.destructured
        val old = runCatching { Yaml().load<Any?>(token) }.getOrNull() as? String ?: return null
        val new = newTarget(old) ?: return null
        return lead + when {
            token.startsWith('"') -> "\"" + new.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            token.startsWith('\'') || !plainSafe(new, flow) -> "'" + new.replace("'", "''") + "'"
            else -> new
        } + tail
    }

    private fun plainSafe(v: String, flow: Boolean): Boolean = runCatching {
        if (flow) Yaml().load<Any?>("k: [$v]") == mapOf("k" to listOf(v)) else Yaml().load<Any?>("k: $v") == mapOf("k" to v)
    }.getOrDefault(false)

    private val WHOLE_LINK = Regex("\\[\\[([^\\[\\]]+)]]")
    private val FRONTMATTER = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
    private val KEY_LINE = Regex("(([A-Za-z_][A-Za-z0-9_-]*)\\s*:)(.*)", RegexOption.DOT_MATCHES_ALL)
    private val ITEM_LINE = Regex("(\\s*-)(\\s.*)", RegexOption.DOT_MATCHES_ALL)
    private val FLOW_LIST = Regex("(\\s*\\[)(.*)(](?:\\s+#.*|\\s*))", RegexOption.DOT_MATCHES_ALL)
    private val FLOW_ITEM = Regex("(?:\\s*(?:'(?:[^']|'')*'|\"(?:[^\"\\\\]|\\\\.)*\")\\s*|[^,]+)")
    private val SCALAR = Regex("(\\s*)('(?:[^']|'')*'|\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s'\"](?:.*?\\S)??)(\\s+#.*|\\s*)", RegexOption.DOT_MATCHES_ALL)
}
