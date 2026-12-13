package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-palinode.md honest: it is linked from README, the decision guide and llms.txt; every Svod
 * tool and CLI subcommand it names exists; its tool count matches tools/list; any encryption wording matches
 * docs/security-overview.md; its "no one-call rollback tool" claim matches tools/list; it lists Svod's known gaps;
 * and every Palinode fact is marked ⚠️ with the research date.
 */
class ComparePalinodeDocsConsistencyTest {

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
        const val PAGE = "docs/compare-palinode.md"

        const val RESEARCH_DATE = "2026-12-09"

        val SECTIONS = listOf(
            "What both share",
            "Side by side",
            "Where Palinode is ahead",
            "Where Svod differs",
            "Where Svod has gaps",
            "Sources and date",
        )

        /** Row labels the side-by-side table must carry. */
        val ROWS = listOf(
            "Store of record",
            "Version history and diff",
            "Line attribution",
            "Rollback",
            "Human approval",
            "Access control",
            "Content and secret rules",
            "Multi-host sync",
            "Licence",
        )

        /** Svod tools the page relies on; each must be named on the page and exist in tools/list. */
        val NAMED_TOOLS = listOf("history", "get_revision", "diff", "blame", "write", "restore")

        /** Svod's known gaps (docs/security-overview.md '## Known gaps') the gaps section must name. */
        val GAPS = listOf(
            "No encryption at rest", "outside anchor", "cut lines off the end", "SSO", "SCIM", "expiry",
            "not a security boundary", "SOC 2", "rotation or retention", "Purge does not rewrite git history",
            "secret scan has exceptions", "HIPAA", "hash-less lines at the start",
        )

        /** Substrings that would make an advertised tool a way for an agent to roll a note back in one call. */
        val ROLLBACK_WORDS = listOf("rollback", "roll_back", "revert", "undo")

