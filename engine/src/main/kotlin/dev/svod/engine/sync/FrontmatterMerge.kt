package dev.svod.engine.sync

import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator
import org.eclipse.jgit.merge.MergeAlgorithm
import org.eclipse.jgit.merge.MergeFormatter
import dev.svod.engine.index.MarkdownChunker
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.Constructor
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.resolver.Resolver
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8

/**
 * A structured, frontmatter-aware 3-way merge for markdown notes.
 *
 * - **YAML frontmatter** is merged at the key level (not line by line): a key changed on only
 *   one side takes that side; both sides to the same value is fine; tag-style lists union;
 *   a scalar changed differently on both sides is a real conflict.
 * - **The body** is merged with git's own 3-way line algorithm (jgit `MergeAlgorithm`). Only when
 *   that reports a conflict, the body is merged again section by section (sections split at ATX `#`
 *   headings outside fenced code blocks): a section changed on one side takes that side, a section
 *   changed on both sides is line-merged on its own, and new sections from both sides are kept
 *   (ours first). Two machines that add or edit different sections at the same spot then merge
 *   cleanly. Duplicate headings, a section deleted on one side and changed on the other, a base
 *   section missing from both sides (e.g. its heading renamed or demoted on one side while the other
 *   side deleted it), sections reordered on theirs side (the merge keeps ours' order), and
 *   overlapping edits inside one section stay conflicts. A note whose frontmatter is not a YAML map on
 *   any side, or one created on both sides with no common base, gets no section retry (line merge
 *   only, as before).
 *
 * Conflicts are *surfaced*, never auto-resolved: a `Conflict` carries base/ours/theirs so a
 * 3-way merge UI (or an agent) can resolve it. Clean merges are deterministic.
 *
 * A merged frontmatter block is re-serialized from the merged map, so YAML comments and the original
 * quoting are lost on a two-sided merge. Key order (ours first, then keys only theirs added) and the
 * text of unquoted dates and instants are kept.
 */
object FrontmatterMerge {

    sealed interface Outcome {
        data class Merged(val content: String) : Outcome
        data class Conflict(val reasons: List<String>, val base: String, val ours: String, val theirs: String) : Outcome
    }

    fun merge(base: String?, ours: String, theirs: String): Outcome {
        val b = Doc.parse(base ?: "")
        val o = Doc.parse(ours)
        val t = Doc.parse(theirs)

        val reasons = mutableListOf<String>()
        val mergedFm = mergeFrontmatter(b.fm, o.fm, t.fm, reasons)
        // Malformed frontmatter keeps today's whole-text handling: no section-level retry. Neither does a note
        // created on both sides (no base): with no common ancestor every section would look "added" on its
        // side, and two unrelated notes at one path would be silently concatenated instead of surfaced.
        val sectionRetry = base != null && !(b.malformedFm || o.malformedFm || t.malformedFm)
        val mergedBody = mergeBody(b.body, o.body, t.body, reasons, sectionRetry)

        if (reasons.isNotEmpty() || mergedBody == null) {
            return Outcome.Conflict(reasons.ifEmpty { listOf("body conflict") }, base ?: "", ours, theirs)
        }
        val head = if (mergedFm == null || mergedFm.isEmpty()) "" else serializeFrontmatter(mergedFm)
        val merged = head + mergedBody
        // An unreadable block is body text here, so a new header above it would make a private note public.
        fun privateAsBody(text: String, doc: Doc) =
            MarkdownChunker.isPrivateByLineOnly(text) || (doc.malformedFm && MarkdownChunker.isPrivateNote(text))
        // Each side may also drop a different spelling of the key (`private`, `Private`) and still be private itself.
        val bothPrivate = MarkdownChunker.isPrivateNote(ours) && MarkdownChunker.isPrivateNote(theirs)
        if ((bothPrivate || privateAsBody(ours, o) || privateAsBody(theirs, t)) && !MarkdownChunker.isPrivateNote(merged)) {
            return Outcome.Conflict(listOf("the frontmatter of a private note cannot be merged by key"), base ?: "", ours, theirs)
        }
        return Outcome.Merged(merged)
    }

    // ---- frontmatter (key-level) ----

