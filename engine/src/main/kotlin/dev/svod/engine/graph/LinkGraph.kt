package dev.svod.engine.graph

/**
 * A lightweight `[[wikilink]]` graph computed from current note content.
 *
 * This is the read-only graph the MCP `link`/`graph_query` tools serve. The full graph
 * subsystem — tag taxonomy, graph-view payloads, and **link-integrity on rename/move**
 * (transactionally rewriting references) — is Step 4; this is intentionally just resolution
 * + backlinks.
 */
class LinkGraph private constructor(
    private val outById: Map<String, List<ResolvedLink>>,
    private val backById: Map<String, List<String>>,
) {
    /** Outgoing links from [path]: each target plus the note it resolves to (or null). */
    fun outlinks(path: String): List<ResolvedLink> = outById[path].orEmpty()

    /** Notes that link to [path]. */
    fun backlinks(path: String): List<String> = backById[path].orEmpty()

    /** Unresolved targets referenced from [path] (broken links). */
    fun unresolved(path: String): List<String> = outlinks(path).filter { it.resolvedPath == null }.map { it.target }

    /** 1-hop neighborhood for graph_query. */
    fun neighborhood(path: String): Neighborhood =
        Neighborhood(path, outlinks(path), backlinks(path))

    /** Every note path in the snapshot (graph nodes). */
    fun nodePaths(): Set<String> = outById.keys

    /** Resolved edges (source → target path). */
    fun edges(): List<Pair<String, String>> =
        outById.entries.flatMap { (src, links) -> links.mapNotNull { it.resolvedPath?.let { tgt -> src to tgt } } }

    /** Unresolved edges (source → raw target). */
    fun unresolvedEdges(): List<Pair<String, String>> =
        outById.entries.flatMap { (src, links) -> links.filter { it.resolvedPath == null }.map { src to it.target } }

    data class ResolvedLink(val target: String, val resolvedPath: String?)
    data class Neighborhood(val path: String, val outlinks: List<ResolvedLink>, val backlinks: List<String>)

    companion object {
        /** Build the graph from a snapshot of note path → content. */
        fun build(notes: Map<String, String>): LinkGraph =
            buildFromTargets(notes.mapValues { WikiLinks.extract(it.value) })

        /**
         * Build from already-extracted targets (path → cleaned wikilink targets). Resolution depends on
         * the whole path set (exact path with/without .md, unique basename), so it is done here over all
         * notes; the per-note extraction is the caller's (so an incremental index can cache it).
         */
        fun buildFromTargets(targetsByPath: Map<String, List<String>>): LinkGraph {
            val paths = targetsByPath.keys
            val resolver = LinkResolver(paths)
            val out = HashMap<String, List<ResolvedLink>>()
            val back = HashMap<String, MutableList<String>>()
            for ((path, targets) in targetsByPath) {
                val links = targets.map { ResolvedLink(it, resolver.resolve(it)) }
                out[path] = links
                for (l in links) if (l.resolvedPath != null) back.getOrPut(l.resolvedPath) { mutableListOf() }.add(path)
            }
            return LinkGraph(out, back)
        }
    }
}

/** Which of [paths] a link target names: the exact path with or without `.md`, else a file name only one note has. */
class LinkResolver(private val paths: Set<String>) {
    private val byBasename: Map<String, List<String>> = paths.groupBy { it.substringAfterLast('/').removeSuffix(".md").lowercase() }

    fun resolve(rawTarget: String): String? {
        val target = rawTarget.substringBefore('#').substringBefore('|').trim().replace('\\', '/').trimStart('/')
        if (target.isEmpty()) return null
        if (target in paths) return target
        if ("$target.md" in paths) return "$target.md"
        return byBasename[target.substringAfterLast('/').removeSuffix(".md").lowercase()]?.singleOrNull()
    }

    /** The note [target] names by its path, with or without `.md`. */
    fun resolvePath(target: String): String? = target.takeIf { it in paths } ?: "$target.md".takeIf { it in paths }

    /** The note a [Relations] target names: by path, or a bare name by file name. A wrong folder is missing, not a guess. */
    fun resolveRelation(target: String): String? =
        resolvePath(target) ?: if ('/' in target || '\\' in target) null else resolve(target)
}

/** Extracts canonical `[[wikilink]]` targets, dropping the `|alias` and tolerating `#heading`. */
object WikiLinks {
    private val LINK = Regex("\\[\\[([^\\[\\]]+?)]]")

    fun extract(content: String): List<String> =
        LINK.findAll(content).map { clean(it.groupValues[1]) }.filter { it.isNotEmpty() }.toList()

    /**
     * Canonical link target: drop the `[[target|alias]]` display alias (split on the first UNESCAPED
     * `|`) and normalize a trailing slash on the path, so `[[a/b/|Label]]`, `[[a/b/]]` and `[[a/b]]`
     * all reference the note `a/b`. A `#heading` suffix is preserved. Without this the stored target
     * keeps the alias and trailing slash, which is shown verbatim AND never resolves.
     */
    fun clean(inner: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length && inner[i + 1] == '|') { sb.append('|'); i += 2; continue }
            if (c == '|') break
            sb.append(c); i++
        }
        val t = sb.toString().trim()
        val hash = t.indexOf('#')
        return if (hash < 0) t.trimEnd('/') else t.substring(0, hash).trimEnd('/') + t.substring(hash)
    }
}
