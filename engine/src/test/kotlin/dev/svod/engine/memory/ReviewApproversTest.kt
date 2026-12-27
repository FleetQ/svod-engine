package dev.svod.engine.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `memory.approvers`: which folder rule covers a note and who may decide it. */
class ReviewApproversTest {

    @Test
    fun `an empty map restricts nothing`() {
        val r = ReviewApprovers(emptyMap())
        assertNull(r.approversOf("security/x.md"))
        assertTrue(r.mayReview("security/x.md", "anyone", admin = false))
    }

    @Test
    fun `a folder covers whole segments only, with or without a trailing slash`() {
        for (key in listOf("security", "security/")) {
            val r = ReviewApprovers(mapOf(key to listOf("maria")))
            assertEquals(listOf("maria"), r.approversOf("security/x.md"), key)
            assertEquals(listOf("maria"), r.approversOf("security/deep/x.md"), key)
            assertNull(r.approversOf("security-archive/x.md"), key)
            assertNull(r.approversOf("notes/security/x.md"), key)
        }
    }

    @Test
    fun `the most specific folder wins and does not inherit`() {
        val r = ReviewApprovers(mapOf("security" to listOf("maria"), "security/keys" to listOf("ivan")))
        assertEquals(listOf("ivan"), r.approversOf("security/keys/x.md"))
        assertFalse(r.mayReview("security/keys/x.md", "maria", admin = false))
        assertEquals(listOf("maria"), r.approversOf("security/x.md"))
    }

    @Test
    fun `other spellings of a path are covered`() {
        val r = ReviewApprovers(mapOf("Security" to listOf("maria")))
        for (path in listOf("/security/x.md", "security\\x.md", "SECURITY/x.md", "Security/x.md")) {
            assertEquals(listOf("maria"), r.approversOf(path), path)
        }
    }

    @Test
    fun `composed and decomposed letters name the same folder`() {
        val composed = "caf\u00e9"
        val decomposed = "cafe\u0301"
        for ((key, folder) in listOf(composed to decomposed, decomposed to composed)) {
            val r = ReviewApprovers(mapOf(key to listOf("maria")))
            assertFalse(r.mayReview("$folder/x.md", "ivan", admin = false))
            assertTrue(r.mayReview("$folder/x.md", "maria", admin = false))
        }
    }

    @Test
    fun `named users and admins may review`() {
        val r = ReviewApprovers(mapOf("security" to listOf("maria")))
        assertTrue(r.mayReview("security/x.md", "maria", admin = false))
        assertTrue(r.mayReview("security/x.md", "boss", admin = true))
        assertFalse(r.mayReview("security/x.md", "ivan", admin = false))
        assertTrue(r.mayReview("memory/x.md", "ivan", admin = false))
    }
}
