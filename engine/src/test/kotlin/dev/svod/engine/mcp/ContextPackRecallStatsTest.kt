package dev.svod.engine.mcp

import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.RecallStats
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `context_pack` counts the notes it returns in `.svod/recall/stats.json` for `lint --unrecalled-days`. */
class ContextPackRecallStatsTest {

    private fun paths(result: ToolResult): List<String> =
        result.data["blocks"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }

    private suspend fun McpFixture.seed() {
        tools.write(write, "multi.md", "# One\nthe walrus sings\n\n## Two\nanother walrus here\n\n## Three\nwalrus again", null)
        tools.write(write, "single.md", "# Single\na walrus note", null)
        tools.write(write, "other.md", "# Other\nunrelated pelican", null)
        index.reconcileNow()
    }

    @Test
    fun `a ranked pack counts each returned note once`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed()
                assertNull(RecallStats.load(fx.engine.root))
                val res = fx.tools.contextPack(fx.read, SearchQuery("walrus", limit = 50), 8000)
                assertEquals("ok", res.status, "$res")
                val returned = paths(res)
                assertEquals(setOf("multi.md", "single.md"), returned.toSet())

                val stats = RecallStats.load(fx.engine.root)!!
                assertEquals(returned.toSet(), stats.notes.keys)
                stats.notes.values.forEach { assertEquals(1, it.count) }

                fx.tools.contextPack(fx.read, SearchQuery("walrus", limit = 50), 8000)
                assertEquals(2, RecallStats.load(fx.engine.root)!!.notes.getValue("multi.md").count)
            }
        }
    }

    @Test
    fun `enumerate counts its notes too`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed()
                val res = fx.tools.contextPack(fx.read, SearchQuery(""), 8000, enumerate = true)
                assertEquals("ok", res.status, "$res")
                val stats = RecallStats.load(fx.engine.root)!!
                assertEquals(paths(res).toSet(), stats.notes.keys)
                assertTrue("other.md" in stats.notes)
            }
        }
    }

    @Test
    fun `a pack with asOf records nothing`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed()
                val at = java.time.Instant.ofEpochSecond(System.currentTimeMillis() / 1000 + 5).toString()
                val res = fx.tools.contextPack(fx.read, SearchQuery("walrus", limit = 50), 8000, asOf = at)
                assertEquals("ok", res.status, "$res")
                assertTrue(paths(res).isNotEmpty(), "$res")
                assertNull(RecallStats.load(fx.engine.root))
            }
        }
    }

    @Test
    fun `a stats write failure leaves the pack unchanged`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed()
                // A regular file where the recall directory should be: the stats cannot be written.
                val dir = RecallStats.fileFor(fx.engine.root).parent
                Files.createDirectories(dir.parent)
                Files.writeString(dir, "blocked")
                val res = fx.tools.contextPack(fx.read, SearchQuery("walrus", limit = 50), 8000)
                assertEquals("ok", res.status, "$res")
                assertEquals(setOf("multi.md", "single.md"), paths(res).toSet())
                assertEquals("blocked", Files.readString(dir))
            }
        }
    }
}
