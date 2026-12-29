package dev.svod.engine.mcp

import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `folder` on `search` and `context_pack`, matched on whole path segments. */
class FolderRecallTest {

    private fun paths(r: ToolResult, key: String): Set<String> {
        assertEquals("ok", r.status, "$r")
        return r.data[key]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet()
    }

    private suspend fun McpFixture.seed() {
        val fm = "---\ntype: fact\nfiles:\n  - src/a.kt\n---\n"
        tools.write(write, "notes/app/one.md", "${fm}walrus one [[notes/app-two/two.md]] [[notes/app/linked.md]]", null)
        tools.write(write, "notes/app/sub/deep.md", "${fm}walrus deep", null)
        tools.write(write, "notes/app/linked.md", "gardening", null)
        tools.write(write, "notes/app-two/two.md", "${fm}walrus two", null)
        index.reconcileNow()
    }

    private val expected = setOf("notes/app/one.md", "notes/app/sub/deep.md")
    private val q = SearchQuery("walrus", limit = 50)

    @Test
    fun `folder matches whole segments in search and context_pack`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed()
            for (folder in listOf("notes/app", "notes/app/")) {
                assertEquals(expected, paths(fx.tools.search(fx.read, q, folder = folder), "hits"))
                assertEquals(expected, paths(fx.tools.contextPack(fx.read, q, 4000, folder = folder), "blocks"))
            }
        }
    }

    @Test
    fun `folder works with a blank query, enumerate, file and asOf`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed()
            val all = expected + "notes/app/linked.md"
            assertEquals(all, paths(fx.tools.search(fx.read, SearchQuery("", limit = 50), folder = "notes/app"), "hits"))
            assertEquals(all, paths(fx.tools.contextPack(fx.read, SearchQuery("", limit = 50), 4000, folder = "notes/app"), "blocks"))
            assertEquals(all, paths(fx.tools.contextPack(fx.read, SearchQuery(""), 4000, enumerate = true, folder = "notes/app"), "blocks"))
            val byFile = SearchQuery("", SearchFilters(file = "src/a.kt"), limit = 50)
            assertEquals(expected, paths(fx.tools.contextPack(fx.read, byFile, 4000, folder = "notes/app"), "blocks"))
            val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
            assertEquals(expected, paths(fx.tools.search(fx.read, q, asOf = today, folder = "notes/app"), "hits"))
            assertEquals(expected, paths(fx.tools.contextPack(fx.read, q, 4000, asOf = today, folder = "notes/app"), "blocks"))
        }
    }

    @Test
    fun `with pathPrefix the narrower one wins and two that do not overlap are refused`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed()
            fun withPrefix(p: String) = SearchQuery("walrus", SearchFilters(pathPrefix = p), limit = 50)
            val deep = setOf("notes/app/sub/deep.md")
            assertEquals(deep, paths(fx.tools.search(fx.read, withPrefix("notes/app/sub/"), folder = "notes/app"), "hits"))
            assertEquals(deep, paths(fx.tools.search(fx.read, withPrefix("notes/"), folder = "notes/app/sub"), "hits"))
            assertEquals("bad_request", fx.tools.search(fx.read, withPrefix("notes/app-two/"), folder = "notes/app").status)
            assertEquals("bad_request", fx.tools.contextPack(fx.read, withPrefix("other/"), 4000, folder = "notes/app").status)
        }
    }

    /** The rule in docs/project-notes-for-agents.md: classification covers the vault, so the subject names the repository. */
    @Test
    fun `a subject that names the repository keeps two project folders apart`(): Unit = runBlocking {
        McpFixture().use { fx ->
            suspend fun deploy(repo: String, subject: String) = fx.tools.remember(
                fx.write.copy(requireReview = false), "1. Build $repo\n2. Push", "procedure", subject, null, null, "active", "memory/$repo", null,
            ).also { fx.index.waitIdle() }
            deploy("shop", "shop deploy")
            assertEquals(null, deploy("cart", "cart deploy").data["superseded"])
            for (repo in listOf("shop", "cart")) {
                assertEquals(1, paths(fx.tools.search(fx.read, SearchQuery("build"), folder = "memory/$repo"), "hits").size, repo)
            }
            // A shared subject crosses folders.
            deploy("one", "deploy")
            assertTrue(deploy("two", "deploy").data["superseded"]!!.jsonPrimitive.content.startsWith("memory/one/"))
        }
    }

    @Test
    fun `an invalid folder is refused`(): Unit = runBlocking {
        McpFixture().use { fx ->
            for (folder in listOf("../x", "/", ".trash", "a//b")) {
                assertEquals("bad_request", fx.tools.search(fx.read, q, folder = folder).status, folder)
                assertEquals("bad_request", fx.tools.contextPack(fx.read, q, 4000, folder = folder).status, folder)
            }
        }
    }

    @Test
    fun `graph expansion stays inside the folder`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed()
            val inside = paths(fx.tools.contextPack(fx.read, q, 4000, graphExpand = true, folder = "notes/app"), "blocks")
            assertEquals(expected + "notes/app/linked.md", inside)
            // The narrower pathPrefix bounds the neighbours too.
            val one = SearchQuery("walrus", SearchFilters(pathPrefix = "notes/app/one"), limit = 50)
            assertEquals(
                setOf("notes/app/one.md"),
                paths(fx.tools.contextPack(fx.read, one, 4000, graphExpand = true, folder = "notes/app"), "blocks"),
            )
            val free = paths(fx.tools.contextPack(fx.read, q, 4000, graphExpand = true), "blocks")
            assertTrue("notes/app-two/two.md" in free)
        }
    }
}
