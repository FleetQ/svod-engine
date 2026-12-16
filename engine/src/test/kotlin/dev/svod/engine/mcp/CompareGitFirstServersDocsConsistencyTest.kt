package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-git-first-servers.md honest: it is linked from README, the decision guide and llms.txt; every
 * Svod tool and CLI subcommand it names exists; its tool count matches tools/list; it lists Svod's known gaps; and
 * every mnemonic and memory-mcp fact is marked ⚠️ with a date.
 */
class CompareGitFirstServersDocsConsistencyTest {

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
        const val PAGE = "docs/compare-git-first-servers.md"

        const val RESEARCH_DATE = "2026-12-13"

        val SECTIONS = listOf(
            "What the three share",
            "Decision points side by side",
            "When mnemonic or memory-mcp fits better",
            "Where Svod has gaps",
            "Sources and date",
        )

        /** Row labels the decision table must carry. */
        val ROWS = listOf(
            "Store of record",
            "Licence",
            "Embeddings",
            "Soft delete and restore",
            "History",
            "Undo",
            "Human approval",
            "Verifiable audit log",
            "Access control",
        )

        /** Svod tools the page relies on; each must be named on the page and exist in tools/list. */
        val NAMED_TOOLS = listOf("delete", "restore", "history", "get_revision", "extract_memories")

        /** Svod's known gaps (docs/security-overview.md '## Known gaps') the gaps section must name. */
        val GAPS = listOf(
            "SSO", "SCIM", "expiry", "outside anchor", "cut lines off the end", "rotation or retention",
            "encryption at rest", "Purge does not rewrite git history", "secret scan has exceptions", "SOC 2", "HIPAA",
            "hash-less lines at the start",
        )

        /** Substrings that would make an advertised tool a way for an agent to bring back or roll back a note. */
        val RESTORE_WORDS = listOf("restore", "undelete", "untrash", "undo", "revert", "rollback")

