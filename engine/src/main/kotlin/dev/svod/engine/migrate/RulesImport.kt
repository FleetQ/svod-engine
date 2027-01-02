package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.memory.ReviewCauses
import dev.svod.engine.memory.RulesExport
import dev.svod.engine.memory.frontmatterFences
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Imports agent instruction files (CLAUDE.md, AGENTS.md, Cursor rules) into Svod: one `type: policy`,
 * `status: provisional` note per level 1-2 section, under `into/<file>/<section>.md`, so every rule waits in the
 * memory review queue. The managed section of `export-rules` is left out. The output holds no timestamp, so a
 * re-import reports `unchanged`; a note that differs in the vault is skipped, never overwritten.
 */
object RulesImport {

    /** [path] is the file to read; [name] is how notes and reasons call it (never an absolute path). */
    internal class RuleFile(val path: Path, val name: String)

    internal class Found(val files: List<RuleFile>, val skipped: List<String>)

    private class Section(val title: String, val body: String)

    private val FIXED = listOf("CLAUDE.md", ".claude/CLAUDE.md", "AGENTS.md", ".cursorrules")
    private const val CURSOR_RULES = ".cursor/rules"
    private const val MAX_BYTES = 1024 * 1024
    private const val MAX_SLUG = 60
    private const val CHUNK = 512

    private val FENCE = Regex("^(`{3,}|~{3,})(.*)$")
    private val LIST_MARKERS = Regex("^(?:(?:[-*+]|\\d{1,9}[.)])[ \\t]+)+")
    private val HEADING = Regex("^ {0,3}#{1,2}(?:[ \\t]+(.*))?$")
    private val CLOSING_HASHES = Regex("(^|[ \\t]+)#+$")
    private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val THEMATIC_BREAK = Regex("^([-*_])(?:[ \\t]*\\1){2,}$")
    private val PATH_IMPORT = Regex("^@\\S+$")
    private val HEADER = Regex("^---\\n(.*?)\\n---(?:\\n|$)", RegexOption.DOT_MATCHES_ALL)
    private val CURSOR_KEYS = listOf(
        "description" to "cursor_description",
        "globs" to "cursor_globs",
        "alwaysApply" to "cursor_always_apply",
    )

    /** The rule files of [source]: a project folder, or one file read as named. */
    internal fun discover(source: Path): Found {
        if (Files.isRegularFile(source)) return Found(listOf(RuleFile(source, source.fileName.toString())), emptyList())
        require(Files.isDirectory(source)) { "source not found: $source" }
        val files = ArrayList<RuleFile>()
        val skipped = LinkedHashSet<String>()

        /** True when [rel] or a folder on the way to it is a symlink; records it. */
        fun linked(rel: String): Boolean {
            var path = source
            val walked = ArrayList<String>()
            for (part in rel.split('/')) {
                path = path.resolve(part)
                walked += part
                if (Files.isSymbolicLink(path)) {
                    skipped += "${walked.joinToString("/")}: symlink, not followed"
                    return true
                }
            }
            return false
        }

        for (rel in FIXED) {
            if (!linked(rel) && Files.isRegularFile(source.resolve(rel))) files += RuleFile(source.resolve(rel), rel)
        }
        val rules = source.resolve(CURSOR_RULES)
        if (!linked(CURSOR_RULES) && Files.isDirectory(rules, LinkOption.NOFOLLOW_LINKS)) {
            val walk = ObsidianImport.collectFiles(rules, "$CURSOR_RULES/", followSymlinks = false)
            walk.skipped.sorted().forEach { skipped += "$it: symlink or unreadable" }
            files += walk.files
                .map { RuleFile(it, ObsidianImport.relPath(rules, "$CURSOR_RULES/", it)) }
                .filter { it.name.endsWith(".md") || it.name.endsWith(".mdc") }
                .sortedBy { it.name }
        }
        require(files.isNotEmpty() || skipped.isNotEmpty()) {
            "no rule files (${FIXED.joinToString(", ")}, $CURSOR_RULES) in $source"
        }
        return Found(files, skipped.toList())
    }

