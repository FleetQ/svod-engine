package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-hypermnesic.md honest: it is linked from README, the decision guide and llms.txt; every Svod
 * tool and CLI subcommand it names exists; its tool count matches tools/list; its Svod embedder and licence cells
 * match the code and LICENSE; it lists Svod's known gaps; and every Hypermnesic fact is marked ⚠️ with a date.
 */
class CompareHypermnesicDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    private fun sectionLines(heading: String, text: String = page, name: String = PAGE): IntRange {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    private fun section(heading: String, text: String = page, name: String = PAGE): String =
        text.lines().slice(sectionLines(heading, text, name)).joinToString("\n")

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

    /** The Svod cell of the decision-table row labelled [label] (empty when the row is missing). */
    private fun svodCell(label: String): String =
        section("Decision points side by side").lines()
            .firstOrNull { it.startsWith("| **$label**") }.orEmpty()
            .trim().removePrefix("|").removeSuffix("|").split('|').getOrNull(1).orEmpty()

    private companion object {
        const val PAGE = "docs/compare-hypermnesic.md"

        const val RESEARCH_DATE = "2026-12-13"

        val SECTIONS = listOf(
            "What both share",
            "Decision points side by side",
            "Where Hypermnesic is ahead",
            "Where Svod has gaps",
            "Sources and date",
        )

        val ROWS = listOf(
            "Store of record",
            "Commit per memory change",
            "License",
            "Embeddings",
            "Undo",
            "Human approval",
            "Obsidian",
            "Authentication",
        )

        val NAMED_TOOLS = listOf("write", "delete", "move", "restore", "history", "get_revision", "extract_memories")

        val GAPS = listOf(
            "SSO", "SCIM", "expiry", "outside anchor", "cut lines off the end", "rotation or retention",
            "encryption at rest", "Purge does not rewrite git history", "secret scan has exceptions", "SOC 2", "HIPAA",
            "hash-less lines at the start",
        )

        val RESTORE_WORDS = listOf("restore", "undelete", "untrash", "undo")

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(
            page.lines().first().trim() == "# Svod vs Hypermnesic",
            "$PAGE must start with '# Svod vs Hypermnesic'",
        )
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the Hypermnesic facts in the introduction are marked and dated`() {
        val intro = page.lines().drop(1).takeWhile { !it.startsWith("## ") }.joinToString(" ")
        assertTrue(
            "Hypermnesic (leonardsellem) is reported (as of $RESEARCH_DATE)" in intro,
            "$PAGE introduction must describe Hypermnesic as reported (as of $RESEARCH_DATE)",
        )
        assertTrue("⚠️" in intro && RESEARCH_DATE in intro, "$PAGE introduction's facts must be marked ⚠️ with $RESEARCH_DATE")
    }

    @Test
    fun `the page is linked from README, the decision guide and llms txt`() {
        assertTrue(
            "](docs/compare-hypermnesic.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE",
        )
        val guide = read("docs/choose-memory-tool.md")
        assertTrue(
            "](compare-hypermnesic.md)" in section("Find your situation", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## Find your situation' does not link $PAGE",
        )
        assertTrue(
            "](compare-hypermnesic.md)" in section("All comparison pages", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## All comparison pages' does not link $PAGE",
        )
        assertTrue(
            "](docs/compare-hypermnesic.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE",
        )
    }

    @Test
    fun `every Hypermnesic cell in the decision table is marked and dated`() {
        val lines = section("Decision points side by side").lines()
        assertTrue(lines.any { it.trim() == "| | Svod | Hypermnesic |" }, "$PAGE table header must be '| | Svod | Hypermnesic |'")
        val rows = lines.filter { it.startsWith("| **") }
        val missing = ROWS.filter { label -> rows.none { it.startsWith("| **$label**") } }
        assertTrue(missing.isEmpty(), "$PAGE decision table is missing rows: $missing")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            val theirs = cells.getOrNull(2).orEmpty()
            cells.size != 3 || "⚠️" !in theirs || RESEARCH_DATE !in theirs
        }
        assertTrue(bad.isEmpty(), "$PAGE Hypermnesic cells must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the Where Hypermnesic is ahead section names the plugin and OAuth and is marked and dated`() {
        val bullets = bullets("Where Hypermnesic is ahead")
        assertTrue(bullets.size >= 2, "$PAGE '## Where Hypermnesic is ahead' needs at least two '- ' bullets")
        assertTrue(bullets.any { "Obsidian" in it }, "$PAGE '## Where Hypermnesic is ahead' must name Obsidian")
        assertTrue(bullets.any { "OAuth" in it }, "$PAGE '## Where Hypermnesic is ahead' must name OAuth")
        val bad = bullets.filter { "⚠️" !in it || RESEARCH_DATE !in it }
        assertTrue(bad.isEmpty(), "$PAGE 'Where Hypermnesic is ahead' bullets must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `every Hypermnesic mention in What both share is marked and dated`() {
        val items = bullets("What both share")
        assertTrue(items.isNotEmpty(), "$PAGE '## What both share' has no bullets")
        val bad = items.filter { "Hypermnesic" in it && ("⚠️" !in it || RESEARCH_DATE !in it) }
        assertTrue(bad.isEmpty(), "$PAGE Hypermnesic facts in 'What both share' must be marked ⚠️ with $RESEARCH_DATE: $bad")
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
    fun `the page describes Svod's undo paths as they are`() {
        val restoreTools = ADVERTISED_TOOLS.filter { tool -> RESTORE_WORDS.any { it in tool.lowercase() } }
        assertTrue(restoreTools == listOf("restore"), "tools/list restore-like tools are now $restoreTools; update $PAGE")
        val svodCell = svodCell("Undo")
        assertTrue("`restore`" in svodCell, "$PAGE Undo cell must name the MCP `restore` tool")
        assertTrue("`svod-engine undo-agent`" in svodCell, "$PAGE Undo cell must name `svod-engine undo-agent`")
        assertTrue("web viewer" in svodCell, "$PAGE Undo cell must name the web viewer")
        assertTrue("only undoes a soft delete" in svodCell, "$PAGE Undo cell must say `restore` only undoes a soft delete")
    }

    @Test
    fun `the Svod embeddings and license cells match the code and LICENSE`() {
        val embeddings = svodCell("Embeddings")
        val defaults = SvodConfig.EmbedderSettings()
        assertTrue(
            embeddings.trim().startsWith("`${defaults.provider}` by default") && defaults.onnxModelId in embeddings,
            "$PAGE Embeddings cell must give the default `${defaults.provider}` (${defaults.onnxModelId})",
        )
        val named = Regex("""`([^`]+)`""").findAll(embeddings).map { it.groupValues[1] }.toList()
        val unknown = named.filter { it !in SvodConfig.PROVIDERS }
        assertTrue(unknown.isEmpty(), "$PAGE Embeddings cell names unknown embedder providers: $unknown")

        val license = read("LICENSE")
        assertTrue(
            "Apache-2.0" in svodCell("License") && "Apache License" in license && "Version 2.0" in license,
            "$PAGE License cell must match LICENSE (Apache-2.0)",
        )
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
        val sourceLines = sectionLines("Sources and date")
        val undated = page.lines().withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
    }
}
