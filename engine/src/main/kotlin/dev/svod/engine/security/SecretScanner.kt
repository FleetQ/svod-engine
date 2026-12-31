package dev.svod.engine.security

/**
 * Scans note content for leaked secrets BEFORE it is committed, so a credential never enters
 * git history (where it would be permanent). Rules are deliberately **high-confidence** —
 * structurally unmistakable tokens — to keep a knowledge base of prose free of false alarms.
 *
 * Off by default; the lifecycle layer enables it via config.
 */
class SecretScanner(private val enabled: Boolean) {

    data class Finding(val rule: String, val line: Int)

    fun scan(content: String): List<Finding> {
        if (!enabled) return emptyList()
        val findings = mutableListOf<Finding>()
        val lines = content.lines()
        lines.forEachIndexed { i, line ->
            if (isPrivateKey(lines, i)) findings += Finding("private-key", i + 1)
            for (rule in RULES) {
                if (rule.pattern.containsMatchIn(line)) findings += Finding(rule.name, i + 1)
            }
        }
        return findings
    }

    /**
     * [content] with every recognised secret replaced by `[redacted:<rule-id>]`, also in JSON-escaped
     * form (a transcript is usually JSONL). Unchanged when disabled or when nothing matches.
     */
    fun redact(content: String): String {
        if (!enabled) return content
        // Keys first: a token rule must not cut a key body into pieces.
        return REDACTIONS.fold(redactPrivateKeys(content)) { text, rule ->
            var before = text
            var after = redactRule(before, rule)
            // Again until nothing matches: one `curl` can be followed by several passwords, and a pass takes only the first.
            while (after != before) {
                before = after
                after = redactRule(before, rule)
            }
            after
        }
    }

    private fun redactRule(text: String, rule: Rule): String = rule.pattern.replace(text) { m ->
        val marker = "[redacted:${rule.name}]"
        // A rule with a group replaces only that group (the value of an assignment).
        val value = if (m.groups.size > 1) m.groups[1] else null
        if (value == null) marker
        else m.value.replaceRange(value.range.first - m.range.first, value.range.last - m.range.first + 1, marker)
    }

    private fun redactPrivateKeys(content: String): String {
        val out = StringBuilder()
        var copied = 0
        for (header in PEM_BEGIN.findAll(content)) {
            if (header.range.first < copied) continue
            val end = keyEnd(content, header.range.last + 1) ?: continue
            out.append(content, copied, header.range.first).append("[redacted:private-key]")
            copied = end
        }
        return if (copied == 0) content else out.append(content, copied, content.length).toString()
    }

    /**
     * Where the key whose BEGIN marker ends at [from] stops, or null when no key follows. Walks by
     * hand (a repeated-group regex overflows the stack on a long body), with the thresholds of
     * [isPrivateKey].
     */
    private fun keyEnd(s: String, from: Int): Int? {
        var pos = from
        var end = from
        var headers = 0
        var chunks = 0
        var first = 0
        var total = 0
        var multiLine = false
        var wholeKey = false
        while (true) {
            // A gap without a newline is a key flattened to one line (`echo` of an unquoted variable).
            val gap = lineGap(s, pos)
            pos = gap.end
            if (chunks == 0) multiLine = multiLine || gap.realNewline
            if (chunks > 0) {
                val marker = endMarker(s, pos, anywhereInLine = gap.realNewline)
                if (marker != null && (multiLine || total >= 16)) return marker
            } else if (gap.newline) {
                // As many as [isPrivateKey] skips: more `Name: text` lines are a conversation, not a key.
                val pemHeader = if (headers < 3) PEM_HEADER_NAME.matchAt(s, pos) else null
                if (pemHeader != null) {
                    headers++
                    val headerEnd = lineEnd(s, pemHeader.range.last + 1)
                    // A quote closes the JSON string, and what follows is another field.
                    if (!gap.realNewline && '"' in s.substring(pos, headerEnd)) break
                    pos = headerEnd
                    continue
                }
            }
            var length = 0
            while (pos < s.length) {
                if (s[pos].isBase64()) {
                    pos++
                } else {
                    if (s[pos] != '\\') break
                    pos = (ESCAPED_BASE64.matchAt(s, pos) ?: break).range.last + 1
                }
                length++
            }
            if (length == 0) break
            val whole = endsLine(s, pos)
            // A short word followed by more text is prose, not the next line of a key.
            if (!whole && length < 16) break
            if (chunks == 0) first = length
            chunks++
            total += length
            if (whole && total >= 16) wholeKey = true
            end = pos
        }
        val isKey = if (multiLine) chunks >= 2 && first >= 40 else first >= 40 || wholeKey
        return if (isKey) end else null
    }