    suspend fun import(
        source: Path,
        engine: BatchWriter,
        author: Author = Author("rules-import", "import@svod.localhost"),
        into: String = "rules",
    ): ObsidianImport.Result {
        val found = discover(source)
        val prefix = ObsidianImport.prefixOf(into)
        val skipped = ArrayList(found.skipped)
        val entries = ArrayList<BatchEntry>()
        val folders = HashSet<String>()
        val seen = HashSet<Triple<String, String, String?>>()

        // In a project the fixed files keep their folders also while missing, so adding one renames no other notes.
        val fixed = if (Files.isDirectory(source)) {
            FIXED.associateWith { free(slug(it.substringAfterLast('/').removeSuffix(".md")), folders) }
        } else emptyMap()
        for (file in found.files) {
            // Taken for every file, also one without notes, so editing one file does not rename another's notes.
            val fileName = file.path.fileName.toString()
            // The path under .cursor/rules, not the file name: Cursor's `<rule>/RULE.md` files would all be `rule-N`,
            // and a new rule would renumber the others.
            val folder = fixed[file.name] ?: free(slug(file.name.removePrefix("$CURSOR_RULES/").let { if (it == file.name) fileName else it }
                .removeSuffix(".mdc").removeSuffix(".md")), folders)
            val text = try {
                read(file.path)
            } catch (_: CharacterCodingException) {
                skipped += "${file.name}: not UTF-8 text"
                continue
            } catch (_: IOException) {
                skipped += "${file.name}: cannot be read"
                continue
            }
            if (text == null) {
                skipped += "${file.name}: larger than 1 MiB"
                continue
            }
            if (MarkdownChunker.isPrivateNote(text)) {
                skipped += "${file.name}: private: true"
                continue
            }
            val own = try {
                RulesExport.withoutManagedSection(text, file.name)
            } catch (_: IllegalArgumentException) {
                skipped += "${file.name}: malformed svod:rules markers"
                continue
            }
            // Before the split: a span cut by a heading would lose its opening tag and become visible.
            val body = MarkdownChunker.parse(own).body
            val visible = MarkdownChunker.stripPrivateSpans(body)
            if (visible != body) skipped += "${file.name}: <private> text left out"

            // By its real place, so a `.cursor/rules/x.md` named on the command line keeps its scope too.
            val isCursor = fileName.endsWith(".mdc") || fileName == ".cursorrules" ||
                "/$CURSOR_RULES/" in file.path.toAbsolutePath().normalize().toString().replace('\\', '/')
            val cursor = if (isCursor) cursorHeader(own) else emptyMap()
            // A file that opens with a `---` rule loses the text up to the next one: say so.
            if (body.length < own.length && cursor.isEmpty() && MarkdownChunker.frontmatterOf(own).isEmpty()) {
                skipped += "${file.name}: text between the first --- lines is not a readable header, left out"
            }
            val names = HashSet<String>()
            for (section in split(visible, fileName)) {
                // Comments and `---` lines between sections are not a rule by themselves.
                val said = section.body.replace(COMMENT, "").lines().map { it.trim() }
                    .filterNot { it.isEmpty() || THEMATIC_BREAK.matches(it) }
                if (said.isEmpty()) {
                    if ("<!--" in section.body) skipped += "${file.name}: section '${section.title}' is only a comment"
                    continue
                }
                if (said.all { PATH_IMPORT.matches(it) }) {
                    skipped += "${file.name}: section '${section.title}' is only @path imports"
                    continue
                }
                // The same text for other globs is another rule.
                if (!seen.add(Triple(section.title, section.body, cursor["cursor_globs"]))) {
                    skipped += "${file.name}: section '${section.title}' repeats an earlier one"
                    continue
                }
                val path = "$prefix$folder/${free(slug(section.title), names)}.md"
                entries += BatchEntry.Text(path, note(section, file.name, cursor))
            }
        }

        val imported = ArrayList<String>()
        val unchanged = ArrayList<String>()
        for (chunk in entries.chunked(CHUNK)) {
            val r = engine.importBatch(chunk, author, "import: ${chunk.size} rules")
            imported += r.written; unchanged += r.unchanged; skipped += r.skipped
        }
        return ObsidianImport.Result(imported.sorted(), unchanged.sorted(), skipped.distinct().sorted())
    }

