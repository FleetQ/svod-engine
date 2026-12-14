package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.parseCommand
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Keeps docs/quickstart-reviewed-memory.md honest: its sections exist, every `svod-engine` subcommand,
 * App API path and MCP tool it names is real, its config snippet turns on review for the init agent,
 * its relative links resolve, and it is linked from README Quickstart and llms.txt Docs.
 */
class QuickstartReviewedMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** The page's code: the bodies of fenced blocks plus every inline `code` span outside them. */
    private fun codeOf(text: String): List<String> {
        val out = mutableListOf<String>()
        val prose = StringBuilder()
        var inFence = false
        val fence = StringBuilder()
        text.lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) out += fence.toString().also { fence.clear() }
                inFence = !inFence
            } else if (inFence) {
                fence.append(line).append('\n')
            } else {
                prose.append(line).append('\n')
            }
        }
        if (inFence) out += fence.toString()
        out += INLINE_CODE.findAll(prose).map { it.groupValues[1] }
        return out
    }

    private fun linkTargets(text: String): List<String> = LINK.findAll(text).map { it.groupValues[1].trim() }.toList()

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

    /** GitHub-style heading anchors, as in ChooseMemoryToolDocsConsistencyTest. */
    private fun anchorsOf(file: Path): Set<String> {
        var inFence = false
        val seen = mutableMapOf<String, Int>()
        val anchors = mutableSetOf<String>()
        Files.readAllLines(file).forEach { line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                return@forEach
            }
            if (inFence) return@forEach
            val heading = HEADING.matchEntire(line) ?: return@forEach
            val slug = heading.groupValues[1].trim().lowercase()
                .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }
                .replace(' ', '-')
            val n = seen.getOrDefault(slug, 0)
            seen[slug] = n + 1
            anchors += if (n == 0) slug else "$slug-$n"
        }
        return anchors
    }

    private companion object {
        const val PAGE = "docs/quickstart-reviewed-memory.md"
        const val LINK_FROM_ROOT = "](docs/quickstart-reviewed-memory.md)"

        val SECTIONS = listOf(
            "Before you start", "1. Create a vault", "2. Turn on review for one agent",
            "3. Start the engine and the viewer", "4. Connect a client", "5. Let the agent remember",
            "6. Approve or decline", "7. Undo, lint and verify", "Next steps",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")
        val API_PATH = Regex("""/api/v1/[A-Za-z0-9_/{}-]+""")
        val TOOL_MENTION = Regex("""(`[a-z_]+`(?:\s*(?:,\s*(?:and|or)?|and|or|/)\s*`[a-z_]+`)*)\s+(?:MCP\s+)?tools?\b""")

        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("init", "undo-agent", "lint", "audit-verify").forEach {
            assertTrue(it in words, "$PAGE must name `svod-engine $it`")
        }
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run || cmd is Command.Help || cmd is Command.Version
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val help = dev.svod.engine.usageText()
        val notInHelp = words.filter { "svod-engine $it " !in help }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `every App API path the page names is in the contract`() {
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        val paths = Regex("""(?m)^ {2}(/api/v1/[^:\s]+):""").findAll(spec).map { it.groupValues[1] }.toSet()
        val named = codeOf(page).flatMap { code -> API_PATH.findAll(code).map { it.value } }.toSet()
        assertTrue("/api/v1/memory/review" in named, "$PAGE must name /api/v1/memory/review")
        val unknown = named - paths
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths missing from contract/openapi.yaml: $unknown")
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        listOf("remember", "context_pack").forEach { assertTrue(it in named, "$PAGE must name the `$it` tool") }
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
    }

    @Test
    fun `the config snippet turns on review for the init agent`() {
        val snippet = codeOf(page).singleOrNull { "\"agents\"" in it }
        assertNotNull(snippet, "$PAGE must have exactly one config snippet with \"agents\"")
        // Strict decode: SvodConfig.load ignores unknown keys, so a misspelt or renamed field would do nothing.
        val config = Json.decodeFromString(SvodConfig.serializer(), snippet)
        val agent = config.agents.singleOrNull()
        assertNotNull(agent, "$PAGE config snippet must have exactly one agent")
        assertEquals(true, agent.requireReview, "$PAGE config snippet must set \"requireReview\": true")
        assertNotNull(config.webViewerPath, "$PAGE config snippet must set \"webViewerPath\"")
        val init = ConfigInit.generate(Paths.get("svod"), "none", ConfigInit.newToken())
        assertEquals(init.agents.single().agentId, agent.agentId, "$PAGE config snippet must use the agent id init writes")
        assertEquals(init.agents.single().role, agent.role, "$PAGE config snippet must use the role init writes")
        assertTrue("http://${init.host}:${init.appApiPort}/" in page, "$PAGE must use the App API port init writes")
        assertTrue(ConfigInit.mcpUrl(init) in page, "$PAGE must use the MCP URL init writes")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        listOf("../README.md#quickstart", "../README.md#troubleshooting", "../README.md#connecting-an-llm-agent")
            .forEach { assertTrue(it in targets, "$PAGE must link $it") }
        val broken = mutableListOf<String>()
        val anchorCache = mutableMapOf<Path, Set<String>>()
        targets.forEach { target ->
            val file = target.substringBefore('#')
            val anchor = target.substringAfter('#', "")
            val resolved = docsDir.resolve(file).normalize()
            if (!Files.exists(resolved)) {
                broken += "$target (no file)"
            } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorCache.getOrPut(resolved) { anchorsOf(resolved) }) {
                broken += "$target (no heading '#$anchor')"
            }
        }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page is linked from README Quickstart and llms txt Docs`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Quickstart", "README"), "README '## Quickstart' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
    }
}
