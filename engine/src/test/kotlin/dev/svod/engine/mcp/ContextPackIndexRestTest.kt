package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `context_pack` with `indexRest`: the matching notes that did not fit, as path and title. */
class ContextPackIndexRestTest {

    private val author = Author("ui", "ui@svod.local")
    private val filler = "walrus " + "lorem ".repeat(60)

    private suspend fun McpFixture.seed(count: Int, body: (Int) -> String = { "# Note $it\n$filler$it" }) {
        val files = (1..count).associate { "n/%04d.md".format(it) to body(it) }
        engine.writeGuarded(files, files.keys.associateWith { null }, author, "seed")
        index.reconcileNow()
    }

    private fun paths(r: ToolResult, key: String) = r.data[key]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
    private fun int(r: ToolResult, key: String) = r.data[key]!!.jsonPrimitive.int
    private val q = SearchQuery("walrus", limit = 50)

    @Test
    fun `without indexRest the fields are absent and blocks are the same with it`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(12)
            val plain = fx.tools.contextPack(fx.read, q, 300)
            val rest = fx.tools.contextPack(fx.read, q, 300, indexRest = true)
            assertNull(plain.data["index"])
            assertNull(plain.data["indexOmitted"])
            assertEquals(plain.data["blocks"], rest.data["blocks"])
            assertTrue(int(rest, "estimatedTokens") <= 300)
            val listed = paths(rest, "index")
            assertTrue(listed.isNotEmpty())
            assertEquals(12, listed.size + int(rest, "indexOmitted") + paths(rest, "blocks").size)
            assertTrue(listed.none { it in paths(rest, "blocks") })
            val first = rest.data["index"]!!.jsonArray.first().jsonObject
            assertTrue(first["title"]!!.jsonPrimitive.content.startsWith("Note "))
            assertNull(rest.data["indexCapped"])
        }
    }

    @Test
    fun `a long title is not cut inside an emoji`(): Unit = runBlocking {
        McpFixture().use { fx ->
            // With one letter in front, the cut at 120 falls inside an emoji.
            fx.seed(12) { "# x${"😀".repeat(100)}\n$filler$it" }
            val titles = fx.tools.contextPack(fx.read, q, 1500, indexRest = true).data["index"]!!.jsonArray
                .map { it.jsonObject["title"]!!.jsonPrimitive.content }
            assertEquals(setOf("x" + "😀".repeat(59)), titles.toSet())
        }
    }

    @Test
    fun `matches beyond the retrieved hits are counted`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(80)
            val r = fx.tools.contextPack(fx.read, q, 600, indexRest = true)
            assertEquals(80, paths(r, "index").size + int(r, "indexOmitted") + paths(r, "blocks").size)
            assertTrue(int(r, "estimatedTokens") <= 600)
        }
    }

    @Test
    fun `asOf lists the notes of that commit`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(8)
            val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
            val r = fx.tools.contextPack(fx.read, q, 200, asOf = today, indexRest = true)
            assertEquals(8, paths(r, "index").size + int(r, "indexOmitted") + paths(r, "blocks").size)
        }
    }

    @Test
    fun `enumerate with indexRest keeps one budget, without it the budget is ignored`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(10) { "---\ntype: policy\n---\n# Rule $it\n$filler$it" }
            val query = SearchQuery("", SearchFilters(type = "policy"))
            val all = fx.tools.contextPack(fx.read, query, 300, enumerate = true)
            assertEquals(10, paths(all, "blocks").size)
            val r = fx.tools.contextPack(fx.read, query, 300, enumerate = true, indexRest = true)
            assertTrue(paths(r, "blocks").size < 10)
            assertTrue(int(r, "estimatedTokens") <= 300)
            assertEquals(10, paths(r, "blocks").size + paths(r, "index").size + int(r, "indexOmitted"))
            val tiny = fx.tools.contextPack(fx.read, query, 1, enumerate = true, indexRest = true)
            assertEquals(1, paths(tiny, "blocks").size)
            assertEquals(9, int(tiny, "indexOmitted"))
        }
    }

    @Test
    fun `enumerate with a project puts its notes first, in blocks and in the rest`(): Unit = runBlocking {
        McpFixture().use { fx ->
            val head = "---\ntype: policy\n---\n"
            val files = mapOf(
                "p/a.md" to "$head# A\n$filler",
                "p/b.md" to "$head# B <private>zephyr</private>\n$filler",
                "p/m.md" to "$head# M\nShip Zephyr on Tuesdays.\n$filler",
                "p/z.md" to "---\ntype: policy\nsubject: Zephyr\n---\n# Z\n$filler",
            )
            fx.engine.writeGuarded(files, files.keys.associateWith { null }, author, "project")
            fx.index.reconcileNow()
            val query = SearchQuery("", SearchFilters(type = "policy"))
            val expected = listOf("p/z.md", "p/m.md", "p/a.md", "p/b.md")

            val all = fx.tools.contextPack(fx.read, query, 5000, enumerate = true, indexRest = true, project = "zephyr")
            assertEquals(expected, paths(all, "blocks"))

            val tiny = fx.tools.contextPack(fx.read, query, 1, enumerate = true, indexRest = true, project = "zephyr")
            assertEquals(listOf("p/z.md"), paths(tiny, "blocks"))
            assertEquals(4, paths(tiny, "blocks").size + paths(tiny, "index").size + int(tiny, "indexOmitted"))

            val some = fx.tools.contextPack(fx.read, query, 150, enumerate = true, indexRest = true, project = "zephyr")
            assertEquals(expected, (paths(some, "blocks") + paths(some, "index")))

            val blank = fx.tools.contextPack(fx.read, query, 5000, enumerate = true, project = " ")
            assertEquals(files.keys.sorted(), paths(blank, "blocks"))
        }
    }

    @Test
    fun `a project name with decomposed accents matches`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(2) { "---\ntype: policy\n${if (it == 2) "subject: caf\u00e9\n" else ""}---\nwalrus $it" }
            val query = SearchQuery("", SearchFilters(type = "policy"))
            val r = fx.tools.contextPack(fx.read, query, 5000, enumerate = true, project = "cafe\u0301")
            assertEquals(listOf("n/0002.md", "n/0001.md"), paths(r, "blocks"))
        }
    }

    @Test
    fun `a project's note beyond the cap still comes first`(): Unit = runBlocking {
        McpFixture().use { fx ->
            // One past both caps: 500 notes, or 2501 with indexRest.
            val last = 2502
            fx.seed(last) { "---\ntype: fact\n${if (it == last) "subject: zephyr\n" else ""}---\nwalrus $it" }
            val query = SearchQuery("", SearchFilters(type = "fact"))
            for (indexRest in listOf(false, true)) {
                val r = fx.tools.contextPack(fx.read, query, 1, enumerate = true, indexRest = indexRest, project = "zephyr")
                assertEquals("n/$last.md", paths(r, "blocks").first(), "indexRest=$indexRest")
            }
        }
    }

    @Test
    fun `the rest is capped and says so`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(2003) { "---\ntype: fact\n---\nwalrus $it" }
            val query = SearchQuery("", SearchFilters(type = "fact"))
            val r = fx.tools.contextPack(fx.read, query, 1, enumerate = true, indexRest = true)
            assertEquals(true, r.data["indexCapped"]!!.jsonPrimitive.boolean)
            assertEquals(2000, int(r, "indexOmitted") + paths(r, "index").size)
        }
    }

    @Test
    fun `notes with many chunks are all counted`(): Unit = runBlocking {
        McpFixture().use { fx ->
            // 25,000 chunks: more than the index reads for a limit of about 2,500 paths.
            val sections = (1..100).joinToString("\n") { "# S$it\nwalrus" }
            fx.seed(250) { "---\ntype: fact\n---\n$sections\n$it" }
            for (enumerate in listOf(true, false)) {
                val query = SearchQuery(if (enumerate) "" else "walrus", SearchFilters(type = "fact"), limit = 50)
                val r = fx.tools.contextPack(fx.read, query, 1, enumerate = enumerate, indexRest = true)
                val seen = paths(r, "blocks").size + paths(r, "index").size + int(r, "indexOmitted")
                assertEquals(250, seen, "enumerate=$enumerate")
                assertNull(r.data["indexCapped"])
            }
        }
    }

    @Test
    fun `titles are masked, one line, bounded, and a broken header falls back to the file name`(): Unit = runBlocking {
        McpFixture().use { fx ->
            // Every body is about 1000 tokens, so only the first note fits in full and the others are listed.
            val pad = "\n" + "walrus ".repeat(570)
            val files = mapOf(
                "t/a.md" to "# First$pad",
                "t/masked.md" to "# Plan <private>HIDDEN</private> walrus$pad",
                "t/long.md" to "---\ntitle: \"${"x".repeat(300)}\"\n---$pad",
                "t/broken.md" to "---\ntype: fact\nnote: \"<private>a\"\n---\nwalrus HIDDEN</private> end$pad",
            )
            fx.engine.writeGuarded(files, files.keys.associateWith { null }, author, "titles")
            fx.index.reconcileNow()
            val r = fx.tools.contextPack(fx.read, SearchQuery("", SearchFilters(pathPrefix = "t/")), 1500, enumerate = true, indexRest = true)
            assertEquals(listOf("t/a.md"), paths(r, "blocks"))
            val titles = r.data["index"]!!.jsonArray.associate {
                it.jsonObject["path"]!!.jsonPrimitive.content to it.jsonObject["title"]!!.jsonPrimitive.content
            }
            assertEquals("Plan walrus", titles["t/masked.md"])
            assertEquals(120, titles["t/long.md"]!!.length)
            assertEquals("broken", titles["t/broken.md"])
            assertTrue("HIDDEN" !in r.data["index"].toString())
        }
    }
}
