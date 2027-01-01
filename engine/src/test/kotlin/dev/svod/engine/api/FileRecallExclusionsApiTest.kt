package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
import dev.svod.engine.core.Author
import dev.svod.engine.index.SearchQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** `recallExclusions` on `GET /api/v1/file` (App API contract 0.50.0, additive). */
class FileRecallExclusionsApiTest {

    private val UI = Author("ui", "ui@svod.local")

    private fun fm(vararg lines: String) = "---\n${lines.joinToString("\n")}\n---\n# T\npelican\n"

    private suspend fun ApiFixture.seed(notes: Map<String, String>) {
        notes.forEach { (path, content) -> engine.write(path, content, null, UI) }
        index.waitIdle()
    }

    private fun ApiFixture.file(path: String): JsonObject {
        val response = get("/api/v1/file?path=${enc(path)}")
        assertEquals(200, response.statusCode(), response.body())
        return Json.parseToJsonElement(response.body()).jsonObject
    }

    private fun ApiFixture.exclusions(path: String): List<Map<String, String>>? =
        file(path)["recallExclusions"]?.jsonArray?.map { e -> e.jsonObject.mapValues { it.value.jsonPrimitive.content } }

    @Test
    fun `each reason is answered with its details`() = runBlocking<Unit> {
        ApiFixture().use { fx ->
            fx.seed(
                mapOf(
                    "private.md" to fm("private: true"),
                    "messy/sessions/s.md" to "# S",
                    "messy/draft.md" to "# D",
                    "revoked.md" to fm("status: revoked"),
                    "provisional.md" to fm("status: provisional"),
                    "expired.md" to fm("expires_at: 2000-01-01"),
                    "notes/new-note.md" to "# New",
                    "plain-path.md" to fm("superseded_by: notes/new-note.md"),
                    "bare-name.md" to fm("superseded_by: new-note"),
                    "wikilink.md" to fm("supersededBy: \"[[notes/new-note|the new one]]\""),
                    "unquoted.md" to fm("superseded_by: [[new-note]]"),
                    "missing.md" to fm("superseded_by: notes/gone.md"),
                    "list.md" to fm("superseded_by: [notes/gone.md, new-note]"),
                    "list-missing.md" to fm("superseded_by: [notes/gone.md, notes/lost.md]"),
                    "a/twin.md" to "# A",
                    "b/twin.md" to "# B",
                    "ambiguous.md" to fm("superseded_by: twin"),
                    "daily/2026-12-30.md" to "# Daily",
                    "date.md" to fm("superseded_by: 2026-12-30"),
                    "date-link.md" to fm("superseded_by: [[2026-12-30]]"),
                ),
            )
            fun only(reason: String) = listOf(mapOf("reason" to reason))
            assertEquals(only("private"), fx.exclusions("private.md"))
            assertEquals(only("session"), fx.exclusions("messy/sessions/s.md"))
            assertEquals(only("messy"), fx.exclusions("messy/draft.md"))
            assertEquals(only("revoked"), fx.exclusions("revoked.md"))
            assertEquals(only("provisional"), fx.exclusions("provisional.md"))
            assertEquals(listOf(mapOf("reason" to "expired", "expiredAt" to "2000-01-01T00:00:00Z")), fx.exclusions("expired.md"))

            fun superseded(target: String, path: String?) = listOf(
                buildMap {
                    put("reason", "superseded")
                    put("supersededBy", target)
                    if (path != null) put("supersededByPath", path)
                },
            )
            assertEquals(superseded("notes/new-note.md", "notes/new-note.md"), fx.exclusions("plain-path.md"))
            assertEquals(superseded("new-note", "notes/new-note.md"), fx.exclusions("bare-name.md"))
            assertEquals(superseded("notes/new-note", "notes/new-note.md"), fx.exclusions("wikilink.md"))
            assertEquals(superseded("new-note", "notes/new-note.md"), fx.exclusions("unquoted.md"))
            assertEquals(superseded("notes/gone.md", null), fx.exclusions("missing.md"))
            assertEquals(superseded("new-note", "notes/new-note.md"), fx.exclusions("list.md"))
            assertEquals(superseded("notes/gone.md", null), fx.exclusions("list-missing.md"))
            assertEquals(superseded("twin", null), fx.exclusions("ambiguous.md"))
            assertEquals(superseded("2026-12-30", "daily/2026-12-30.md"), fx.exclusions("date.md"))
            assertEquals(superseded("2026-12-30", "daily/2026-12-30.md"), fx.exclusions("date-link.md"))
        }
    }

    @Test
    fun `the key is absent when nothing applies or the index never holds the file`() = runBlocking<Unit> {
        ApiFixture().use { fx ->
            fx.seed(
                mapOf(
                    "plain.md" to "# Plain",
                    "data.txt" to fm("status: revoked"),
                    ".drafts/x.md" to fm("status: revoked"),
                ),
            )
            assertEquals(null, fx.exclusions("plain.md"))
            assertEquals(null, fx.exclusions("data.txt"))
            assertEquals(null, fx.exclusions(".drafts/x.md"))
        }
    }

    @Test
    fun `context_pack leaves out every flagged note and returns the unflagged one`() = runBlocking<Unit> {
        ApiFixture().use { fx ->
            val flagged = mapOf(
                "private.md" to fm("private: true"),
                "messy/sessions/s.md" to "# S\npelican",
                "messy/draft.md" to "# D\npelican",
                "revoked.md" to fm("status: revoked"),
                "superseded.md" to fm("superseded_by: plain.md"),
                "expired.md" to fm("expires_at: 2000-01-01"),
                "provisional.md" to fm("status: provisional"),
            )
            fx.seed(flagged + ("plain.md" to "# Plain\npelican"))
            flagged.keys.forEach { assertEquals(1, fx.exclusions(it)?.size, it) }

            val pack = fx.tools.contextPack(fx.writeAgent, SearchQuery("pelican", limit = 50), tokenBudget = 100_000)
            assertEquals("ok", pack.status, "$pack")
            val paths = pack.data["blocks"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
            assertEquals(listOf("plain.md"), paths)
        }
    }
}
