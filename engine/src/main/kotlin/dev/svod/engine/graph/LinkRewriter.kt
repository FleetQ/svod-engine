package dev.svod.engine.graph

/**
 * Rewrites `[[wikilinks]]` when a note moves, so references keep resolving to it.
 *
 * Handles both link styles and preserves any `#heading` / `|alias` suffix:
 *  - path-style `[[a/foo]]` / `[[a/foo.md]]` → updated to the new path,
 *  - basename-style `[[foo]]` → updated to the new basename, but only when that basename
 *    is unambiguous across the vault (otherwise we leave it, since it wasn't resolving to a
 *    single note anyway). When another note already has the new basename, the new path is written.
 *
 * The memory fields of the frontmatter ([Relations.MEMORY_KEYS]) also hold plain paths, which follow the note too.
 *
 * Constructed from the pre-move set of note paths so ambiguity is judged against reality.
 */
class LinkRewriter(allPaths: Set<String>) {

    private val basenameCount: Map<String, Int> = allPaths.groupingBy { basename(it).lowercase() }.eachCount()

    /** True if [content] contains at least one wikilink that points to [fromPath]. */
    fun linksTo(content: String, fromPath: String): Boolean =
        WikiLinks.extract(content).any { pointsTo(it, fromPath) }

    /**
     * Rewrite links pointing at [fromPath] to point at [toPath]. Returns (newContent, changed).
     * With a [qualifier] (the note moved to another vault) every matching link becomes the
     * qualified path form `[[qualifier:toPath]]`, since a basename may be ambiguous over there.
     */
    fun rewrite(content: String, fromPath: String, toPath: String, qualifier: String? = null): Pair<String, Boolean> {
        var changed = false
        val out = LINK.replace(content) { m ->
            val inner = m.groupValues[1]
            val targetPart = inner.takeWhile { it != '#' && it != '|' }
            val suffix = inner.substring(targetPart.length) // "", "#h", "|alias", "#h|alias"
            if (pointsTo(targetPart, fromPath)) {
                changed = true
                val newTarget = if (qualifier != null) "$qualifier:" + toPath.removeSuffix(".md")
                else newTargetFor(targetPart, fromPath, toPath)
                "[[" + newTarget + suffix + "]]"
            } else {
                m.value
            }
        }
        val text = Relations.rewritePlain(out) { plainTarget(it, fromPath, toPath, qualifier) }
        return text to (changed || text != out)
    }

    /** The new value of a plain relation [value] that names [fromPath], with or without `.md` as before; else null. */
    private fun plainTarget(value: String, fromPath: String, toPath: String, qualifier: String?): String? {
        val byPath = value == fromPath || "$value.md" == fromPath
        if (!byPath && !pointsTo(value.removeSuffix(".md"), fromPath)) return null
        val target = when {
            qualifier != null -> "$qualifier:$toPath"
            byPath || value.contains('/') || !staysUnique(fromPath, toPath) -> toPath
            else -> toPath.substringAfterLast('/')
        }
        return if (value.endsWith(".md")) target else target.removeSuffix(".md")
    }

    private fun pointsTo(target: String, fromPath: String): Boolean {
        val norm = normalize(target)
        if (norm == fromPath || "$norm.md" == fromPath) return true // path style
        // basename style: only when unambiguous and the target is bare (no slash)
        if (!norm.contains('/')) {
            val b = basename(fromPath)
            if (norm.equals(b, ignoreCase = true) && basenameCount[b.lowercase()] == 1) return true
        }
        return false
    }

    private fun newTargetFor(target: String, fromPath: String, toPath: String): String {
        val norm = normalize(target)
        return if (norm == fromPath || "$norm.md" == fromPath || !staysUnique(fromPath, toPath)) toPath.removeSuffix(".md") // keep path style
        else basename(toPath) // keep basename style
    }

    /** Whether [toPath]'s file name alone still names only the moved note. */
    private fun staysUnique(fromPath: String, toPath: String): Boolean {
        val new = basename(toPath).lowercase()
        return (basenameCount[new] ?: 0) == if (basename(fromPath).lowercase() == new) 1 else 0
    }

    private fun normalize(target: String): String = target.trim().replace('\\', '/').trimStart('/')

    private fun basename(path: String): String = path.substringAfterLast('/').removeSuffix(".md")

    companion object {
        private val LINK = Regex("\\[\\[([^\\[\\]]+?)]]")
    }
}
