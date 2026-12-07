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
 * Keeps the Claude Code plugin marketplace (`.claude-plugin/marketplace.json` + `.claude-plugin/plugin.json`
 * at the repo root) in line with the engine version, `server.json`, the default MCP endpoint and the docs.
 */
class ClaudeCodePluginManifestTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val marketplacePath: Path = repoRoot.resolve(".claude-plugin").resolve("marketplace.json")
    private val pluginPath: Path = repoRoot.resolve(".claude-plugin").resolve("plugin.json")

    private fun text(path: Path): String {
        assertTrue(Files.exists(path), "${repoRoot.relativize(path)} (Claude Code plugin) is missing at the repo root")
        return Files.readString(path)
    }

    private fun marketplace(): JsonObject = Json.parseToJsonElement(text(marketplacePath)).jsonObject

    private fun plugin(): JsonObject = Json.parseToJsonElement(text(pluginPath)).jsonObject

    private fun serverJson(): JsonObject = Json.parseToJsonElement(Files.readString(repoRoot.resolve("server.json"))).jsonObject

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun marketplaceEntry(): JsonObject {
        val plugins = marketplace()["plugins"]?.jsonArray
        assertTrue(plugins != null, "marketplace.json has no plugins array")
        assertEquals(1, plugins.size, "marketplace.json must list exactly one plugin")
        return plugins.single().jsonObject
    }

    private fun server(): JsonObject {
        val servers = plugin()["mcpServers"]?.jsonObject
        assertTrue(servers != null, "plugin.json has no mcpServers object")
        assertEquals(setOf(ConfigInit.SERVER_NAME), servers.keys, "plugin.json must declare exactly the ${ConfigInit.SERVER_NAME} server")
        return servers.getValue(ConfigInit.SERVER_NAME).jsonObject
    }

    private fun readmeSection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun readmeSubsection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.startsWith("### ") && it.removePrefix("### ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '### $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") || lines[it].startsWith("### ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun llmsSection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("llms.txt")).lines()
        val start = lines.indexOfFirst { it.trim() == "## $heading" }
        assertTrue(start >= 0, "llms.txt has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun `marketplace json exists, parses and lists exactly one svod plugin with source at the repo root`() {
        val market = marketplace()
        assertEquals("svod", market.str("name"), "marketplace name must be 'svod' so the install is /plugin install svod@svod")
        assertTrue(market["owner"]?.jsonObject?.str("name")?.isNotBlank() == true, "marketplace.json needs owner.name")
        val entry = marketplaceEntry()
        assertEquals("svod", entry.str("name"))
        assertEquals("./", entry.str("source"), "the plugin lives at the repo root")
    }

    @Test
    fun `plugin json version equals the engine version and server json version`() {
        val p = plugin()
        assertEquals("svod", p.str("name"))
        assertEquals(
            SvodNode.ENGINE_VERSION, p.str("version"),
            ".claude-plugin/plugin.json version must equal SvodNode.ENGINE_VERSION — bump it when bumping the engine version",
        )
        assertEquals(serverJson().str("version"), p.str("version"), "plugin.json version must equal server.json version")
        marketplaceEntry().str("version")?.let {
            assertEquals(SvodNode.ENGINE_VERSION, it, ".claude-plugin/marketplace.json plugin version must equal SvodNode.ENGINE_VERSION")
        }
    }

    @Test
    fun `the plugin declares the svod-memory http server at the default MCP url`() {
        val s = server()
        assertEquals("http", s.str("type"))
        val url = s.str("url")
        assertEquals(ConfigInit.mcpUrl(SvodConfig()), url)
        val remoteUrl = serverJson()["remotes"]?.jsonArray?.firstOrNull()?.jsonObject?.str("url")
        assertEquals(remoteUrl, url, "plugin.json url must equal server.json remotes[0].url")
    }

    @Test
    fun `the Authorization header reads SVOD_AGENT_TOKEN and no literal token is present`() {
        val auth = server()["headers"]?.jsonObject?.str("Authorization")
        assertEquals("Bearer \${SVOD_AGENT_TOKEN}", auth)
        val texts = text(pluginPath) + "\n" + text(marketplacePath)
        assertFalse("friday-" in texts, "the Claude Code plugin manifests must not contain a sample token")
        assertEquals(1, Regex("""Bearer """).findAll(texts).count(), "only the env-var bearer header is allowed")
    }

    @Test
    fun `README and llms txt document the plugin install`() {
        val dirs = readmeSection("Find Svod in MCP directories")
        assertTrue("/plugin marketplace add FleetQ/svod-engine" in dirs, "README does not show /plugin marketplace add")
        assertTrue("/plugin install svod@svod" in dirs, "README does not show /plugin install svod@svod")
        assertTrue("SVOD_AGENT_TOKEN" in dirs, "README does not name SVOD_AGENT_TOKEN")
        assertTrue("`.claude-plugin/plugin.json`" in dirs, "README does not name `.claude-plugin/plugin.json`")
        assertTrue("`.claude-plugin/marketplace.json`" in dirs, "README version-bump note does not name `.claude-plugin/marketplace.json`")
        assertTrue("ClaudeCodePluginManifestTest" in dirs, "README version-bump note does not name ClaudeCodePluginManifestTest")

        val connecting = readmeSubsection("Connecting an LLM agent")
        assertTrue("/plugin install svod@svod" in connecting, "README 'Connecting an LLM agent' does not point to the plugin install")

        val llms = llmsSection("Install and connect")
        assertTrue("/plugin marketplace add FleetQ/svod-engine" in llms, "llms.txt does not show /plugin marketplace add")
        assertTrue("/plugin install svod@svod" in llms, "llms.txt does not show /plugin install svod@svod")
    }
}
