package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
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
 * Keeps docs/quickstart-reviewed-memory.md honest: its sections exist, every `svod-engine` subcommand,
 * App API path and MCP tool it names is real, its config snippet turns review on for the agent `init` writes,
 * its relative links resolve, and README Quickstart and llms.txt link to it.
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

    private fun contractPaths(): Set<String> {
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        return Regex("""(?m)^ {2}(/api/v1/[^:]+):""").findAll(spec).map { it.groupValues[1] }.toSet()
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

        val LENIENT_JSON = Json { ignoreUnknownKeys = true }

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
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `every App API path the page names is in the contract`() {
        val paths = codeOf(page).flatMap { API_PATH.findAll(it).map { m -> m.value } }.distinct()
        assertTrue("/api/v1/memory/review" in paths, "$PAGE must name /api/v1/memory/review")
        val known = contractPaths()
        assertTrue("/api/v1/memory/review" in known, "contract paths not read correctly: $known")
        val unknown = paths.filter { it !in known }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths missing from contract/openapi.yaml: $unknown")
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
    fun `the config snippet turns on review for the init agent`() {
        val snippet = assertNotNull(codeOf(page).firstOrNull { "\"agents\"" in it }, "$PAGE has no config snippet with \"agents\"")
        // Decoded like the engine loads a config (unknown keys ignored), so a misnamed or misplaced key lands nowhere.
        val doc = LENIENT_JSON.decodeFromString(SvodConfig.serializer(), snippet)
        val docAgent = assertNotNull(doc.agents.singleOrNull(), "$PAGE config snippet must hold exactly one agent")
        assertEquals(true, docAgent.requireReview, "$PAGE config must set \"requireReview\": true on the agent")
        assertTrue("webViewerPath" !in page, "$PAGE must not set webViewerPath: the viewer is built in")
        assertTrue("http://127.0.0.1:7517/" in page, "$PAGE must name the viewer URL")
        assertTrue("checkout" !in page, "$PAGE must not ask for a checkout")
        val initAgent = ConfigInit.generate(Paths.get("svod"), "none", ConfigInit.newToken()).agents.single()
        assertEquals(initAgent.agentId, docAgent.agentId, "$PAGE agentId must match what init writes")
        assertEquals(initAgent.role, docAgent.role, "$PAGE role must match what init writes")
        assertEquals(initAgent.name, docAgent.name, "$PAGE name must match what init writes")
    }

    @Test
    fun `the page shows init --demo`() {
        val line = codeOf(page).flatMap { it.lines() }.firstOrNull { "svod-engine init" in it && "--demo" in it }
        assertNotNull(line, "$PAGE must show a `svod-engine init ... --demo` line")
    }

    @Test
    fun `step 6 shows the terminal review with a revision on approve and decline`() {
        val lines = codeOf(section(page, "6. Approve or decline", PAGE)).flatMap { it.lines() }
            .filter { "svod-engine review " in it }
        for (verb in listOf("list", "show", "approve", "decline")) {
            val matching = lines.filter { Regex("""\s$verb(\s|$)""").containsMatchIn(it) }
            assertTrue(matching.isNotEmpty(), "$PAGE step 6 must show `svod-engine review ... $verb`: $lines")
            if (verb == "approve" || verb == "decline") {
                assertTrue(matching.all { "--revision" in it }, "$PAGE step 6 $verb lines need --revision: $matching")
            }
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