    private fun mergeFrontmatter(
        base: Map<String, Any?>?,
        ours: Map<String, Any?>?,
        theirs: Map<String, Any?>?,
        reasons: MutableList<String>,
    ): Map<String, Any?>? {
        if (base == null && ours == null && theirs == null) return null
        val b = base ?: emptyMap()
        val o = ours ?: emptyMap()
        val t = theirs ?: emptyMap()

        val absent = Any() // sentinel for "key not present"
        val merged = LinkedHashMap<String, Any?>()
        for (key in LinkedHashSet(o.keys + t.keys + b.keys)) {
            val bv = if (b.containsKey(key)) b[key] else absent
            val ov = if (o.containsKey(key)) o[key] else absent
            val tv = if (t.containsKey(key)) t[key] else absent

            val chosen: Any? = when {
                eq(ov, tv) -> ov                 // both sides agree (incl. both removed)
                eq(ov, bv) -> tv                 // ours unchanged → take theirs
                eq(tv, bv) -> ov                 // theirs unchanged → take ours
                ov is List<*> && tv is List<*> -> unionLists(ov, tv) // both changed lists → union
                else -> { reasons += "frontmatter key '$key' changed on both sides"; absent }
            }
            if (chosen !== absent) merged[key] = chosen
        }
        return merged
    }

    private fun eq(a: Any?, b: Any?): Boolean = a == b

    private fun unionLists(a: List<*>, b: List<*>): List<Any?> {
        val out = LinkedHashSet<Any?>()
        out.addAll(a); out.addAll(b)
        return out.toList()
    }

    private fun serializeFrontmatter(fm: Map<String, Any?>): String = yaml().dump(fm).trimEnd('\n').let { "---\n$it\n---\n" }