        val URL = Regex("""https?://""")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(
            page.lines().first().trim() == "# Svod vs mnemonic and memory-mcp",
            "$PAGE must start with '# Svod vs mnemonic and memory-mcp'",
        )
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the competitor facts in the introduction are marked and dated`() {
        val intro = page.lines().drop(1).takeWhile { !it.startsWith("## ") }.joinToString(" ")
        assertTrue("mnemonic" in intro && "memory-mcp" in intro && "reported" in intro, "$PAGE introduction must describe both tools as reported")
        assertTrue("⚠️" in intro && RESEARCH_DATE in intro, "$PAGE introduction's facts must be marked ⚠️ with $RESEARCH_DATE")
        assertTrue("not reported" in intro, "$PAGE introduction must say 'not reported' instead of claiming a lack")
        assertTrue("compare-reviewed-memory.md" in intro, "$PAGE introduction must say memory-mcp is not agent-memory-mcp and link it")
    }

    @Test
    fun `the page is linked from README, the decision guide and llms txt`() {
        assertTrue(
            "](docs/compare-git-first-servers.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE",
        )
        val guide = read("docs/choose-memory-tool.md")
        assertTrue(
            "](compare-git-first-servers.md)" in section("Find your situation", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## Find your situation' does not link $PAGE",
        )
        assertTrue(
            "](compare-git-first-servers.md)" in section("Git-first memory servers", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## Git-first memory servers' does not link $PAGE",
        )
        assertTrue(
            "](compare-git-first-servers.md)" in section("All comparison pages", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## All comparison pages' does not link $PAGE",
        )
        assertTrue(
            "](docs/compare-git-first-servers.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE",
        )
    }

    @Test
    fun `every competitor cell in the decision table is marked and dated`() {
        val lines = section("Decision points side by side").lines()
        assertTrue(
            lines.any { it.trim() == "| | Svod | mnemonic | memory-mcp |" },
            "$PAGE table header must be '| | Svod | mnemonic | memory-mcp |'",
        )
        val rows = lines.filter { it.startsWith("| **") }
        val missing = ROWS.filter { label -> rows.none { it.startsWith("| **$label**") } }
        assertTrue(missing.isEmpty(), "$PAGE decision table is missing rows: $missing")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 4 || listOf(2, 3).any { "⚠️" !in cells[it] || RESEARCH_DATE !in cells[it] }
        }
        assertTrue(bad.isEmpty(), "$PAGE competitor cells must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the fits better section is marked and dated and names both tools`() {
        val bullets = bullets("When mnemonic or memory-mcp fits better")
        assertTrue(bullets.size >= 2, "$PAGE '## When mnemonic or memory-mcp fits better' needs at least two '- ' bullets")
        assertTrue(bullets.any { "memory-mcp" in it && "Rust" in it }, "$PAGE fits-better section must name memory-mcp's Rust implementation")
        assertTrue(bullets.any { "mnemonic" in it }, "$PAGE fits-better section must name mnemonic")
        val bad = bullets.filter { "⚠️" !in it || RESEARCH_DATE !in it }
        assertTrue(bad.isEmpty(), "$PAGE fits-better bullets must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `every competitor mention in What the three share is marked and dated`() {
        val items = bullets("What the three share")
        assertTrue(items.isNotEmpty(), "$PAGE '## What the three share' has no bullets")
        val bad = items.filter { ("mnemonic" in it || "memory-mcp" in it) && ("⚠️" !in it || RESEARCH_DATE !in it) }
        assertTrue(bad.isEmpty(), "$PAGE competitor facts in 'What the three share' must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the Svod licence and embedder claims match the repository`() {
        assertTrue("Apache-2.0" in page, "$PAGE must state Svod's Apache-2.0 licence")
        assertTrue("Apache License" in read("LICENSE"), "LICENSE is no longer Apache")
        val readme = read("README.md")
        listOf("onnx-local", "local-ollama", "remote-openai", "none").forEach {
            assertTrue("`$it`" in page, "$PAGE must name the `$it` embedder")
            assertTrue("`$it`" in readme, "README no longer names the `$it` embedder")
        }
    }

    @Test
    fun `every Svod tool and CLI command the page names exists`() {
        val missingOnPage = NAMED_TOOLS.filter { "`$it`" !in page }
        assertTrue(missingOnPage.isEmpty(), "$PAGE does not name these tools: $missingOnPage")
        val unknown = NAMED_TOOLS.filter { it !in ADVERTISED_TOOLS }
        assertTrue(unknown.isEmpty(), "$PAGE names tools missing from tools/list: $unknown")

        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("audit-verify" in commands, "$PAGE must name `svod-engine audit-verify`")
        assertTrue("undo-agent" in commands, "$PAGE must name `svod-engine undo-agent`")
        val badCommands = commands.filter { cmd ->
            when (parseCommand(arrayOf(cmd))) {
                is Command.Run, is Command.Unknown, Command.Help, Command.Version -> true
                else -> false
            }
        }
        assertTrue(badCommands.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $badCommands")
    }

    @Test
    fun `the page describes Svod's restore and undo paths as they are`() {
        val restoreTools = ADVERTISED_TOOLS.filter { tool -> RESTORE_WORDS.any { it in tool.lowercase() } }
        assertTrue(restoreTools == listOf("restore"), "tools/list restore-like tools are now $restoreTools; update $PAGE")
        assertTrue(
            "none of them rolls a note back" in page.replace(Regex("""\s+"""), " "),
            "$PAGE must say no MCP tool rolls a note back in one call",
        )
        val table = section("Decision points side by side").lines()
        val restoreCell = svodCell(table, "Soft delete and restore")
        assertTrue("`restore`" in restoreCell, "$PAGE must say Svod agents restore through the MCP `restore` tool")
        assertTrue("`file/restore`" in restoreCell, "$PAGE must say Svod restores through the App API `file/restore`")
        assertTrue("web viewer" in restoreCell, "$PAGE must say Svod restores through the web viewer")
        val undoCell = svodCell(table, "Undo")
        assertTrue("`file/revert`" in undoCell, "$PAGE Undo row must name the App API `file/revert` single-note revert")
        assertTrue("`svod-engine undo-agent`" in undoCell, "$PAGE Undo row must name `svod-engine undo-agent`")
        assertTrue("Memory review queue" in undoCell, "$PAGE Undo row must name the Memory review queue")
        val contract = read("contract/openapi.yaml")
        listOf("file/restore", "file/revert").forEach {
            assertTrue("/api/v1/$it:" in contract, "$PAGE names App API `$it`, which contract/openapi.yaml no longer has")
        }
    }

    /** The Svod cell of the decision-table row labelled [label]. */
    private fun svodCell(table: List<String>, label: String): String =
        table.firstOrNull { it.startsWith("| **$label**") }.orEmpty()
            .trim().removePrefix("|").removeSuffix("|").split('|').getOrNull(1).orEmpty()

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
    fun `the gaps section names Svod's known gaps`() {
        val gaps = section("Where Svod has gaps")
        val missing = GAPS.filter { it !in gaps }
        assertTrue(missing.isEmpty(), "$PAGE '## Where Svod has gaps' does not mention: $missing")
        assertTrue("security-overview.md" in gaps, "$PAGE '## Where Svod has gaps' must link docs/security-overview.md")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue(RESEARCH_DATE in sources, "$PAGE '## Sources and date' must give the research date $RESEARCH_DATE")
        assertTrue("security-overview.md" in sources, "$PAGE '## Sources and date' must link docs/security-overview.md")
        assertTrue("adr/0001-" in sources, "$PAGE '## Sources and date' must link ADR-0001")
        assertTrue("adr/0018-" in sources, "$PAGE '## Sources and date' must link ADR-0018")
        assertTrue("adr/0020-" in sources, "$PAGE '## Sources and date' must link ADR-0020")
        assertTrue("LICENSE" in sources, "$PAGE '## Sources and date' must link the LICENSE")
        assertTrue("migrate-from-markdown-memory.md" in sources, "$PAGE '## Sources and date' must link the migration guide")
        assertTrue(!URL.containsMatchIn(page), "$PAGE must not carry repository URLs for mnemonic or memory-mcp")
    }
}
