package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A successful `context_pack` leaves the delivered paths, and only the paths, in the agent audit log. */
class RecallTrailTest {

    private val author = Author("ui", "ui@svod.local")

    private suspend fun McpFixture.seed(files: Map<String, String>) {
        engine.writeGuarded(files, files.keys.associateWith { null }, author, "seed")
        index.reconcileNow()
    }

    private fun paths(r: ToolResult, key: String = "blocks") =
        r.data[key]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }

    private fun McpFixture.recalled() = audit.entries().filter { it.outcome == "recalled" }

    private val q = SearchQuery("zebrafinch", limit = 50)

    @Test
    fun `ranked, enumerate and graphExpand calls record exactly the returned block paths`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(
                mapOf(
                    "hub.md" to "---\ntype: policy\n---\n# Hub\nzebrafinch secretbodyword [[sat.md]]",
                    "sat.md" to "# Satellite\ngardening only",
                ),
            )
            val calls = listOf(
                fx.tools.contextPack(fx.read, q, 4000),
                fx.tools.contextPack(fx.read, SearchQuery("", SearchFilters(type = "policy")), 4000, enumerate = true),
                fx.tools.contextPack(fx.read, q, 4000, graphExpand = true),
            )
            assertTrue("sat.md" in paths(calls[2]), "the fixture must exercise expansion")
            val entries = fx.recalled()
            assertEquals(calls.map { paths(it).distinct() }, entries.map { it.paths })
            for (e in entries) {
                assertEquals("reader", e.agentId)
                assertEquals("context_pack", e.tool)
                assertNull(e.path)
                assertNull(e.detail)
            }
            val log = Files.readString(AuditLog.fileFor(fx.root))
            assertFalse("zebrafinch" in log, "the query is never logged: $log")
            assertFalse("secretbodyword" in log, "note text is never logged: $log")
            assertEquals(AuditChainReport.Status.OK, AuditLog.verify(AuditLog.fileFor(fx.root)).status)
        }
    }

    @Test
    fun `indexRest title-only rows are not recorded`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed((1..12).associate { "n/$it.md" to "# Note $it\nzebrafinch ${"lorem ".repeat(60)}" })
            val r = fx.tools.contextPack(fx.read, q, 300, indexRest = true)
            assertTrue(paths(r, "index").isNotEmpty())
            assertEquals(paths(r), fx.recalled().flatMap { it.paths!! })
        }
    }

    @Test
    fun `an asOf answer names the commit it came from`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(mapOf("a.md" to "# A\nzebrafinch"))
            val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
            val r = fx.tools.contextPack(fx.read, q, 4000, asOf = today)
            assertEquals(listOf("a.md"), paths(r))
            assertEquals(fx.engine.history("a.md").first().commit, fx.recalled().single().detail)
        }
    }

    @Test
    fun `more than 100 delivered notes are split into lines of 100`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed((1..150).associate { "p/%03d.md".format(it) to "---\ntype: policy\n---\nrule $it" })
            val r = fx.tools.contextPack(fx.read, SearchQuery("", SearchFilters(type = "policy")), 100, enumerate = true)
            assertEquals(150, paths(r).size)
            val entries = fx.recalled()
            assertEquals(listOf(100, 50), entries.map { it.paths!!.size })
            assertEquals(paths(r), entries.flatMap { it.paths!! })
        }
    }

    @Test
    fun `nothing is recorded for an empty answer or a refused call`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(mapOf("a.md" to "# A\nzebrafinch"))
            assertEquals("ok", fx.tools.contextPack(fx.read, SearchQuery("nothingmatchesthis", limit = 5), 4000).status)
            assertTrue(fx.tools.contextPack(fx.read, q, 4000, asOf = "not-a-date").isError)
            assertTrue(fx.recalled().isEmpty())
        }
    }

    @Test
    fun `a log that cannot be appended to does not break recall`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(mapOf("a.md" to "# A\nzebrafinch"))
            Files.createDirectories(AuditLog.fileFor(fx.root)) // a directory where the log file should be
            val r = fx.tools.contextPack(fx.read, q, 4000)
            assertEquals("ok", r.status)
            assertEquals(listOf("a.md"), paths(r))
        }
    }

    @Test
    fun `recallTrail false records nothing`(): Unit = runBlocking {
        McpFixture().use { fx ->
            fx.seed(mapOf("a.md" to "# A\nzebrafinch"))
            val off = SvodTools(fx.engine, fx.index, fx.audit, RateLimiter.default(), recallTrail = false)
            assertEquals(listOf("a.md"), paths(off.contextPack(fx.read, q, 4000)))
            assertTrue(fx.recalled().isEmpty())
        }
    }
}
