package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.usageText
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Keeps docs/solo-local-quickstart.md honest: its sections exist, every `svod-engine` subcommand and MCP tool it
 * names is real, its MCP URL and vault folder are the ones `init` writes, its client setups match what `init` prints,
 * `doctor` runs before the engine starts, its relative links resolve, and README Quickstart and llms.txt link to it.
 */
class SoloLocalQuickstartDocsConsistencyTest {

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
        const val PAGE = "docs/solo-local-quickstart.md"
        const val LINK_FROM_ROOT = "](docs/solo-local-quickstart.md)"
        const val TOKEN_PLACEHOLDER = "PASTE-YOUR-AGENT-TOKEN"

        val SECTIONS = listOf(
            "Before you start", "1. Create a local vault", "2. Start the engine",
            "3. Connect Claude Code or Cursor", "4. Let the agent remember", "5. Optional: open the vault in Obsidian",
            "When to move to a shared engine",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")
        val TOOL_MENTION = Regex("""(`[a-z_]+`(?:\s*(?:,\s*(?:and|or)?|and|or|/)\s*`[a-z_]+`)*)\s+(?:MCP\s+)?tools?\b""")
        val URL = Regex("""https?://[^\s"'`)]+""")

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
        listOf("init", "doctor", "import").forEach {
            assertTrue(it in words, "$PAGE must name `svod-engine $it`")
        }
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `doctor runs before the engine starts`() {
        // doctor is a pre-start check: against a running engine it warns that the ports are taken and says to stop it.
        val lines = codeOf(page).flatMap { it.lines() }.map { it.trim() }
        val doctor = lines.indexOfFirst { it.startsWith("svod-engine doctor ") }
        val start = lines.indexOfFirst {
            it.startsWith("svod-engine ") && parseCommand(it.split(Regex("\\s+")).drop(1).toTypedArray()) is Command.Run
        }
        assertTrue(doctor >= 0 && start >= 0, "$PAGE must show `svod-engine doctor` and the start command")
        assertTrue(doctor < start, "$PAGE must run `svod-engine doctor` before starting the engine")
    }

    @Test
    fun `the MCP URL matches what init writes`() {
        val url = ConfigInit.mcpUrl(ConfigInit.generate(Paths.get("svod"), "none", ConfigInit.newToken()))
        val code = codeOf(page)
        assertTrue(code.any { url in it }, "$PAGE must show the MCP URL $url in code")
        val urls = code.flatMap { URL.findAll(it).map { m -> m.value } }.distinct()
        val other = urls.filter { it != url }
        assertTrue(other.isEmpty(), "$PAGE code shows URLs other than $url: $other")
    }

    @Test
    fun `the page names the vault folder init writes`() {
        val dir = Paths.get("svod")
        val vault = Paths.get(ConfigInit.generate(dir, "none", ConfigInit.newToken()).vaultPath)
        val shown = "~/svod/" + dir.toAbsolutePath().relativize(vault).toString().replace('\\', '/')
        assertTrue(codeOf(page).any { shown in it }, "$PAGE must name the vault folder $shown in code")
    }

    @Test
    fun `the page shows Claude Code and Cursor setups as init prints them`() {
        val config = ConfigInit.generate(Paths.get("svod"), "none", ConfigInit.newToken())
        val code = codeOf(page)
        val claudeLine = ConfigInit.claudeCodeLine(config, TOKEN_PLACEHOLDER)
        assertTrue(
            code.flatMap { it.lines() }.any { it.trim() == claudeLine },
            "$PAGE must show the Claude Code line init prints: $claudeLine",
        )
        val block = assertNotNull(
            code.firstOrNull { "\"mcpServers\"" in it && "\"svod-memory\"" in it },
            "$PAGE must show a JSON block with \"mcpServers\" and \"svod-memory\"",
        )
        assertEquals(
            Json.parseToJsonElement(ConfigInit.mcpServersJson(config, TOKEN_PLACEHOLDER)),
            Json.parseToJsonElement(block),
            "$PAGE Cursor JSON must match the entry init prints",
        )
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        listOf("remember", "context_pack").forEach { assertTrue(it in named, "$PAGE must name the `$it` MCP tool") }
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
        val counts = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(counts.isEmpty(), "$PAGE must state no tool count: ${counts.map { it.value }}")
    }

    @Test
    fun `the upgrade section links the team pages`() {
        val upgrade = section(page, "When to move to a shared engine", PAGE)
        listOf("runbook-central-instance.md", "use-case-coding-agent-team.md", "use-case-compliance-audit.md").forEach {
            assertTrue(linkTargets(upgrade).any { t -> t.substringBefore('#') == it }, "$PAGE upgrade section must link $it")
        }
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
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
        val own = anchorsOf(pagePath)
        val inPage = Regex("""\]\(#([^)\s]+)\)""").findAll(page).map { it.groupValues[1] }
            .filter { it !in own }.toList()
        assertTrue(inPage.isEmpty(), "$PAGE has broken in-page anchors: $inPage")
    }

    @Test
    fun `the page is linked from README Quickstart and llms txt Docs`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Quickstart", "README"), "README '## Quickstart' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
    }
}
