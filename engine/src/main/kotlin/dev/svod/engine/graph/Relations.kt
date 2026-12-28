package dev.svod.engine.graph

import dev.svod.engine.index.MarkdownChunker
import org.yaml.snakeyaml.DumperOptions.ScalarStyle
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag
import java.io.StringReader

/**
 * The frontmatter fields by which one memory names another. The engine writes them as plain paths, people and
 * other tools also as `[[wikilinks]]`; every reader goes through here so both forms mean the same note.
 */
object Relations {

    val MEMORY_KEYS = setOf("contradicts", "supersedes", "superseded_by", "supersededBy")

    /** The notes a frontmatter [value] names: one, or a list of them. */
    fun targets(value: Any?): List<String> = flatten(value, depth = 0)

    /** A frontmatter field [name] of a note and the note it points at, as written (see [targets]). */
    data class Named(val name: String, val target: String)

    /**
     * The relations a note's frontmatter states: every [MEMORY_KEYS] value, and under any other key every `[[link]]`,
     * so `blocked_by: "[[x]]"` is a relation with no list of allowed names. None for a `private: true` note, and
     * `<private>` text is not read.
     */
    fun of(content: String): List<Named> {
        if (!content.startsWith("---") && !content.startsWith("\uFEFF---")) return emptyList()
        if (MarkdownChunker.isPrivateNote(content)) return emptyList()
        // `2024:` or `on:` is not a text key; it names no relation, and reading it as one would throw.
        val fields: Map<*, *> = MarkdownChunker.frontmatterOf(MarkdownChunker.stripPrivateSpans(content))
        return fields.entries.filter { it.key is String }.flatMap { (key, value) ->
            (if (key in MEMORY_KEYS) targets(value) else links(value)).map { Named(key as String, it) }
        }.distinct()
    }

    private fun links(value: Any?): List<String> = when {
        value is String -> WikiLinks.extract(value).map { it.substringBefore('#') }.filter { it.isNotEmpty() }
        value !is Collection<*> -> emptyList()
        isUnquotedLink(value) -> targets(value)
        else -> value.flatMap { links(it) }
    }

    /** `[[note]]` without quotes, as YAML loads it; `[[1, 2], [3]]` is a real nested list. */
    private fun isUnquotedLink(value: Collection<*>): Boolean =
        ((value.singleOrNull() as? Collection<*>)?.singleOrNull() as? String)?.contains("[[") == false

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
        if (MEMORY_KEYS.none { it in block.value }) return content
        // The YAML parser says where each value starts and ends, so quotes, comments and line breaks are its problem.
        val root = runCatching { Yaml().compose(StringReader(block.value)) }.getOrNull() as? MappingNode ?: return content
        val edits = root.value
            .filter { (it.keyNode as? ScalarNode)?.value in MEMORY_KEYS }
            .flatMap { (it.valueNode as? SequenceNode)?.value ?: listOf(it.valueNode) }
            .filterIsInstance<ScalarNode>().filter { it.tag == Tag.STR }
            .mapNotNull { node -> mapped(node.value, newTarget)?.let { node to it } }
            .distinctBy { it.first.startMark.index }
            .sortedByDescending { it.first.startMark.index }
        if (edits.isEmpty()) return content
        val text = StringBuilder(block.value)
        for ((node, new) in edits) {
            val start = block.value.offsetByCodePoints(0, node.startMark.index)
            val end = block.value.offsetByCodePoints(0, node.endMark.index)
            text.replace(start, end, edited(block.value.substring(start, end), node, new) ?: return content)
        }
        val out = content.replaceRange(block.range, text)
        val before = MarkdownChunker.parse(content)
        if (before.frontmatter.isEmpty()) return content // unreadable
        val after = MarkdownChunker.parse(out)
        // YAML keys need not be text (`2024:`, `on:`), so a typed read of one would throw.
        val expected = (before.frontmatter as Map<*, *>).mapValues { (k, v) -> if (k in MEMORY_KEYS) mapTargets(v, newTarget) else v }
        return if (after.frontmatter == expected && after.body == before.body) out else content
    }

    private fun mapTargets(value: Any?, newTarget: (String) -> String?): Any? = when (value) {
        is Collection<*> -> value.map { if (it is Collection<*>) it else mapTargets(it, newTarget) }
        is String -> mapped(value, newTarget) ?: value
        else -> value
    }

    private fun mapped(value: String, newTarget: (String) -> String?): String? =
        value.trim().let { old -> newTarget(old)?.let { value.replace(old, it) } }

    /** [source], the text of [node], now saying [new]; a tag, a `>-` or `|` line and its comment stay. */
    private fun edited(source: String, node: ScalarNode, new: String): String? {
        if (node.scalarStyle == ScalarStyle.LITERAL || node.scalarStyle == ScalarStyle.FOLDED) {
            val at = source.lastIndexOf(node.value.trim())
            return if (at < 0) null else source.replaceRange(at, at + node.value.trim().length, new.trim())
        }
        return NODE_PROPERTIES.find(source)!!.value + scalar(new, node.scalarStyle)
    }

    /** [v] as a one-line YAML scalar, in the quoting [style] had; a plain one is quoted when it has to be. */
    private fun scalar(v: String, style: ScalarStyle): String = when {
        style == ScalarStyle.DOUBLE_QUOTED -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        style == ScalarStyle.SINGLE_QUOTED || !plainSafe(v) -> "'" + v.replace("'", "''") + "'"
        else -> v
    }

    private fun plainSafe(v: String): Boolean =
        runCatching { Yaml().load<Any?>("k: [$v]") == mapOf("k" to listOf(v)) }.getOrDefault(false)

    private val WHOLE_LINK = Regex("\\[\\[([^\\[\\]]+)]]")
    // Possessive: a plain repeated group uses stack for every comment line.
    private val NODE_PROPERTIES = Regex("^(?:[!&]\\S*+\\s++(?:#[^\\n]*+\\n\\s*+)*+)*+")
    private val FRONTMATTER = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
}
