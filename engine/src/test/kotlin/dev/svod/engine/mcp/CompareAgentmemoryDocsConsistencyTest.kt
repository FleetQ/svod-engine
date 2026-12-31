package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.memory.TraceTranscripts
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-agentmemory.md honest: it is linked from README, the decision guide and llms.txt; every Svod
 * tool, extract format, MCP prompt and CLI subcommand it names exists; it describes the hooks as opt-in; its tool
 * count matches tools/list; and every agentmemory fact is marked ⚠️ with a date.
 */
class CompareAgentmemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** The line indices of [text] from the `## <heading>` line up to (not including) the next `## ` heading. */
    private fun sectionLines(heading: String, text: String = page, name: String = PAGE): IntRange {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    /** The text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String, text: String = page, name: String = PAGE): String =
        text.lines().slice(sectionLines(heading, text, name)).joinToString("\n")

    /** The `- ` bullets of a page section, each joined with its indented continuation lines. */
    private fun bullets(heading: String): List<String> {
        val bullets = mutableListOf<StringBuilder>()
        section(heading).lines().drop(1).forEach { line ->
            when {
                line.startsWith("- ") -> bullets += StringBuilder(line)
                line.startsWith("  ") && bullets.isNotEmpty() -> bullets.last().append(' ').append(line.trim())
            }
        }
        return bullets.map { it.toString() }
    }

    private companion object {
        const val PAGE = "docs/compare-agentmemory.md"

        val SECTIONS = listOf(
            "What both share",
            "Where Svod differs",
            "Where agentmemory is ahead",
            "What Svod offers: opt-in Claude Code hooks",
            "Sources and date",
        )

        /** Svod tools the page relies on; each must be named on the page and exist in tools/list. */
        val NAMED_TOOLS = listOf(
            "blame", "history", "recent_changes", "get_revision", "diff", "extract_memories", "context_pack",
        )

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }

        /** The prompt names a WRITE agent sees over a stateless prompts/list, fetched once per test class. */
        val ADVERTISED_PROMPTS: List<String> by lazy { fetchAdvertisedPromptNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().trim() == "# Svod vs agentmemory", "$PAGE must start with '# Svod vs agentmemory'")
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the page is linked from README, the decision guide and llms txt`() {
        assertTrue(
            "](docs/compare-agentmemory.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE",
        )
        assertTrue("](compare-agentmemory.md)" in read("docs/choose-memory-tool.md"), "docs/choose-memory-tool.md does not link $PAGE")
        assertTrue(
            "](docs/compare-agentmemory.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE",
        )
    }

    @Test
    fun `every Svod tool the page names exists`() {
        val missingOnPage = NAMED_TOOLS.filter { "`$it`" !in page }
        assertTrue(missingOnPage.isEmpty(), "$PAGE does not name these tools: $missingOnPage")
        val unknown = NAMED_TOOLS.filter { it !in ADVERTISED_TOOLS }
        assertTrue(unknown.isEmpty(), "$PAGE names tools missing from tools/list: $unknown")
        // Any backticked snake_case identifier is read as a tool name and must exist too.
        val snake = Regex("""`([a-z]+(?:_[a-z]+)+)`""").findAll(page).map { it.groupValues[1] }.toSet()
        val bad = snake.filter { it !in ADVERTISED_TOOLS }
        assertTrue(bad.isEmpty(), "$PAGE names tools that do not exist: $bad")
    }

    @Test
    fun `every extract format, prompt and CLI command the page names exists`() {
        val formats = Regex("""format:\s*\\?"([a-z-]+)\\?"""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("claude-code" in formats, "$PAGE must name the extract_memories format \"claude-code\"")
        // "text" is extract_memories' default plain-transcript format; FORMATS lists only the export readers.
        val badFormats = formats.filter { it != "text" && it !in TraceTranscripts.FORMATS }
        assertTrue(badFormats.isEmpty(), "$PAGE names unknown extract formats: $badFormats")

        val prompts = Regex("""`([a-z_]+)` MCP prompt""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("recall" in prompts, "$PAGE must name the `recall` MCP prompt")
        val badPrompts = prompts.filter { it !in ADVERTISED_PROMPTS }
        assertTrue(badPrompts.isEmpty(), "$PAGE names unknown MCP prompts: $badPrompts")

        // Only inline code counts, so prose such as "svod-engine and ..." is not read as a subcommand.
        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("audit-verify" in commands, "$PAGE must name `svod-engine audit-verify`")
        val badCommands = commands.filter { cmd ->
            when (parseCommand(arrayOf(cmd))) {
                is Command.Run, is Command.Unknown, Command.Help, Command.Version -> true
                else -> false
            }
        }
        assertTrue(badCommands.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $badCommands")
    }

    @Test
    fun `the page describes the hooks as opt-in with captured memories waiting for approval`() {
        val hooks = section("What Svod offers: opt-in Claude Code hooks").replace(Regex("""\s+"""), " ")
        listOf("`svod-engine hook session-start`", "`svod-engine hook session-end`", "opt-in", "wait for approval").forEach {
            assertTrue(it in hooks, "$PAGE hooks section does not say '$it'")
        }
        listOf(page to PAGE, read("docs/choose-memory-tool.md") to "docs/choose-memory-tool.md").forEach { (text, name) ->
            assertTrue("Svod has no hooks" !in text.replace(Regex("""\s+"""), " "), "$name still says Svod has no hooks")
        }
        assertTrue("snapshot" !in page.lowercase(), "$PAGE must not mention snapshots: Svod has no snapshot feature")
    }

    @Test
    fun `every tool count on the page equals the advertised tool list`() {
        val count = ADVERTISED_TOOLS.size
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(matches.isNotEmpty(), "$PAGE states no MCP tool count")
        val wrong = matches.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `the Where agentmemory is ahead section is not empty and every bullet is marked and dated`() {
        val bullets = bullets("Where agentmemory is ahead")
        assertTrue(bullets.size >= 2, "$PAGE '## Where agentmemory is ahead' needs at least two '- ' bullets")
        val bad = bullets.filter { "⚠️" !in it || !DATE.containsMatchIn(it) }
        assertTrue(bad.isEmpty(), "$PAGE 'Where agentmemory is ahead' bullets must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `every agentmemory mention in What both share is marked and dated`() {
        val items = bullets("What both share")
        assertTrue(items.isNotEmpty(), "$PAGE '## What both share' has no bullets")
        val bad = items.filter { "agentmemory" in it && ("⚠️" !in it || !DATE.containsMatchIn(it)) }
        assertTrue(bad.isEmpty(), "$PAGE agentmemory facts in 'What both share' must be marked ⚠️ with a date: $bad")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue("https://github.com/rohitg00/agentmemory" in sources, "$PAGE '## Sources and date' does not link the agentmemory repository")
        assertTrue(DATE.containsMatchIn(sources), "$PAGE '## Sources and date' has no YYYY-MM-DD date")
        val sourceLines = sectionLines("Sources and date")
        val undated = page.lines().withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
    }

    @Test
    fun `every agentmemory cell in the comparison table is marked and dated`() {
        val lines = section("Where Svod differs").lines()
        assertTrue(lines.any { it.trim() == "| | Svod | agentmemory |" }, "$PAGE table header must be '| | Svod | agentmemory |'")
        val rows = lines.filter { it.startsWith("| **") }
        assertTrue(rows.size >= 5, "$PAGE '## Where Svod differs' needs a comparison table, found ${rows.size} rows")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            val theirs = cells.getOrNull(2).orEmpty()
            cells.size != 3 || "⚠️" !in theirs || !DATE.containsMatchIn(theirs)
        }
        assertTrue(bad.isEmpty(), "$PAGE agentmemory cells must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }
}