        /** Wording that ties an encryption statement to the host-level encryption the security overview describes. */
        val ENCRYPTION_BASIS = Regex("""\bhost volume\b|\bfull-disk\b|security-overview\.md""", RegexOption.IGNORE_CASE)

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().trim() == "# Svod vs Palinode", "$PAGE must start with '# Svod vs Palinode'")
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the Palinode facts in the introduction are marked and dated`() {
        val intro = page.lines().drop(1).takeWhile { !it.startsWith("## ") }.joinToString(" ")
        assertTrue("Palinode is reported" in intro, "$PAGE introduction must describe Palinode as reported")
        assertTrue("⚠️" in intro && RESEARCH_DATE in intro, "$PAGE introduction's Palinode facts must be marked ⚠️ with $RESEARCH_DATE")
    }

    @Test
    fun `the page is linked from README, the decision guide and llms txt`() {
        assertTrue(
            "](docs/compare-palinode.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE",
        )
        val guide = read("docs/choose-memory-tool.md")
        assertTrue(
            "](compare-palinode.md)" in section("Find your situation", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## Find your situation' does not link $PAGE",
        )
        assertTrue(
            "](compare-palinode.md)" in section("All comparison pages", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## All comparison pages' does not link $PAGE",
        )
        assertTrue(
            "](docs/compare-palinode.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE",
        )
    }

    @Test
    fun `every Palinode cell in the side-by-side table is marked and dated`() {
        val lines = section("Side by side").lines()
        assertTrue(lines.any { it.trim() == "| | Svod | Palinode |" }, "$PAGE table header must be '| | Svod | Palinode |'")
        val rows = lines.filter { it.startsWith("| **") }
        val missing = ROWS.filter { label -> rows.none { it.startsWith("| **$label**") } }
        assertTrue(missing.isEmpty(), "$PAGE side-by-side table is missing rows: $missing")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            val theirs = cells.getOrNull(2).orEmpty()
            cells.size != 3 || "⚠️" !in theirs || RESEARCH_DATE !in theirs
        }
        assertTrue(bad.isEmpty(), "$PAGE Palinode cells must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the Where Palinode is ahead section is not empty and every bullet is marked and dated`() {
        val bullets = bullets("Where Palinode is ahead")
        assertTrue(bullets.size >= 2, "$PAGE '## Where Palinode is ahead' needs at least two '- ' bullets")
        val bad = bullets.filter { "⚠️" !in it || RESEARCH_DATE !in it }
        assertTrue(bad.isEmpty(), "$PAGE 'Where Palinode is ahead' bullets must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `every Palinode mention in What both share is marked and dated`() {
        val items = bullets("What both share")
        assertTrue(items.isNotEmpty(), "$PAGE '## What both share' has no bullets")
        val bad = items.filter { "Palinode" in it && ("⚠️" !in it || RESEARCH_DATE !in it) }
        assertTrue(bad.isEmpty(), "$PAGE Palinode facts in 'What both share' must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `every Palinode mention in Where Svod differs is marked and dated`() {
        val items = bullets("Where Svod differs")
        assertTrue(items.size >= 2, "$PAGE '## Where Svod differs' needs at least two '- ' bullets")
        val bad = items.filter { "Palinode" in it && ("⚠️" !in it || RESEARCH_DATE !in it) }
        assertTrue(bad.isEmpty(), "$PAGE Palinode facts in 'Where Svod differs' must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the page describes Svod's rollback path as it is`() {
        val rollbackTools = ADVERTISED_TOOLS.filter { tool -> ROLLBACK_WORDS.any { it in tool.lowercase() } }
        assertTrue(rollbackTools.isEmpty(), "tools/list now has rollback-like tools $rollbackTools; update $PAGE")
        assertTrue("No one-call rollback tool" in page, "$PAGE must say Svod has no one-call rollback tool")
        assertTrue("restore" in ADVERTISED_TOOLS, "tools/list no longer has `restore`; update $PAGE")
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
    fun `every tool count on the page equals the advertised tool list`() {
        val count = ADVERTISED_TOOLS.size
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(matches.isNotEmpty(), "$PAGE states no MCP tool count")
        val wrong = matches.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `every encryption statement matches the security overview`() {
        val bad = page.lines().withIndex()
            // Bare "host" would also match "self-hosted", so only the overview's own wording counts.
            .filter { (_, line) -> "encrypt" in line.lowercase() && !ENCRYPTION_BASIS.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(bad.isEmpty(), "$PAGE lines mentioning encryption must say host volume or full-disk or link security-overview.md: $bad")
        assertTrue(
            "security-overview.md#encryption-at-rest" in page,
            "$PAGE must link docs/security-overview.md#encryption-at-rest",
        )
    }

    @Test
    fun `the page does not claim a merge authority the shipped sync lacks`() {
        // SyncEngine is symmetric (no authority/replica); see docs/runbook-central-instance.md section 10.
        assertTrue("merge authority" !in page.lowercase(), "$PAGE must not claim a designated merge authority")
    }

    @Test
    fun `the gaps section names Svod's known gaps`() {
        val gaps = section("Where Svod has gaps")
        val missing = GAPS.filter { it !in gaps }
        assertTrue(missing.isEmpty(), "$PAGE '## Where Svod has gaps' does not mention: $missing")
        assertTrue(
            "security-overview.md#known-gaps" in gaps,
            "$PAGE '## Where Svod has gaps' must link docs/security-overview.md#known-gaps",
        )
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue(RESEARCH_DATE in sources, "$PAGE '## Sources and date' must give the research date $RESEARCH_DATE")
        assertTrue("security-overview.md" in sources, "$PAGE '## Sources and date' must link docs/security-overview.md")
        assertTrue("adr/0018-" in sources, "$PAGE '## Sources and date' must link ADR-0018")
        assertTrue("adr/0020-" in sources, "$PAGE '## Sources and date' must link ADR-0020")
        val sourceLines = sectionLines("Sources and date")
        val undated = page.lines().withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
    }
}
