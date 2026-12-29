package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.memory.MemoryExtractor
import dev.svod.engine.memory.ReviewCauses
import dev.svod.engine.memory.frontmatterFences
import dev.svod.engine.memory.patchFrontmatter
import java.nio.file.Path

/**
 * Imports a Claude Code auto-memory folder (`~/.claude/projects/<project>/memory/`) into Svod, one
 * note per memory file, under `into` (default `claude-memory`). It is [ObsidianImport]'s faithful
 * copy (same walk, batch writes, idempotency and no-clobber rules) with three additions:
 *
 * - the top-level `MEMORY.md` index is not imported (a `MEMORY.md` in a subfolder is);
 * - a `[[name]]` link to another memory's frontmatter `name` becomes `[[path|name]]`, using
 *   [BasicMemoryImport]'s rewrite rules (links that already resolve are left alone);
 * - a `tags: [claude-memory, <type>]` line is added to the frontmatter, the type taken from
 *   `metadata.type` or a top-level `type`. Frontmatter that is missing, unparseable or already has a
 *   `tags`/`tag` key is kept byte for byte.
 *
 * With `review`, each Markdown note also gets `status: provisional` and a Svod `type` (its top-level
 * one when valid, else `fact`, keeping an unknown one as `claude_type`), so it waits in the memory
 * review queue. A note without usable frontmatter gets a new header above its unchanged text.
 *
 * The output is deterministic, so a re-import reports `unchanged`.
 */
object ClaudeMemoryImport {

    const val TAG = "claude-memory"
    private const val INDEX = "MEMORY.md"

    /**
     * True for the top-level `MEMORY.md` index directly under [base]. Compares the path relative to
     * [base] rather than `file.parent == base`: for a source of `.` the base normalizes to the empty
     * path, the walk yields a bare `MEMORY.md`, and its `parent` is null.
     */
    internal fun isTopLevelIndex(base: Path, file: Path): Boolean =
        ObsidianImport.relPath(base, "", file) == INDEX

    suspend fun import(
        source: Path,
        engine: BatchWriter,
        author: Author = Author("claude-memory-import", "import@svod.localhost"),
        into: String = "claude-memory",
        followSymlinks: Boolean = false,
        review: Boolean = false,
    ): ObsidianImport.Result {
        val base = source.normalize()
        val prefix = ObsidianImport.prefixOf(into)
        val all = ObsidianImport.collectFiles(base, prefix, followSymlinks)
        // The index is never imported, so a symlinked or unreadable one is not reported as skipped either.
        val walk = ObsidianImport.Walk(
            all.files.filterNot { isTopLevelIndex(base, it) },
            all.skipped.filterNot { it == prefix + INDEX },
        )
        val rewrite = BasicMemoryImport.linkRewriter(base, prefix, walk, listOf("name"))
        return ObsidianImport.importWith(source, engine, author, into, followSymlinks, walk) { _, text ->
            val linked = rewrite(text)
            if (review) withReview(linked) else withTags(linked)
        }
    }

    /** [text] marked `status: provisional` with a Svod `type` (see the class doc). */
    internal fun withReview(text: String): String {
        val tagged = withTags(text)
        // MarkdownChunker decides recall visibility, so it judges which frontmatter counts.
        val doc = MarkdownChunker.parse(tagged)

        fun newHeader(): String {
            val type = BasicMemoryImport.frontmatter(text)?.let(::claudeType)
            val header = linkedMapOf<String, Any?>(
                "type" to "fact",
                "status" to "provisional",
                ReviewCauses.KEY to ReviewCauses.IMPORT,
                "tags" to listOfNotNull(TAG, type).distinct(),
            )
            if (MarkdownChunker.isPrivateNote(text)) header["private"] = true
            return frontmatterFences(header) + text
        }
        if (doc.frontmatter.isEmpty()) return newHeader()

        val type = doc.type?.takeIf { it in MemoryExtractor.TYPES }
        val set = linkedMapOf("type" to (type ?: "fact"), "status" to "provisional", ReviewCauses.KEY to ReviewCauses.IMPORT)
        if (type == null && doc.type != null && doc.type !in doc.tags) {
            set["claude_type"] = doc.frontmatter["type"].toString()
        }
        val out = patchFrontmatter(tagged, set, emptySet()) ?: run {
            val fm = LinkedHashMap<String, Any?>(MarkdownChunker.frontmatterForRewrite(tagged)).apply { putAll(set) }
            if ("tags" !in fm && "tag" !in fm) fm["tags"] = listOfNotNull(TAG, claudeType(doc.frontmatter)).distinct()
            frontmatterFences(fm) + doc.body
        }
        return if (MarkdownChunker.parse(out).status == "provisional") out else newHeader()
    }

    /** The Claude Code memory type (`metadata.type`, else `type`), reduced to tag-safe characters. */
    private fun claudeType(fm: Map<*, *>): String? =
        // Scalars load as literal text (no implicit resolvers), so `type: null` arrives as "null".
        ((fm["metadata"] as? Map<*, *>)?.get("type") as? String ?: fm["type"] as? String)
            ?.lowercase()?.filter { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }
            ?.takeIf { it.isNotEmpty() && it != "null" }

    /** [text] with a `tags:` line added before the closing frontmatter fence, or unchanged (see the class doc). */
    internal fun withTags(text: String): String {
        val m = BasicMemoryImport.FRONTMATTER.find(text) ?: return text
        val fm = BasicMemoryImport.frontmatter(m) ?: return text
        if ("tags" in fm || "tag" in fm) return text
        val tags = listOfNotNull(TAG, claudeType(fm)).distinct().joinToString(", ")
        val fence = m.range.first + m.value.lastIndexOf("---")
        val firstLineEnd = text.indexOf('\n')
        val eol = if (firstLineEnd > 0 && text[firstLineEnd - 1] == '\r') "\r\n" else "\n"
        val out = text.substring(0, fence) + "tags: [$tags]$eol" + text.substring(fence)
        // A column-0 key cannot extend a flow-style (`{name: x}`) or indented top-level mapping: the
        // result would be unparseable frontmatter, so such a note is kept byte for byte instead.
        return if (BasicMemoryImport.frontmatter(out)?.get("tags") is List<*>) out else text
    }
}