    /**
     * SnakeYAML's default resolver loads an unquoted `2026-09-01` as a Date and dumps it back as
     * `2026-09-01T00:00:00Z`, so a merge rewrote dates neither side changed. Without the implicit
     * timestamp resolver both load and dump see a plain string, written back unquoted as it was.
     */
    private class NoTimestampResolver : Resolver() {
        override fun addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, Resolver.BOOL, "yYnNtTfFoO")
            addImplicitResolver(Tag.INT, Resolver.INT, "-+0123456789")
            addImplicitResolver(Tag.FLOAT, Resolver.FLOAT, "-+0123456789.")
            addImplicitResolver(Tag.MERGE, Resolver.MERGE, "<")
            addImplicitResolver(Tag.NULL, Resolver.NULL, "~nN\u0000")
            addImplicitResolver(Tag.NULL, Resolver.EMPTY, null)
            addImplicitResolver(Tag.YAML, Resolver.YAML, "!&*")
        }
    }

    private fun yaml(): Yaml {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
            isAllowUnicode = true // emit Cyrillic/UTF-8 literally, not \uXXXX
        }
        val loader = LoaderOptions()
        return Yaml(Constructor(loader), Representer(options), options, loader, NoTimestampResolver())
    }

    // ---- body (line-level, git's algorithm) ----

    private fun mergeBody(
        base: String,
        ours: String,
        theirs: String,
        reasons: MutableList<String>,
        sectionRetry: Boolean,
    ): String? {
        val merged = lineMerge(base, ours, theirs) ?: if (sectionRetry) mergeSections(base, ours, theirs) else null
        if (merged == null) reasons += "body has conflicting line edits"
        return merged
    }

    /** git's 3-way line merge; null when it reports a conflict. */
    private fun lineMerge(base: String, ours: String, theirs: String): String? {
        val result = MergeAlgorithm().merge(
            RawTextComparator.DEFAULT,
            RawText(base.toByteArray(UTF_8)),
            RawText(ours.toByteArray(UTF_8)),
            RawText(theirs.toByteArray(UTF_8)),
        )
        if (result.containsConflicts()) return null
        val out = ByteArrayOutputStream()
        MergeFormatter().formatMerge(out, result, "base", "ours", "theirs", UTF_8)
        return out.toString(UTF_8)
    }

    // ---- body (section-level retry after a line-merge conflict) ----

    /** A body section: [key] is "" for the preamble, else the heading line with trailing whitespace trimmed. */
    private data class Section(val key: String, val text: String)

    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
    private val CODE_FENCE = Regex("^(`{3,}|~{3,})(.*)$")

    /** Splits a body at ATX headings outside fenced code blocks. Joining the texts gives back [body] exactly. */
    private fun splitSections(body: String): List<Section> {
        val sections = mutableListOf<Section>()
        var key = ""
        val current = StringBuilder()
        // The open fence run (e.g. "```" or "~~~~"); it closes only on a run of the same character at least
        // as long with nothing after it (CommonMark), so a "~~~" or shorter "```" inside the block stays code.
        var fence: String? = null
        var start = 0
        while (start < body.length) {
            val nl = body.indexOf('\n', start)
            val end = if (nl < 0) body.length else nl + 1
            val line = body.substring(start, end)
            val bare = line.trimEnd('\n', '\r')
            val mark = CODE_FENCE.find(bare.trimStart())
            val open = fence
            if (open != null) {
                if (mark != null && mark.groupValues[1][0] == open[0] && mark.groupValues[1].length >= open.length &&
                    mark.groupValues[2].isBlank()
                ) fence = null
            } else if (mark != null && !(mark.groupValues[1][0] == '`' && '`' in mark.groupValues[2])) {
                fence = mark.groupValues[1]
            } else if (HEADING.matches(bare)) {
                sections += Section(key, current.toString())
                current.setLength(0)
                key = bare.trimEnd()
            }
            current.append(line)
            start = end
        }
        sections += Section(key, current.toString())
        return sections
    }

    /**
     * Merges [base]/[ours]/[theirs] section by section with the same three-way rule as the frontmatter.
     * Returns null (keep the conflict) on duplicate headings, a section changed on both sides whose
     * lines still conflict, a section deleted on one side and changed on the other, a base section
     * missing from both sides (deleted on both, or renamed/demoted on one side and deleted on the other),
     * or shared sections whose order theirs changed differently from ours.
     */
    private fun mergeSections(base: String, ours: String, theirs: String): String? {
        val bs = splitSections(base)
        val os = splitSections(ours)
        val ts = splitSections(theirs)
        for (list in listOf(bs, os, ts)) {
            if (list.map { it.key }.toSet().size != list.size) return null
        }
        val b = bs.associate { it.key to it.text }
        val o = os.associate { it.key to it.text }
        val t = ts.associate { it.key to it.text }
        // A base section missing from both sides may have been renamed, demoted or split on one side and
        // deleted on the other; matching by key would then silently undo the deletion. Keep the conflict.
        if (b.keys.any { it !in o && it !in t }) return null
        // The output follows ours' order, so a reorder made only on theirs side would be silently dropped.
        val common = { list: List<Section> -> list.map { it.key }.filter { it in b && it in o && it in t } }
        val theirsOrder = common(ts)
        if (theirsOrder != common(os) && theirsOrder != common(bs)) return null

        val merged = LinkedHashMap<String, String>()
        for (key in LinkedHashSet(os.map { it.key } + ts.map { it.key } + bs.map { it.key })) {
            val bv = b[key]
            val ov = o[key]
            val tv = t[key]
            val chosen: String? = when {
                ov == tv -> ov
                ov == bv -> tv
                tv == bv -> ov
                ov == null || tv == null -> return null // deleted on one side, changed on the other
                else -> lineMerge(bv ?: "", ov, tv) ?: return null
            }
            if (chosen != null) merged[key] = chosen
        }

        // Order: ours' order (minus dropped sections), then each section only theirs added, placed after
        // the nearest earlier theirs section already in the output (past any sections only ours added).
        // The preamble ("") is on every side and always first, so every later theirs section has an anchor.
        val oursAdded = os.map { it.key }.filter { it !in b && it !in t }.toSet()
        val order = os.map { it.key }.filter { it in merged }.toMutableList()
        val theirsKeys = ts.map { it.key }
        for ((i, key) in theirsKeys.withIndex()) {
            if (key in order || key !in merged) continue
            val anchor = (i - 1 downTo 0).asSequence().map { theirsKeys[it] }.firstOrNull { it in order } ?: ""
            var at = order.indexOf(anchor) + 1
            while (at < order.size && order[at] in oursAdded) at++
            order.add(at, key)
        }

        val eol = if ("\r\n" in ours) "\r\n" else "\n"
        val out = StringBuilder()
        for (key in order) {
            val text = merged.getValue(key)
            if (text.isEmpty()) continue
            if (out.isNotEmpty() && !out.endsWith("\n")) out.append(eol)
            out.append(text)
        }
        return out.toString()
    }

    /** A parsed note: optional frontmatter map + body. */
    private data class Doc(val fm: Map<String, Any?>?, val body: String, val malformedFm: Boolean = false) {
        companion object {
            private val FENCE = Regex("^\\uFEFF?---\\r?\\n(.*?)\\r?\\n---\\r?\\n?", RegexOption.DOT_MATCHES_ALL)

            @Suppress("UNCHECKED_CAST")
            fun parse(text: String): Doc {
                val m = FENCE.find(text) ?: return Doc(null, text)
                val block = m.groupValues[1]
                val fm = try {
                    if (block.isBlank()) emptyMap<String, Any?>() else yaml().load<Any?>(block)
                } catch (_: Exception) {
                    null
                }
                // Malformed, or valid YAML that is not a map with text keys (a plain line, a list, only a heading,
                // which YAML reads as a comment) → treat whole thing as body
                if (fm !is Map<*, *> || fm.keys.any { it !is String }) return Doc(null, text, malformedFm = true)
                return Doc(fm as Map<String, Any?>, text.substring(m.range.last + 1))
            }
        }
    }
}