    /** Strict UTF-8 without BOM and with LF line ends, or null when the file is over [MAX_BYTES]. */
    private fun read(path: Path): String? {
        val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size > MAX_BYTES) return null
        val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        return text.removePrefix("\uFEFF").replace("\r\n", "\n")
    }

    /**
     * [body] cut at level 1 and 2 ATX headings outside fenced code and HTML comment blocks; text before the first is
     * titled [fileName].
     */
    private fun split(body: String, fileName: String): List<Section> {
        val sections = ArrayList<Section>()
        var title = fileName
        val lines = ArrayList<String>()
        fun close() {
            sections += Section(title, lines.dropWhile { it.isBlank() }.joinToString("\n").trimEnd())
            lines.clear()
        }
        var fence: String? = null
        var comment = false
        for (line in body.split('\n')) {
            val open = fence
            // A fence can open on a list item's own line (`- ```sh`), but never closes on one.
            val marker = FENCE.find(line.trim().let { if (open == null) it.replace(LIST_MARKERS, "") else it })
            if (open != null) {
                if (marker != null && marker.groupValues[1].startsWith(open) && marker.groupValues[2].isBlank()) fence = null
            } else if (comment) {
                if ("-->" in line) comment = false
            } else if (marker != null && !(marker.groupValues[1][0] == '`' && '`' in marker.groupValues[2])) {
                fence = marker.groupValues[1]
            } else if (line.trimStart().startsWith("<!--") && "-->" !in line) {
                comment = true
            } else {
                val heading = HEADING.find(line)
                if (heading != null) {
                    close()
                    title = heading.groupValues[1].trim().replace(CLOSING_HASHES, "").trim().ifEmpty { fileName }
                    continue
                }
            }
            lines += line
        }
        close()
        return sections
    }

    /** Cursor's rule scope from the header of [raw]; Cursor writes `globs: *.ts`, which is not valid YAML. */
    private fun cursorHeader(raw: String): Map<String, String> {
        // The whole text at once: a span over several keys has no opening tag in the later values.
        val text = MarkdownChunker.stripPrivateSpans(raw)
        val yaml = MarkdownChunker.frontmatterOf(text)
        val header = HEADER.find(text)?.groupValues?.get(1) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((key, name) in CURSOR_KEYS) {
            val value = if (yaml.isNotEmpty()) {
                when (val v = yaml[key]) {
                    null -> ""
                    is List<*> -> v.filterNotNull().joinToString(", ")
                    else -> v.toString()
                }
            } else {
                // The value on the key's line, or the `- item` lines below it (`- *.ts` is not valid YAML either).
                Regex("^$key:[ \\t]*(.*(?:\\n[ \\t]*-[ \\t].*)*)$", RegexOption.MULTILINE).find(header)?.groupValues?.get(1)
                    .orEmpty().split('\n')
                    .mapIndexed { i, line -> if (i == 0) line.trim() else line.trim().removePrefix("-").trim() }
                    .map { it.removeSurrounding("\"").removeSurrounding("'") }
                    .filter { it.isNotEmpty() }.joinToString(", ")
            }.trim()
            if (value.isNotEmpty() && value != "null") out[name] = value
        }
        return out
    }

    private fun note(section: Section, sourceFile: String, cursor: Map<String, String>): String {
        val fm = LinkedHashMap<String, Any?>()
        fm["title"] = section.title
        fm["source"] = "rules-file"
        fm["source_file"] = sourceFile
        fm["type"] = "policy"
        fm["status"] = "provisional"
        fm[ReviewCauses.KEY] = ReviewCauses.IMPORT
        fm.putAll(cursor)
        fm["tags"] = listOf("rules-import")
        return frontmatterFences(fm) + section.body + "\n"
    }

    /** Lower-case letters and digits of any script, everything else as single dashes, at most [MAX_SLUG] chars. */
    private fun slug(text: String): String {
        val out = StringBuilder()
        text.lowercase().codePoints().forEach {
            if (Character.isLetterOrDigit(it)) out.appendCodePoint(it)
            else if (out.isNotEmpty() && out.last() != '-') out.append('-')
        }
        var cut = out.take(MAX_SLUG).toString()
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trim('-').ifEmpty { "section" }
    }

    /** [name], or `name-2`, `name-3`… when [used] already has it; the result is added to [used]. */
    private fun free(name: String, used: MutableSet<String>): String {
        var candidate = name
        var n = 2
        while (!used.add(candidate)) candidate = "$name-${n++}"
        return candidate
    }
}
