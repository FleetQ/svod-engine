package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** The `file` filter matches the repo-relative paths a note's frontmatter `files` lists. */
class FileFilterTest {

    private fun paths(r: SearchResult) = r.hits.map { it.path }.toSet()

    @Test
    fun `file filter matches exact paths and folders of the frontmatter files list`() {
        IndexFixture.create().use { fx ->
            val long = "x".repeat(40_000)
            runBlocking {
                fx.seed("a.md", "---\nfiles: [src/A.kt, docs/x.md]\n---\n# A\ncommon alpha")
                fx.seed("b.md", "---\nfiles: src/A.kts\n---\n# B\ncommon beta")
                fx.seed("c.md", "---\nfiles: ['src\\sub\\C.kt', /abs/A.kt, ../up.kt, $long]\n---\n# C\ncommon gamma")
                fx.seed("d.md", "# D\ncommon delta mentions src/A.kt")
            }
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                fun q(file: String, text: String = "") =
                    paths(idx.search(SearchQuery(text, SearchFilters(file = file), SearchMode.HYBRID, limit = 50)))

                assertEquals(setOf("a.md"), q("src/A.kt"))
                assertEquals(setOf("a.md"), q("./src/A.kt"))
                assertEquals(setOf("a.md"), q("src\\A.kt"))
                assertEquals(setOf("a.md"), q("src//A.kt", "common"))
                assertEquals(setOf("b.md"), q("src/A.kts"))
                assertEquals(setOf("a.md", "b.md", "c.md"), q("src/"))
                assertEquals(setOf("c.md"), q("src/sub/"))
                assertEquals(setOf("c.md"), q("src/sub/C.kt"), "the valid entry of a list with invalid ones is indexed")
                assertEquals(emptySet(), q("src/a.kt"), "matching is case-sensitive")
                assertEquals(emptySet(), q("/abs/A.kt"))
                assertEquals(listOf("a.md"), idx.enumerate(SearchFilters(file = "docs/x.md")))
            }
        }
    }
}
