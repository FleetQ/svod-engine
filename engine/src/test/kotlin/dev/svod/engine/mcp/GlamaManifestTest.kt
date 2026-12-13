package dev.svod.engine.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeps the glama.ai claim manifest (`glama.json` at the repo root) valid and documented: it declares
 * the Glama schema, names the GitHub logins allowed to claim the listing, and holds no token or endpoint.
 */
class GlamaManifestTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val manifestPath: Path = repoRoot.resolve("glama.json")

    private fun manifestText(): String {
        assertTrue(Files.exists(manifestPath), "glama.json (glama.ai claim manifest) is missing at the repo root")
        return Files.readString(manifestPath)
    }

    private fun manifest(): JsonObject = Json.parseToJsonElement(manifestText()).jsonObject

    private fun readmeSection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun `glama json exists and declares the Glama schema`() {
        assertEquals(
            "https://glama.ai/mcp/schemas/server.json",
            manifest()["\$schema"]?.jsonPrimitive?.content,
            "glama.json must declare the Glama schema URL in \$schema",
        )
    }

    @Test
    fun `maintainers is a non-empty list of valid GitHub logins`() {
        val maintainers = manifest()["maintainers"]
        assertTrue(maintainers is JsonArray, "glama.json maintainers must be a JSON array")
        assertTrue(maintainers.isNotEmpty(), "glama.json maintainers must name at least one GitHub login")
        val logins = maintainers.map { element ->
            assertTrue(element is JsonPrimitive && element.isString, "every maintainers entry must be a string, got $element")
            element.content
        }
        val loginRule = Regex("^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}$")
        for (login in logins) {
            assertTrue(loginRule.matches(login), "'$login' is not a valid GitHub login")
        }
        // GitHub logins are case-insensitive, so "Alice" and "alice" are the same account.
        assertEquals(logins.size, logins.map { it.lowercase() }.toSet().size, "maintainers must not repeat a login")
    }

    @Test
    fun `glama json carries no token or endpoint secrets`() {
        val extra = manifest().keys - setOf("\$schema", "maintainers")
        assertTrue(extra.isEmpty(), "glama.json is a claim manifest only; unexpected fields: $extra")
        val text = manifestText()
        assertFalse("friday-" in text, "glama.json must not contain a sample token")
        assertFalse("127.0.0.1" in text || "/mcp\"" in text, "glama.json must not carry the MCP endpoint")
        assertFalse("Bearer " in text, "glama.json is a claim manifest only and must not carry an Authorization header")
    }

    @Test
    fun `README documents glama json`() {
        val text = readmeSection("Find Svod in MCP directories")
        assertTrue("[`glama.json`](glama.json)" in text, "README does not link [`glama.json`](glama.json)")
        assertTrue("glama.ai" in text, "README does not name glama.ai")
        assertTrue("GlamaManifestTest" in text, "README consistency note does not name GlamaManifestTest")
    }

    @Test
    fun `llms txt links glama json`() {
        val text = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue("](glama.json)" in text, "llms.txt does not link glama.json")
    }
}
