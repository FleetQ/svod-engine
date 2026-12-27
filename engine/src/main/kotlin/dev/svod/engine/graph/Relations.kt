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
            .mapNotNull { node -> newTarget(node.value)?.let { node to it } }
            .distinctBy { it.first.startMark.index }
            .sortedByDescending { it.first.startMark.index }
        if (edits.isEmpty()) return content
        val text = StringBuilder(block.value)
        for ((node, new) in edits) {
            val start = block.value.offsetByCodePoints(0, node.startMark.index)
            val end = block.value.offsetByCodePoints(0, node.endMark.index)
            val lineEnd = block.value.substring(start, end).takeLastWhile { it == '\n' || it == '\r' }
            text.replace(start, end, scalar(new, node.scalarStyle) + lineEnd)
        }
        val out = content.replaceRange(block.range, text)
        val before = MarkdownChunker.parse(content)
        val after = MarkdownChunker.parse(out)
        // YAML keys need not be text (`2024:`, `on:`), so a typed read of one would throw.
        val expected = (before.frontmatter as Map<*, *>).mapValues { (k, v) -> if (k in MEMORY_KEYS) mapTargets(v, newTarget) else v }
        return if (after.frontmatter == expected && after.body == before.body) out else content
    }

    private fun mapTargets(value: Any?, newTarget: (String) -> String?): Any? = when (value) {
        is Collection<*> -> value.map { if (it is Collection<*>) it else mapTargets(it, newTarget) }
        is String -> newTarget(value) ?: value
        else -> value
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
    private val FRONTMATTER = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)
}