    /** Where the END marker at [from] stops; with [anywhereInLine], also one later on that line, as [isPrivateKey] accepts. */
    private fun endMarker(s: String, from: Int, anywhereInLine: Boolean): Int? {
        PEM_END.matchAt(s, from)?.let { return it.range.last + 1 }
        if (!anywhereInLine) return null
        return PEM_END.find(s.substring(from, lineEnd(s, from)))?.let { from + it.range.last + 1 }
    }

    private data class Gap(val end: Int, val newline: Boolean, val realNewline: Boolean)

    /** [gap], and after a line break also what a tool or a quote puts before each line ([LINE_PREFIX]). */
    private fun lineGap(s: String, from: Int): Gap {
        var found = gap(s, from)
        while (found.newline) {
            val prefix = LINE_PREFIX.matchAt(s, found.end) ?: break
            val next = gap(s, prefix.range.last + 1)
            found = Gap(next.end, true, found.realNewline || next.realNewline)
        }
        return found
    }

    /** The run of whitespace and escaped whitespace (`\n`, `\\n`, ...) starting at [from]. */
    private fun gap(s: String, from: Int): Gap {
        var pos = from
        var newline = false
        var real = false
        while (pos < s.length) {
            if (s[pos].isWhitespace()) {
                if (s[pos] == '\n' || s[pos] == '\r') real = true
                pos++
                continue
            }
            var next = pos
            while (next < s.length && s[next] == '\\') next++
            if (next == pos || next == s.length || s[next] !in "nrt") break
            if (s[next] != 't') newline = true
            pos = next + 1
        }
        return Gap(pos, newline || real, real)
    }

    /** Whether nothing but a line break, the end of a string or the END marker follows [from]. */
    private fun endsLine(s: String, from: Int): Boolean {
        var pos = from
        while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t')) pos++
        if (pos == s.length || s[pos] in "\r\n\"" || PEM_END.matchAt(s, pos) != null) return true
        var next = pos
        while (next < s.length && s[next] == '\\') next++
        return next > pos && next < s.length && s[next] in "nr\""
    }

    /** Where the line holding [from] ends: at a real or an escaped line break. */
    private fun lineEnd(s: String, from: Int): Int {
        var pos = from
        while (pos < s.length && s[pos] != '\n' && s[pos] != '\r') {
            if (s[pos] == '\\' && pos + 1 < s.length && s[pos + 1] in "nr") break
            pos++
        }
        return pos
    }

    private fun Char.isBase64(): Boolean = this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "+/="

