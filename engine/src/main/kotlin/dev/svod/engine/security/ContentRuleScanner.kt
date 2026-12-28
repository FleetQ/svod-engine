package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig

/**
 * Operator-defined regex rules (`contentRules`) checked on an agent's MCP write, edit and remember.
 * A [Action.REJECT] match refuses the write; a [Action.REVIEW] match stores the note `provisional`
 * for a person's review. Matched text stays inside [Finding] (`internal`) and is never printed by it:
 * it only serves the "did this call add the match?" comparison.
 *
 * Patterns are trusted operator config: they run on every agent write, so a slow pattern slows writes.
 * Empty (off) by default.
 */
class ContentRuleScanner(private val rules: List<Rule>) {

    enum class Action { REJECT, REVIEW }

    data class Rule(val name: String, val regex: Regex, val action: Action, val paths: List<String>?) {
        /**
         * True when [paths] is null or [path] lies in one of its folders. Both sides are normalised the
         * way [dev.svod.engine.core.VaultPath] stores a note (`\` → `/`, outer slashes trimmed), so
         * `customers\acme.md` cannot slip past a `customers/` rule, and `customers` does not match
         * `customers-archive/`.
         */
        fun appliesTo(path: String): Boolean {
            val p = folders ?: return true
            val normalized = normalize(path)
            return p.any { f -> f.isEmpty() || normalized == f || normalized.startsWith("$f/") }
        }

        /** [paths] normalised once, not on every write. */
        private val folders: List<String>? = paths?.map { normalize(it) }
    }

    data class Finding(val rule: String, val action: Action, val line: Int, internal val value: String) {
        /** `rule (line N)`: what a tool result or audit entry may show; never the matched text. */
        fun report(): String = "$rule (line $line)"
        override fun toString(): String = "Finding(rule=$rule, action=$action, line=$line)"
    }

    val enabled: Boolean get() = rules.isNotEmpty()

    /** The names of the configured rules. */
    val ruleNames: Set<String> = rules.mapTo(HashSet()) { it.name }

    fun scan(path: String, content: String): List<Finding> {
        val active = rules.filter { it.appliesTo(path) }
        if (active.isEmpty()) return emptyList()
        val findings = mutableListOf<Finding>()
        content.lines().forEachIndexed { i, line ->
            for (r in active) r.regex.findAll(line).forEach { findings += Finding(r.name, r.action, i + 1, it.value) }
        }
        return findings
    }

    companion object {
        /** No rules (the default). */
        val OFF = ContentRuleScanner(emptyList())

        /** The same normalisation as VaultPath: `\` → `/`, leading and trailing slashes trimmed. */
        private fun normalize(path: String): String = path.trim().replace('\\', '/').trim('/')

        /** Compiles [settings]; assumes they passed [SvodConfig.validate]. */
        fun from(settings: List<SvodConfig.ContentRuleSettings>): ContentRuleScanner =
            if (settings.isEmpty()) OFF else ContentRuleScanner(
                settings.map { s ->
                    Rule(s.name, Regex(s.pattern), Action.valueOf(s.action.trim().uppercase()), s.paths)
                },
            )
    }
}
