package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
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
 * Keeps the Gemini CLI extension (`gemini-extension.json` + `GEMINI.md` at the repo root) in line with
 * the engine version, `server.json`, the default MCP endpoint and the ready-to-paste system prompt.
 */
class GeminiExtensionManifestTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val extensionPath: Path = repoRoot.resolve("gemini-extension.json")

    private fun extensionText(): String {
        assertTrue(Files.exists(extensionPath), "gemini-extension.json (Gemini CLI extension) is missing at the repo root")
        return Files.readString(extensionPath)
    }

    private fun extension(): JsonObject = Json.parseToJsonElement(extensionText()).jsonObject

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun server(): JsonObject {
        val server = extension()["mcpServers"]?.jsonObject?.get(ConfigInit.SERVER_NAME)?.jsonObject
        assertTrue(server != null, "gemini-extension.json has no mcpServers.${ConfigInit.SERVER_NAME} entry")
        return server
    }

    private fun readmeSection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun `gemini-extension json exists and its version equals the engine version`() {
        val ext = extension()
        assertEquals(
            SvodNode.ENGINE_VERSION, ext.str("version"),
            "gemini-extension.json version must equal SvodNode.ENGINE_VERSION — bump it when bumping the engine version",
        )
        assertEquals("svod", ext.str("name"))
    }

    @Test
    fun `the svod-memory server uses httpUrl equal to server json remote url and the default MCP url`() {
        val serverJson = Json.parseToJsonElement(Files.readString(repoRoot.resolve("server.json"))).jsonObject
        val remoteUrl = serverJson["remotes"]?.jsonArray?.firstOrNull()?.jsonObject?.str("url")
        val httpUrl = server().str("httpUrl")
        assertEquals(ConfigInit.mcpUrl(SvodConfig()), httpUrl)
        assertEquals(remoteUrl, httpUrl, "gemini-extension.json httpUrl must equal server.json remotes[0].url")
    }

    @Test
    fun `the Authorization header reads the token from an environment variable and no literal token is present`() {
        val auth = server()["headers"]?.jsonObject?.str("Authorization")
        assertEquals("Bearer \${SVOD_AGENT_TOKEN}", auth)
        val text = extensionText()
        assertFalse("friday-" in text, "gemini-extension.json must not contain a sample token")
        assertEquals(1, Regex("""Bearer """).findAll(text).count(), "only the env-var bearer header is allowed")
    }

    @Test
    fun `contextFileName names GEMINI md and GEMINI md contains the system prompt`() {
        assertEquals("GEMINI.md", extension().str("contextFileName"))
        val gemini = repoRoot.resolve("GEMINI.md")
        assertTrue(Files.exists(gemini), "GEMINI.md is missing at the repo root")
        val text = Files.readString(gemini)
        assertTrue(ConfigInit.SYSTEM_PROMPT in text, "GEMINI.md must contain ConfigInit.SYSTEM_PROMPT word for word")
        assertTrue("SVOD_AGENT_TOKEN" in text, "GEMINI.md must explain the SVOD_AGENT_TOKEN variable")
    }

    @Test
    fun `README documents the gemini extension install`() {
        val text = readmeSection("Find Svod in MCP directories")
        assertTrue("gemini extensions install https://github.com/FleetQ/svod-engine" in text, "README does not show the gemini extensions install command")
        assertTrue("SVOD_AGENT_TOKEN" in text, "README does not name SVOD_AGENT_TOKEN")
        assertTrue("`gemini-extension.json`" in text, "README does not name `gemini-extension.json`")
        assertTrue("GeminiExtensionManifestTest" in text, "README version-bump note does not name GeminiExtensionManifestTest")
    }
}