    /**
     * A private key, not just its header: notes that discuss redaction quote the BEGIN line on its
     * own, and that alone must not block a write or quarantine a synced file. Counts as a key when
     * the BEGIN line at [i] is followed by key material — on the same line (inline PEM, or JSON with
     * escaped `\n`), or on the next lines as base64 that runs into the END line or spans at least two
     * full-width lines (a paste cut before its END). PEM headers (`Proc-Type:`, `DEK-Info:`) and the
     * blank line after them are skipped.
     */
    private fun isPrivateKey(lines: List<String>, i: Int): Boolean {
        val header = PEM_BEGIN.find(lines[i]) ?: return false
        val rest = lines[i].substring(header.range.last + 1)
        if (rest.isNotBlank()) {
            val inline = INLINE_BODY.find(rest) ?: return false
            return inline.groupValues[1].replace("\\n", "").length >= 16
        }
        var j = i + 1
        while (j < lines.size && j <= i + 3 && (PEM_HEADER.matches(lines[j].trim()) || lines[j].isBlank())) j++
        val body = generateSequence(j) { it + 1 }.takeWhile { it < lines.size && BASE64_LINE.matches(lines[it].trim()) }.toList()
        if (body.isEmpty()) return false
        val after = body.last() + 1
        if (after < lines.size && PEM_END.containsMatchIn(lines[after])) return true
        return body.size >= 2 && lines[body.first()].trim().length >= 40
    }

    private data class Rule(val name: String, val pattern: Regex)

