package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.migrate.ClaudeMemoryImport
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/migrate-from-claude-code-memory.md honest: its sections exist, every `svod-engine` subcommand and
 * MCP tool it names is real, its import usage matches the engine, it names no App API import format the engine
 * lacks, it does not claim the import goes through review, its relative links resolve, and README and llms.txt link it.
 */
class MigrateFromClaudeCodeMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** The text of [text] from the `## <heading>` line up to the next `## ` heading. */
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

    /** The `format` enum of ImportRequest in contract/openapi.yaml. */
    private fun importFormats(): Set<String> {
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        val start = spec.indexOf("\n    ImportRequest:")
        assertTrue(start >= 0, "contract/openapi.yaml has no ImportRequest schema")
        val end = Regex("""\n {4}\S""").find(spec, start + 1)?.range?.first ?: spec.length
        val schema = spec.substring(start, end)
        val format = schema.indexOf("\n        format:")
        assertTrue(format >= 0, "ImportRequest has no format property")
        val enum = requireNotNull(Regex("""enum:\s*\[([^\]]*)]""").find(schema, format)) { "ImportRequest.format has no enum" }
        return enum.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    private companion object {
        const val PAGE = "docs/migrate-from-claude-code-memory.md"
        const val LINK_FROM_ROOT = "](docs/migrate-from-claude-code-memory.md)"
        const val USAGE = "import-claude-memory <config.json> <memory-dir> [into]"
        const val NO_API_FORMAT = "There is no App API import format for Claude Code memory"

        val SECTIONS = listOf(
            "Where Claude Code keeps memory", "Before you start", "Importing into Svod",
            "What the import produces", "What is not imported", "Reviewing what you imported", "Connect Claude Code",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")

        /** A backticked name, or a list of them joined by commas / and / or, followed by "tool(s)". */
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
    fun `every svod-engine subcommand the page names exists`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        assertTrue("import-claude-memory" in words, "$PAGE must name `svod-engine import-claude-memory`")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `the import command line matches the engine usage`() {
        assertTrue("svod-engine $USAGE" in usageText(), "the engine's usage no longer contains 'svod-engine $USAGE'")
        assertTrue(USAGE in page, "$PAGE must contain the usage '$USAGE'")
        assertTrue("`${ClaudeMemoryImport.TAG}`" in page, "$PAGE must name the default prefix `${ClaudeMemoryImport.TAG}`")
        assertTrue("import: " in page && "imported," in page && "unchanged," in page && "skipped" in page,
            "$PAGE must show the import output line")
    }

    @Test
    fun `the page names no App API import format the engine lacks`() {
        val formats = importFormats()
        assertTrue("mem0" in formats, "ImportRequest.format enum not read correctly: $formats")
        val used = Regex(""""format"\s*:\s*"([^"]+)"""").findAll(page).map { it.groupValues[1] }.toSet()
        val unknown = used - formats
        assertTrue(unknown.isEmpty(), "$PAGE names import formats the App API does not accept: $unknown")
        if (ClaudeMemoryImport.TAG in formats) {
            assertTrue(NO_API_FORMAT !in page, "$PAGE says '$NO_API_FORMAT' but ImportRequest.format now has claude-memory")
        } else {
            assertTrue(NO_API_FORMAT in page, "$PAGE must say '$NO_API_FORMAT'")
            assertTrue(
                "format=claude-memory" !in page && "format: claude-memory" !in page,
                "$PAGE names a claude-memory App API format the engine lacks",
            )
        }
    }

    @Test
    fun `the page does not claim the import goes through review`() {
        val review = section(page, "Reviewing what you imported", PAGE)
        assertTrue("claude-memory-import" in review, "$PAGE review section must name the author 'claude-memory-import'")
        // The importer writes straight into the vault: say so, and never offer a review flag it does not have.
        assertTrue("do not go through the review queue" in review, "$PAGE must say imports do not go through the review queue")
        val reviewFlag = codeOf(page).filter { "import-claude-memory" in it && "--review" in it }
        assertTrue(reviewFlag.isEmpty(), "$PAGE offers a --review flag import-claude-memory does not have: $reviewFlag")
        assertTrue(
            "svod-engine agent-report" in review || "svod-engine undo-agent" in review,
            "$PAGE review section must name `svod-engine agent-report` or `svod-engine undo-agent`",
        )
        // Import commits carry no Svod-Agent trailer and the importer is not a configured agent, so agent-report
        // only counts them in its "by others" total.
        if ("svod-engine agent-report" in review) {
            assertTrue("by others" in review, "$PAGE must say agent-report counts the import only under 'by others'")
            assertTrue("list agents with" !in review, "$PAGE must not suggest agent-report lists the import as an agent")
        }
        // undo-agent by email matches every importer, since they all commit as import@svod.localhost.
        if ("svod-engine undo-agent" in review && "import@svod.localhost" in review) {
            listOf("Obsidian", "Notion", "Basic Memory", "Mem0", "preview").forEach {
                assertTrue(it in review, "$PAGE must warn that the import email is shared (missing '$it')")
            }
        }
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        assertTrue("search" in named, "$PAGE must name the `search` MCP tool")
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        val wrong = matches.filter { it.groupValues[1].toInt() != ADVERTISED_TOOLS.size }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be ${ADVERTISED_TOOLS.size} (tools/list): $wrong")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        assertTrue("connect-clients.md#claude-code" in targets, "$PAGE must link connect-clients.md#claude-code")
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
    fun `the page is linked from README and llms txt`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        val featureRow = requireNotNull(readme.lines().firstOrNull { it.startsWith("| **Claude Code memory import**") }) {
            "README has no '| **Claude Code memory import**' feature row"
        }
        assertTrue(LINK_FROM_ROOT in featureRow, "README's Claude Code memory import row must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
    }
}
