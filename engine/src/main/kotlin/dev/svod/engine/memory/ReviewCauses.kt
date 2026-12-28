package dev.svod.engine.memory

import dev.svod.engine.lifecycle.SvodConfig

/**
 * Why a note waits for review, as stored in the `review_cause` frontmatter line: fixed codes, some with a rule
 * name (`code:rule`), never matched text. One plain scalar without spaces, so [patchFrontmatter] can still
 * rewrite it and SnakeYAML never folds it.
 */
object ReviewCauses {

    const val KEY = "review_cause"

    const val REVIEW_REQUIRED = "review-required"
    const val REQUESTED = "requested"
    const val EXTRACTED = "extracted"
    const val UNCERTAIN = "uncertain"
    const val CONTRADICTION = "contradiction"
    const val NO_REPLACE = "no-replace"
    const val IMPORT = "import"

    /** These three take a rule name. */
    const val SELF_CONTAINMENT = "self-containment"
    const val PERSONAL_DATA = "personal-data"
    const val CONTENT_RULE = "content-rule"

    private val PLAIN = setOf(REVIEW_REQUIRED, REQUESTED, EXTRACTED, UNCERTAIN, CONTRADICTION, NO_REPLACE, IMPORT)
    private val WITH_RULE = setOf(SELF_CONTAINMENT, PERSONAL_DATA, CONTENT_RULE)
    private const val MAX_TOKENS = 50

    fun cause(code: String, rule: String): String = "$code:$rule"

    fun isKnown(token: String): Boolean {
        if (':' !in token) return token in PLAIN
        return token.substringBefore(':') in WITH_RULE && SvodConfig.CONTENT_RULE_NAME.matches(token.substringAfter(':'))
    }

    fun encode(tokens: Iterable<String>): String = tokens.distinct().joinToString(",")

    /** The known tokens of a frontmatter value, in stored order; empty for a missing or non-text value. */
    fun parse(value: Any?): List<String> =
        (value as? String)?.split(',')?.filter(::isKnown)?.distinct()?.take(MAX_TOKENS).orEmpty()
}