    companion object {
        /** Disabled scanner (the engine default). */
        val OFF = SecretScanner(false)

        private const val KEY_KINDS = "(?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY"
        private val PEM_BEGIN = Regex("-----BEGIN $KEY_KINDS-----")
        private val PEM_END = Regex("-----END $KEY_KINDS-----")
        private val PEM_HEADER = Regex("[A-Za-z][A-Za-z0-9-]*: .*")
        private val BASE64_LINE = Regex("[A-Za-z0-9+/]+={0,2}")
        /** Key material right after the header on one line: base64 (with literal `\n` escapes) up to the END marker or the line's end. */
        private val INLINE_BODY = Regex("^(?:\\\\n|\\s)*([A-Za-z0-9+/=]+(?:\\\\n[A-Za-z0-9+/=]+)*)(?:\\\\n|\\s)*(?:-----END $KEY_KINDS-----|\"|$)")

        private val RULES = listOf(
            Rule("aws-access-key-id", Regex("\\bAKIA[0-9A-Z]{16}\\b")),
            Rule("github-token", Regex("\\bgh[pousr]_[A-Za-z0-9]{36,}\\b")),
            Rule("slack-token", Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b")),
            // The lookahead skips the all-X placeholder of Slack's documentation, also in lower case.
            Rule("slack-webhook", Regex("https://hooks\\.slack\\.com/services/T[A-Za-z0-9]+/B[A-Za-z0-9]+/(?![Xx]+\\b)[A-Za-z0-9]{20,}")),
            Rule("google-api-key", Regex("\\bAIza[0-9A-Za-z_\\-]{35}\\b")),
            Rule("jwt", Regex("\\beyJ[A-Za-z0-9_\\-]{8,}\\.eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\b")),
            Rule("private-key-assignment", Regex("(?i)(?:api[_-]?key|secret[_-]?key|access[_-]?token)\"?\\s*[:=]\\s*\"[A-Za-z0-9_\\-]{24,}\"")),
            // OpenAI project/service-account/admin keys, or the legacy form with the T3BlbkFJ marker; never sk-ant-.
            Rule("openai-api-key", Regex("\\bsk-(?:proj|svcacct|admin)-[A-Za-z0-9_\\-]{20,}|\\bsk-[A-Za-z0-9]{20}T3BlbkFJ[A-Za-z0-9]{20}\\b")),
            Rule("anthropic-api-key", Regex("\\bsk-ant-(?:api|admin)\\d{2}-[A-Za-z0-9_\\-]{32,}")),
            // Live secret and restricted keys only: sk_test_ and publishable pk_live_ keys are not blocked.
            Rule("stripe-live-key", Regex("\\b(?:sk|rk)_live_[A-Za-z0-9]{24,}\\b")),
            Rule("github-fine-grained-token", Regex("\\bgithub_pat_[A-Za-z0-9_]{50,}")),
            Rule("gitlab-token", Regex("\\bglpat-[A-Za-z0-9_\\-]{20,}")),
            Rule("npm-token", Regex("\\bnpm_[A-Za-z0-9]{36}\\b")),
            Rule("huggingface-token", Regex("\\bhf_[A-Za-z0-9]{34,}\\b")),
            Rule("sendgrid-api-key", Regex("\\bSG\\.[A-Za-z0-9_\\-]{22}\\.[A-Za-z0-9_\\-]{43}(?![A-Za-z0-9_\\-])")),
            Rule("discord-webhook", Regex("https://(?:canary\\.|ptb\\.)?discord(?:app)?\\.com/api/(?:v\\d+/)?webhooks/\\d{17,20}/[A-Za-z0-9_\\-]{60,}")),
            // Only a literal password of 8+ characters with a letter and a digit counts, so variables, placeholders
            // and words such as `password` do not block a note. The group makes redact replace the password alone.
            // The 500 bound keeps long lines cheap to scan. A backslash ends the password: in JSONL it starts `\n` or
            // `\"`. The double quote is written \x22 so that REDACTIONS does not rewrite the character classes: scan
            // and redact must agree here, or a redacted transcript is still refused. The user name may be a variable.
            // `***` in the password means it is masked, and `%NAME%` is a Windows variable.
            Rule("curl-user-password", Regex("\\bcurl(?:\\.exe)?\\s[^|]{0,500}?(?<=\\s)(?:-[A-Za-z]{0,8}u(?:\\s+|(?=\\\\*[\\x22']))|-u|--user(?:=|\\s+))(?:\\\\*[\\x22'])?[^\\s:\\x22'`<>]+:(?!//)(?!%\\w+%)(?![^\\s\\x22'`\\\\]*\\*{3})(?=[^\\s\\x22'`\\\\]*[0-9])(?=[^\\s\\x22'`\\\\]*[A-Za-z])([^\\s\\x22'`\\\\\\x24<>{}]{8,})(?=[\\x22'`\\\\\\s]|\\z)")),
        )

        private val PEM_HEADER_NAME = Regex("[A-Za-z][A-Za-z0-9-]*: ")
        /** `/`, `+` and `=` as JSON encoders may write them, at any escaping depth. */
        private val ESCAPED_BASE64 = Regex("""\\+(?:/|u00(?:2[bBfF]|3[dD]))""")
        /** Before a key line in a transcript: a file listing's line number, a `>` quote or a diff's `-` (`+` is base64). */
        private val LINE_PREFIX = Regex("""\d{1,6}(?:\u2192|\\+u2192|\t|\\+t)|>|-(?=-----END|[A-Za-z0-9+/])""")
        private val LEADING_BOUNDARY = Regex("""(^|\|)\\b""")
        /** A word boundary, or the end of a `\n`-style or `\u001b`-style escape or of a terminal color code (`[32m`). */
        private const val TOKEN_START =
            """(?:\b|(?<=\\[nrtbf])|(?<=\\u[0-9a-fA-F]{4})|(?<=[mK])(?<=\[[0-9;]{0,16}[mK]))"""

        /**
         * [RULES] widened for [redact]: a token may start at any [TOKEN_START], and the quotes of an
         * assignment may be backslash-escaped (only its value is grouped, so replaced). So may the
         * slashes of a URL. The reach of a `curl` is longer than in [RULES]: a marker can be longer than
         * the secret it replaces, and must not push a later password of the same command out of reach.
         */
        private val REDACTIONS = RULES.map { rule ->
            val source = rule.pattern.pattern
                .replace(LEADING_BOUNDARY) { it.groupValues[1] + TOKEN_START }
                .replace("\"", """\\*"""")
                .replace("""[A-Za-z0-9_\-]{24,}\\*"""", """([A-Za-z0-9_\-]{24,})\\*"""")
                .replace("/", """\\*/""")
                .replace("{0,500}", "{0,2000}")
            Rule(rule.name, Regex(source))
        }

        /** Every rule id [scan] can report, in the order it checks them (read by the docs test). */
        val RULE_NAMES: List<String> = listOf("private-key") + RULES.map { it.name }
    }
}
