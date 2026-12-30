package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeps docs/connect-clients.md honest: every client snippet equals what `svod-engine init` prints
 * (ConfigInit.clientSnippets), and the "Check it works" steps name real commands, URLs and tools.
 */
class ConnectClientsDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val defaults = SvodConfig(vaultPath = "x")

    private data class Block(val lang: String, val body: String)

    private fun blocks(text: String): List<Block> =
        FENCE.findAll(text).map { Block(it.groupValues[1], it.groupValues[2]) }.toList()

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim() == heading }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private val snippets by lazy {
        val config = ConfigInit.generate(Files.createTempDirectory("connect-clients-docs"), "none", TOKEN)
        ConfigInit.clientSnippets(config, TOKEN)
    }

    private companion object {
        const val PAGE = "docs/connect-clients.md"
        const val TOKEN = "PASTE-YOUR-AGENT-TOKEN"
        val FENCE = Regex("""(?ms)^```(\w*)\n(.*?)^```""")
        val TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `every client has a section with its where path and a snippet equal to the init output`() {
        assertTrue(snippets.isNotEmpty())
        snippets.forEach { s ->
            val text = section(s.client)
            val leadIn = "${s.where}:"
            assertTrue(
                text.replace("`", "").lines().any { it.trim() == leadIn },
                "$PAGE '## ${s.client}' has no '$leadIn' line",
            )
            val match = blocks(text).firstOrNull { it.lang == s.lang }
            assertTrue(match != null, "$PAGE '## ${s.client}' has no ```${s.lang} block")
            assertEquals(s.body.trim(), match.body.trim(), "$PAGE '## ${s.client}' snippet differs from ConfigInit.clientSnippets")
        }
    }

    @Test
    fun `the Claude Desktop section says init fills in the launcher path for a release download`() {
        val text = section("Claude Desktop").replace(Regex("""\s+"""), " ")
        assertTrue(
            Regex("""`init` run from a release download[^.]*launcher's absolute path""").containsMatchIn(text),
            "$PAGE '## Claude Desktop' does not say that init fills in the launcher's absolute path",
        )
    }

    @Test
    fun `every json fence on the page parses`() {
        val json = blocks(page).filter { it.lang == "json" }
        assertTrue(json.isNotEmpty(), "$PAGE has no json block")
        json.forEach { Json.parseToJsonElement(it.body) }
    }

    @Test
    fun `the page names the MCP url and uses only the placeholder token`() {
        assertTrue(ConfigInit.mcpUrl(defaults) in page, "$PAGE does not name ${ConfigInit.mcpUrl(defaults)}")
        assertFalse("friday-" in page, "$PAGE contains a 'friday-' sample token")
        val bearers = Regex("""Bearer\s+([^"`\s]+)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue(bearers.isNotEmpty())
        assertTrue(bearers.all { it == TOKEN }, "$PAGE has a Bearer value other than $TOKEN: ${bearers.filter { it != TOKEN }}")
    }

    @Test
    fun `Check it works names doctor, the ready url and advertised tools`() {
        val text = section("Check it works")
        assertTrue("svod-engine doctor" in text, "$PAGE '## Check it works' does not name `svod-engine doctor`")
        val ready = "http://${defaults.host}:${defaults.appApiPort}/ready"
        assertTrue(ready in text, "$PAGE '## Check it works' does not name $ready")
        listOf("remember", "search").forEach {
            assertTrue("`$it`" in text, "$PAGE '## Check it works' does not name `$it`")
            assertTrue(it in TOOLS, "$it is not in tools/list")
        }
    }

    @Test
    fun `Check it works names doctor --connect`() {
        assertTrue("--connect --agent" in section("Check it works"), "$PAGE '## Check it works' does not name `--connect --agent`")
    }

    @Test
    fun `the Gemini CLI section names the extension install command`() {
        assertTrue(
            "gemini extensions install https://github.com/FleetQ/svod-engine" in section("Gemini CLI"),
            "$PAGE '## Gemini CLI' does not name the extension install command",
        )
    }
}
