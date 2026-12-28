package dev.svod.engine.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ReviewCausesTest {

    @Test
    fun `encode and parse round-trip without duplicates`() {
        val tokens = listOf("review-required", "content-rule:customer-ref", "personal-data:email", "review-required")
        val encoded = ReviewCauses.encode(tokens)
        assertEquals("review-required,content-rule:customer-ref,personal-data:email", encoded)
        assertEquals(tokens.distinct(), ReviewCauses.parse(encoded))
    }

    @Test
    fun `unknown and malformed tokens are dropped`() {
        val value = listOf(
            "bogus", "bogus:x", "content-rule", "requested:x", "content-rule:a b", "content-rule:<b>",
            "content-rule:" + "a".repeat(65), " requested", "import",
        ).joinToString(",")
        assertEquals(listOf("import"), ReviewCauses.parse(value))
    }

    @Test
    fun `a missing or non-text value gives an empty list`() {
        for (v in listOf(null, 3, true, listOf("requested"), "")) assertEquals(emptyList(), ReviewCauses.parse(v), "$v")
    }

    @Test
    fun `many rules stay on one line so the frontmatter can still be patched`() {
        val value = ReviewCauses.encode((1..30).map { "content-rule:rule-number-$it" })
        val note = frontmatterFences(mapOf("status" to "provisional", "review_cause" to value)) + "Body.\n"
        assertEquals(1, note.lines().count { "rule-number-" in it })
        assertNotNull(patchFrontmatter(note, mapOf("status" to "active"), setOf("review_cause")))
    }
}
