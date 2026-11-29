package dev.svod.engine.memory

/**
 * Finds wording in a memory that only makes sense inside the conversation that wrote it, so `remember`
 * can flag it for review (`memory.selfContainmentCheck`): a relative time ("yesterday", "днес"), a
 * reference to the surrounding context ("as discussed above", "this session") or a leading pronoun
 * with nothing to point to ("They fixed it"). Borrowed from the self-containment step of MeMo
 * (arXiv 2605.15156), without the model: rules are deterministic and tuned for precision.
 *
 * A review aid, not a block: nothing is refused or rewritten.
 *
 * Fenced code, inline code and quoted text are skipped; a line that carries an absolute date is not
 * flagged for relative time, since the date anchors it.
 */
class SelfContainmentScanner(val enabled: Boolean) {

    data class Finding(val rule: String, val line: Int, val phrase: String) {
        fun report(): String = "$rule (line $line): '$phrase'"
    }

    fun scan(content: String): List<Finding> {
        if (!enabled) return emptyList()
        val findings = mutableListOf<Finding>()
        var inFence = false
        var firstLineSeen = false
        content.lines().forEachIndexed { i, raw ->
            val n = i + 1
            if (FENCE.containsMatchIn(raw)) { inFence = !inFence; firstLineSeen = true; return@forEachIndexed }
            if (inFence) return@forEachIndexed
            val line = blankSpans(raw)
            if (!firstLineSeen && raw.isNotBlank()) {
                firstLineSeen = true
                LEADING_PRONOUN.find(line)?.let { findings += Finding("leading-pronoun", n, it.groupValues[1]) }
            }
            if (!ABSOLUTE_DATE.containsMatchIn(line)) {
                RELATIVE_TIME.find(line)?.let { findings += Finding("relative-time", n, it.value) }
            }
            CONTEXT_REFERENCE.find(line)?.let { findings += Finding("context-reference", n, it.value) }
        }
        return findings
    }

    /** Inline code and quoted spans become spaces of the same length: a cited string is not the writer's own wording. */
    private fun blankSpans(line: String): String =
        SKIPPED_SPANS.fold(line) { acc, re -> re.replace(acc) { " ".repeat(it.value.length) } }

    companion object {
        /** Disabled scanner (the default). */
        val OFF = SelfContainmentScanner(false)

        private val FENCE = Regex("^\\s*(```|~~~)")

        private val SKIPPED_SPANS = listOf(
            Regex("`[^`\\n]*`"),
            Regex("\"[^\"\\n]*\""),
            // „…“ first: its closing “ is the opening mark of “…”.
            Regex("„[^“”\\n]*[“”]"),
            Regex("“[^”\\n]*”"),
            Regex("«[^»\\n]*»"),
        )

        private val ABSOLUTE_DATE = Regex("\\b\\d{4}-\\d{2}-\\d{2}(?=T|\\b)|\\b\\d{1,2}\\.\\d{1,2}\\.\\d{4}\\b")

        private fun words(vararg phrases: String): Regex =
            Regex("(?iU)\\b(?:" + phrases.joinToString("|") { it.replace(" ", "\\s+") } + ")\\b")

        private val RELATIVE_TIME = words(
            "yesterday", "today", "tomorrow", "tonight", "last night", "this morning", "this afternoon",
            "this evening", "last week", "next week", "earlier today", "just now",
            "вчера", "днес", "утре", "довечера", "снощи", "тази сутрин", "тази вечер", "миналата седмица",
            "следващата седмица", "онзи ден", "преди малко", "току-що",
        )

        private val CONTEXT_REFERENCE = words(
            "as (?:mentioned|discussed|noted|described) (?:above|earlier|before)", "see above", "mentioned above",
            "(?:this|that) (?:conversation|session|chat|thread)", "earlier in (?:this|the) (?:conversation|session|chat)",
            "the previous (?:message|answer|reply|turn)",
            "горното", "по-горе", "гореспоменат\\w*", "гореописан\\w*", "както (?:казахме|обсъдихме|споменахме)",
            "този разговор", "тази сесия", "този чат", "предишното съобщение",
        )

        private val LEADING_PRONOUN = Regex(
            // English pronouns are case-sensitive so the acronym "IT" is not "it".
            "(?U)^[\\s#>*-]*([Ii]t|[Tt]hey|[Hh]e|[Ss]he|(?i:то|той|тя|те|това)|(?:[Tt]his|[Tt]hat)(?=\\s+(?:is|was|will|would|should|fixed|fixes|broke|breaks|means|works|worked)\\b))\\b",
        )
    }
}
