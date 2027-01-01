package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.DemoVault
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.parseCommand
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
 * Keeps docs/demo-script.md honest: its sections and timeline exist, every `svod-engine` subcommand, App API
 * path, MCP tool, demo path and config snippet it names is real, its relative links resolve, and README,
 * llms.txt and the docs map link to it.
 */
class DemoScriptDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun section(text: String, heading: String, name: String, level: String = "## "): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith(level) && it.removePrefix(level).trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '$level$heading' section")
        val end = (start + 1 until lines.size).firstOrNull {
            lines[it].startsWith("## ") || lines[it].startsWith(level)
        } ?: lines.size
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

    /** GitHub-style heading anchors, as in EvaluateSvodDocsConsistencyTest. */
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

    /** The "1." … "6." headings' texts, in page order. */
    private fun numberedSteps(): List<String> =
        page.lines().filter { NUMBERED_STEP.containsMatchIn(it) }.map { it.removePrefix("## ").trim() }

    private companion object {
        const val PAGE = "docs/demo-script.md"
        const val LINK_FROM_ROOT = "](docs/demo-script.md)"
        const val LINK_FROM_DOCS = "](demo-script.md)"

        val SECTIONS = listOf(
            "Before the call", "Timeline", "1. Set the scene", "2. An agent writes, a reviewer approves",
            "3. Search finds it", "4. Agent isolation", "5. Audit", "6. Evidence", "Objection handling", "After the call",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")
        val API_PATH = Regex("""/api/v1/[A-Za-z0-9_/{}-]+""")
        val TOOL_MENTION = Regex("""(`[a-z_]+`(?:\s*(?:,\s*(?:and|or)?|and|or|/)\s*`[a-z_]+`)*)\s+(?:MCP\s+)?tools?\b""")
        val NUMBERED_STEP = Regex("""^## \d+\.""")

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
        listOf("init", "doctor", "audit-verify", "undo-agent", "evidence-pack", "review-digest").forEach {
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
    fun `the page says review-digest works while the engine runs`() {
        val step2 = section(page, "2. An agent writes", PAGE)
        assertTrue("works while the engine runs" in step2, "$PAGE step 2 must say review-digest works while the engine runs")
        assertTrue("needs the engine stopped" !in step2, "$PAGE step 2 must not say review-digest needs the engine stopped")
        val stale = page.lines().filter { "review-digest" in it && "engine stopped" in it }
        assertTrue(stale.isEmpty(), "$PAGE still says review-digest needs the engine stopped: $stale")
    }

    @Test
    fun `the page shows init --demo and the seeded demo paths`() {
        val line = codeOf(page).flatMap { it.lines() }.firstOrNull { "svod-engine init" in it && "--demo" in it }
        assertNotNull(line, "$PAGE must show a `svod-engine init ... --demo` line")
        assertTrue(DemoVault.START_PATH in page, "$PAGE must name ${DemoVault.START_PATH}")
        assertTrue(DemoVault.PROVISIONAL_PATH in page, "$PAGE must name ${DemoVault.PROVISIONAL_PATH}")
    }

    @Test
    fun `every App API path the page names is in the contract`() {
        val paths = codeOf(page).flatMap { API_PATH.findAll(it).map { m -> m.value } }.distinct()
        assertTrue("/api/v1/memory/review" in paths, "$PAGE must name /api/v1/memory/review")
        val known = contractPaths()
        assertTrue("/api/v1/memory/review" in known, "contract paths not read correctly: $known")
        val unknown = paths.filter { it !in known }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths missing from contract/openapi.yaml: $unknown")
        val review = section(page, "2. An agent writes", PAGE)
        assertTrue("\"action\": \"approve\"" in review, "$PAGE step 2 must post \"action\": \"approve\"")
        assertTrue("expectedRevision" in review, "$PAGE step 2 must post the expectedRevision")
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        listOf("remember", "search").forEach { assertTrue(it in named, "$PAGE must name the `$it` MCP tool") }
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
        val counts = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(counts.isEmpty(), "$PAGE must state no tool count: ${counts.map { it.value }}")
    }

    @Test
    fun `the isolation config snippet decodes into two distinct agents`() {
        val snippet = assertNotNull(codeOf(page).firstOrNull { "\"agents\"" in it }, "$PAGE has no config snippet with \"agents\"")
        val doc = LENIENT_JSON.decodeFromString(SvodConfig.serializer(), snippet)
        assertEquals(2, doc.agents.size, "$PAGE config snippet must hold exactly two agents")
        assertEquals(2, doc.agents.map { it.agentId }.distinct().size, "$PAGE agents need different agentIds")
        assertEquals(2, doc.agents.map { it.token }.distinct().size, "$PAGE agents need different tokens")
        assertTrue(doc.agents.any { it.requireReview == true }, "$PAGE one agent must set \"requireReview\": true")
        assertTrue(doc.agents.any { !it.writePaths.isNullOrEmpty() }, "$PAGE one agent must set \"writePaths\"")
        // The snippet omits the vault path init wrote; with one filled in, the engine must accept it as is.
        val errors = doc.copy(vaultPath = "/tmp/svod-demo/vault").validate()
        assertTrue(errors.isEmpty(), "$PAGE config snippet is rejected by the engine: $errors")
    }

    @Test
    fun `the timeline adds up to at most ten minutes`() {
        val rows = section(page, "Timeline", PAGE).lines().filter { it.trim().startsWith("|") }
            .map { line -> line.trim().trim('|').split('|').map { it.trim() } }
        val header = assertNotNull(rows.firstOrNull(), "$PAGE timeline has no table")
        val column = header.indexOfFirst { it.equals("Minutes", ignoreCase = true) }
        assertTrue(column >= 0, "$PAGE timeline has no Minutes column")
        val body = rows.drop(2)
        val steps = numberedSteps()
        assertTrue(steps.isNotEmpty(), "$PAGE has no numbered steps")
        assertEquals(steps.size, body.size, "$PAGE timeline needs one row per numbered step")
        steps.zip(body).forEach { (step, row) ->
            val number = step.substringBefore('.')
            assertTrue(row.first().startsWith("$number."), "$PAGE timeline row '${row.first()}' does not match step '$step'")
        }
        val minutes = body.map { row ->
            assertNotNull(row.getOrNull(column)?.toIntOrNull(), "$PAGE timeline row '${row.first()}' has no whole minutes")
        }
        assertTrue(minutes.sum() <= 10, "$PAGE timeline adds up to ${minutes.sum()} minutes")
    }

    @Test
    fun `every step has an expected output and an objection with a doc link`() {
        val steps = numberedSteps()
        assertEquals(6, steps.size, "$PAGE must have steps 1 to 6")
        steps.forEach { step ->
            val body = section(page, step, PAGE)
            assertTrue("Expected output" in body, "$PAGE step '$step' has no 'Expected output'")
            val objection = assertNotNull(
                body.lines().firstOrNull { it.startsWith("Objection:") },
                "$PAGE step '$step' has no 'Objection:' line",
            )
            val docs = linkTargets(objection).filter { isRelative(it) && it.substringBefore('#').endsWith(".md") }
            assertTrue(docs.isNotEmpty(), "$PAGE step '$step' objection needs a relative .md link")
        }
    }

    @Test
    fun `step 3 retires a memory in the web viewer`() {
        val step3 = section(page, "3. Search finds it", PAGE)
        for (needle in listOf("web viewer", "**Retire**", "Recently decided", "http://127.0.0.1:7517/")) {
            assertTrue(needle in step3, "$PAGE step 3 must mention $needle")
        }
        assertTrue(step3.indexOf("**Retire**") < step3.indexOf("Objection:"), "$PAGE step 3 retires before the objection")
    }

    @Test
    fun `step 3 shows who wrote the memory before retiring it`() {
        val step3 = section(page, "3. Search finds it", PAGE)
        val who = step3.indexOf("**Who wrote this**")
        val diff = step3.indexOf("**Show diff**")
        val retire = step3.indexOf("**Retire**")
        assertTrue(who >= 0, "$PAGE step 3 must mention **Who wrote this**")
        assertTrue(diff > who, "$PAGE step 3 must mention **Show diff** after **Who wrote this**")
        assertTrue(retire > diff, "$PAGE step 3 must show the attribution before **Retire**")
    }

    @Test
    fun `every relative link and anchor resolves`() {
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
    fun `the page states no version`() {
        // An IPv4 address such as 127.0.0.1 is not a version.
        val versions = Regex("""(?<![\d.])\d+\.\d+\.\d+(?![\d]|\.\d)""").findAll(page).map { it.value }.toList()
        assertTrue(versions.isEmpty(), "$PAGE must state no version: $versions")
    }

    @Test
    fun `the page is linked from README, llms txt Docs and the docs map`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in readme, "README must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val map = Files.readString(docsDir.resolve("README.md"))
        assertTrue(LINK_FROM_DOCS in section(map, "Buyer", "docs/README.md", "### "), "docs/README.md '### Buyer' must link $LINK_FROM_DOCS")
        assertTrue(LINK_FROM_DOCS in section(map, "All docs by topic", "docs/README.md"), "docs/README.md '## All docs by topic' must link $LINK_FROM_DOCS")
    }
}
