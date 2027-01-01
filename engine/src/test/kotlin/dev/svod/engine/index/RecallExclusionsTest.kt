package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [RecallExclusions] says per note why default recall leaves it out. It restates
 * `LuceneIndex.buildFilter`, so the parity test compares the two over the same vault.
 */
class RecallExclusionsTest {

    private val now = 1_800_000_000L

    private fun reasons(path: String, content: String, includeMessy: Boolean = false) =
        RecallExclusions.of(path, MarkdownChunker.parse(content), includeMessy, now)

    private fun fm(vararg lines: String) = "---\n${lines.joinToString("\n")}\n---\n# T\npelican\n"

    @Test
    fun `each reason is named on its own`() {
        assertEquals(listOf("private"), reasons("a.md", fm("private: true")))
        assertEquals(listOf("session"), reasons("messy/sessions/s.md", "# S"))
        assertEquals(listOf("messy"), reasons("messy/draft.md", "# D"))
        assertEquals(listOf("revoked"), reasons("a.md", fm("status: Revoked")))
        assertEquals(listOf("superseded"), reasons("a.md", fm("superseded_by: b.md")))
        assertEquals(listOf("superseded"), reasons("a.md", fm("supersededBy: b.md")))
        assertEquals(listOf("expired"), reasons("a.md", fm("expires_at: 2000-01-01")))
        assertEquals(listOf("provisional"), reasons("a.md", fm("status: provisional")))
    }

    @Test
    fun `several reasons come in a fixed order`() {
        val all = fm("private: true", "status: revoked", "superseded_by: b.md", "expires_at: 2000-01-01")
        assertEquals(listOf("private", "messy", "revoked", "superseded", "expired"), reasons("messy/a.md", all))
        // A session path is named as a session only, not also as a draft.
        assertEquals(
            listOf("private", "session", "superseded", "expired", "provisional"),
            reasons("messy/sessions/a.md", fm("private: true", "status: provisional", "superseded_by: b.md", "expires_at: 2000-01-01")),
        )
    }

    @Test
    fun `plain, active, needs-review and not yet expired notes have no reason`() {
        assertEquals(emptyList(), reasons("a.md", "# Plain"))
        assertEquals(emptyList(), reasons("a.md", fm("status: active")))
        assertEquals(emptyList(), reasons("a.md", fm("needs-review: true")))
        assertEquals(emptyList(), reasons("a.md", fm("expires_at: ${now + 1}")))
        assertEquals(emptyList(), reasons("messy/draft.md", "# D", includeMessy = true))
        assertEquals(listOf("session"), reasons("messy/sessions/s.md", "# S", includeMessy = true))
    }

    @Test
    fun `expiry exactly at now counts as expired`() {
        assertEquals(listOf("expired"), reasons("a.md", fm("expires_at: $now")))
    }

    @Test
    fun `notes with no reason are the notes default recall enumerates`() {
        val notes = mapOf(
            "plain.md" to "# Plain\npelican",
            "active.md" to fm("status: active"),
            "review.md" to fm("needs-review: true"),
            "future.md" to fm("expires_at: 2999-01-01"),
            "private.md" to fm("private: true"),
            "messy/sessions/s.md" to "# S\npelican",
            "messy/draft.md" to "# D\npelican",
            "revoked.md" to fm("status: revoked"),
            "superseded.md" to fm("superseded_by: plain.md"),
            "expired.md" to fm("expires_at: 2000-01-01"),
            "provisional.md" to fm("status: provisional"),
        )
        IndexFixture.create().use { fx ->
            runBlocking<Unit> { notes.forEach { (path, content) -> fx.seed(path, content) } }

            fun check(idx: IndexService) {
                val unflagged = notes.filter { (path, content) ->
                    RecallExclusions.of(path, MarkdownChunker.parse(content), idx.includesMessyInRecall, System.currentTimeMillis() / 1000).isEmpty()
                }.keys
                val enumerated = idx.enumerate(SearchFilters(), 100).toSet()
                assertTrue("plain.md" in enumerated, "the index holds the seeded notes")
                assertEquals(unflagged, enumerated, "includeMessyInRecall=${idx.includesMessyInRecall}")
            }

            fx.newIndex(FakeEmbedder("f")).use { check(it) }
            IndexService(fx.root, fx.indexDir, FakeEmbedder("f"), includeMessyInRecall = true).start().use { check(it) }
        }
    }
}
