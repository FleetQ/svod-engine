package dev.svod.engine.api

import dev.svod.engine.core.Author
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** `GET /api/v1/tree` names each note's memory type (App API contract 0.49.0, additive). */
class TreeMemoryTypeTest {

    private val UI = Author("ui", "ui@svod.local")

    private fun flatten(node: JsonObject): List<JsonObject> =
        listOf(node) + (node["children"]?.jsonArray?.flatMap { flatten(it.jsonObject) } ?: emptyList())

    @Test
    fun `tree file nodes carry the memory type from the index`() = runBlocking {
        ApiFixture().use { fx ->
            suspend fun note(path: String, text: String) = fx.engine.write(path, text, null, UI)
            note("memory/policy/deploys.md", "---\ntype: policy\nstatus: active\n---\n# Deploys\nCarefully.")
            note("memory/fact/waiting.md", "---\ntype: fact\nstatus: provisional\n---\n# Waiting\nMaybe.")
            note("docs/long.md", "---\ntype: procedure\n---\n# One\nFirst.\n\n## Two\nSecond.\n\n## Three\nThird.")
            note("docs/plain.md", "# Plain\nNo frontmatter.")
            note("docs/secret.md", "---\ntype: fact\nprivate: true\n---\n# Secret\nHidden.")
            fx.index.waitIdle()

            val r = fx.get("/api/v1/tree")
            assertEquals(200, r.statusCode(), r.body())
            val nodes = flatten(Json.parseToJsonElement(r.body()).jsonObject)
            val byPath = nodes.associateBy { it["path"]!!.jsonPrimitive.content }
            fun type(path: String) = byPath.getValue(path)["memoryType"]?.jsonPrimitive?.content

            assertEquals("policy", type("memory/policy/deploys.md"))
            assertEquals("fact", type("memory/fact/waiting.md"))
            assertEquals("procedure", type("docs/long.md"))
            for (path in listOf("docs/plain.md", "docs/secret.md")) {
                assertFalse("memoryType" in byPath.getValue(path), "$path has no memoryType key")
            }
            for (dir in nodes.filter { it["type"]!!.jsonPrimitive.content == "dir" }) {
                assertFalse("memoryType" in dir, "a dir node has no memoryType key: $dir")
            }
        }
    }
}
