package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `search` hits and `context_pack` blocks say who approved a note, only while the approval stands. */
class RecallReviewStateTest {

    private val person = Author("Person", "person@example.test")

    private fun rows(result: ToolResult, key: String): List<JsonObject> =
        (result.data[key]?.jsonArray ?: error("no $key in $result")).map { it.jsonObject }

    private fun List<JsonObject>.of(path: String): JsonObject =
        first { it["path"]!!.jsonPrimitive.content == path }

    private suspend fun McpFixture.seed(path: String, text: String) {
        val out = engine.write(path, text, null, person)
        assertTrue(out is WriteOutcome.Success, "$out")
    }

    private suspend fun McpFixture.review(path: String, action: MemoryReview.Action) {
        val out = MemoryReview.apply(engine, path, action, null, person)
        assertTrue(out is MemoryReview.ReviewOutcome.Written && out.outcome is WriteOutcome.Success, "$out")
    }

    /** The note's row from `search`, ranked `context_pack` and enumerating `context_pack`. */
    private suspend fun McpFixture.recall(path: String, includeAll: Boolean = false): List<JsonObject> {
        val q = SearchQuery("codename", filters = SearchFilters(includeAll = includeAll), limit = 50)
        return listOf(
            rows(tools.search(read, q), "hits").of(path),
            rows(tools.contextPack(read, q, 4000), "blocks").of(path),
            rows(tools.contextPack(read, q, 4000, enumerate = true), "blocks").of(path),
        )
    }

    private fun assertUnmarked(row: JsonObject) {
        assertFalse("reviewedBy" in row, "$row")
        assertFalse("reviewedAt" in row, "$row")
    }

    @Test
    fun `an approved note carries the reviewer and the stored instant`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed("a.md", "---\nstatus: provisional\ntype: fact\n---\nthe codename is walrus")
                fx.review("a.md", MemoryReview.Action.APPROVE)
                fx.index.reconcileNow()
                val stored = Regex("reviewed_at: '([^']+)'").find(fx.engine.read("a.md")!!.text)!!.groupValues[1]
                for (row in fx.recall("a.md")) {
                    assertEquals("Person", row["reviewedBy"]?.jsonPrimitive?.content, "$row")
                    assertEquals(stored, row["reviewedAt"]?.jsonPrimitive?.content, "$row")
                }
            }
        }
    }

    @Test
    fun `no standing approval means neither key`() {
        McpFixture().use { fx ->
            runBlocking {
                val fact = "---\nstatus: active\ntype: fact\n---\nthe codename is walrus"
                for (p in listOf("never.md", "declined.md", "reopened.md", "superseded.md")) fx.seed(p, "$fact $p")
                fx.review("declined.md", MemoryReview.Action.DECLINE)
                fx.review("reopened.md", MemoryReview.Action.APPROVE)
                fx.review("reopened.md", MemoryReview.Action.REOPEN)
                fx.review("superseded.md", MemoryReview.Action.APPROVE)
                val current = fx.engine.read("superseded.md")!!
                fx.engine.write(
                    "superseded.md", current.text.replaceFirst("---\n", "---\nsuperseded_by: never.md\n"),
                    current.revision, person,
                )
                fx.index.reconcileNow()
                for (p in listOf("never.md", "declined.md", "reopened.md", "superseded.md")) {
                    fx.recall(p, includeAll = true).forEach(::assertUnmarked)
                }
                for (p in listOf("declined.md", "reopened.md", "superseded.md")) {
                    assertTrue("reviewed_at" in fx.engine.read(p)!!.text, p)
                }
            }
        }
    }

    @Test
    fun `an approved graph neighbour carries the fields`() {
        McpFixture().use { fx ->
            runBlocking {
                fx.seed("hub.md", "# Hub\nzebra quokka narwhal\n[[sat.md]]")
                fx.seed("sat.md", "---\nstatus: provisional\ntype: fact\n---\ncompletely unrelated wording about gardening")
                fx.review("sat.md", MemoryReview.Action.APPROVE)
                fx.index.reconcileNow()
                val res = fx.tools.contextPack(fx.read, SearchQuery("zebra quokka narwhal", limit = 50), 4000, graphExpand = true)
                val sat = rows(res, "blocks").of("sat.md")
                assertTrue(sat["viaGraph"]!!.jsonPrimitive.boolean, "$sat")
                assertEquals("Person", sat["reviewedBy"]?.jsonPrimitive?.content, "$sat")
                assertTrue("reviewedAt" in sat, "$sat")
                assertUnmarked(rows(res, "blocks").of("hub.md"))
            }
        }
    }

    @Test
    fun `odd frontmatter is normalised or ignored`() {
        McpFixture().use { fx ->
            runBlocking {
                val body = "the codename is walrus"
                fx.seed("date.md", "---\nstatus: active\nreviewed_by: Person\nreviewed_at: 2026-09-01T10:00:00Z\n---\n$body 1")
                fx.seed("only-by.md", "---\nstatus: active\nreviewed_by: Person\n---\n$body 2")
                fx.seed("only-at.md", "---\nstatus: active\nreviewed_at: '2026-09-01T10:00:00Z'\n---\n$body 3")
                fx.seed("broken.md", "---\nstatus: [active\nreviewed_by: Person\nreviewed_at: '2026-09-01T10:00:00Z'\n---\n$body 4")
                fx.index.reconcileNow()
                for (row in fx.recall("date.md")) {
                    assertEquals("2026-09-01T10:00:00Z", row["reviewedAt"]?.jsonPrimitive?.content, "$row")
                }
                for (p in listOf("only-by.md", "only-at.md", "broken.md")) fx.recall(p).forEach(::assertUnmarked)
            }
        }
    }
}
