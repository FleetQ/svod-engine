package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-engram.md honest: its sections, its MCP tool count (the live tools/list), a "where Engram fits
 * better" section that admits Svod has no hosted tier, linked, dated sources, a ⚠️ plus a date on every Engram
 * table cell and every bullet that names Engram, resolving relative links, and links to it from the guide,
 * the README and llms.txt.
 */
class CompareEngramDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    /** The line indices of [text] from the `## <heading>` line up to (not including) the next `## ` heading. */
    private fun sectionLines(heading: String, text: String = page, name: String = PAGE): IntRange {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    /** The text of [text] from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String, text: String = page, name: String = PAGE): String =
        text.lines().slice(sectionLines(heading, text, name)).joinToString("\n")

    /** The `- ` bullets of a section, each joined with its indented continuation lines. */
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

    /** GitHub-style heading anchors of a markdown file (fenced blocks skipped, duplicates suffixed). */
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
        const val PAGE = "docs/compare-engram.md"
        const val TITLE = "# Svod vs Engram"

        val SECTIONS = listOf("What they share", "Where Svod differs", "Where Engram fits better", "Sources and date")

        /** The date of the research notes every Engram claim on the page comes from. */
        const val RESEARCH_DATE = "2026-12-11"

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        val LINK = Regex("""\]\(([^)\s]+)\)""")

        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")

        /** The MCP tools the page names in backticks; each must be on the live tools/list. */
        val NAMED_TOOLS = listOf("history", "diff", "restore", "remember", "write")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertEquals(TITLE, page.lines().first().trim(), "$PAGE must start with '$TITLE'")
        SECTIONS.forEach { section(it) }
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
    fun `the Where Engram fits better section is not empty and admits Svod has no hosted tier`() {
        val fit = bullets("Where Engram fits better")
        assertTrue(fit.size >= 2, "$PAGE '## Where Engram fits better' needs at least two '- ' bullets, found ${fit.size}")
        assertTrue(
            fit.any { "no hosted tier" in it },
            "$PAGE '## Where Engram fits better' must say plainly that Svod has no hosted tier",
        )
    }

    @Test
    fun `every Engram claim in the prose bullets is marked and dated`() {
        // Every bullet in 'Where Engram fits better' is an Engram claim, whether or not it names Engram.
        val claims = bullets("What they share").filter { "Engram" in it }.map { "What they share" to it } +
            bullets("Where Engram fits better").map { "Where Engram fits better" to it }
        val bad = claims.filter { (_, bullet) -> "⚠️" !in bullet || RESEARCH_DATE !in bullet }
            .map { (heading, bullet) -> "'## $heading': $bullet" }
        assertTrue(bad.isEmpty(), "$PAGE bullets about Engram must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue(DATE.containsMatchIn(sources), "$PAGE '## Sources and date' has no YYYY-MM-DD date")
        val sourceLines = sectionLines("Sources and date")
        val undated = page.lines().withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
        val engram = sources.lines().filter { it.startsWith("- ") && "Engram" in it }
        assertTrue(engram.isNotEmpty(), "$PAGE '## Sources and date' has no Engram source bullet")
        assertTrue(
            engram.any { "https://github.com/rwnalds/engram" in it },
            "$PAGE Engram source bullet does not link https://github.com/rwnalds/engram",
        )
        assertTrue(engram.all { RESEARCH_DATE in it }, "$PAGE Engram source bullets must carry $RESEARCH_DATE: $engram")
    }

    @Test
    fun `every Engram cell in the comparison table is marked and dated`() {
        val rows = section("Where Svod differs").lines().filter { it.startsWith("| **") }
        assertTrue(rows.size >= 5, "$PAGE '## Where Svod differs' needs a comparison table, found ${rows.size} rows")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 3 || "⚠️" !in cells[2] || RESEARCH_DATE !in cells[2]
        }
        assertTrue(bad.isEmpty(), "$PAGE Engram cells must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the Svod column names history per-agent tokens and review`() {
        val table = section("Where Svod differs")
        listOf("undo-agent", "requireReview", "Memory review queue", "bearer token", "ADR-0020").forEach {
            assertTrue(it in table, "$PAGE '## Where Svod differs' does not mention '$it'")
        }
    }

    @Test
    fun `every Svod tool and CLI command the page names exists`() {
        val missingOnPage = NAMED_TOOLS.filter { "`$it`" !in page }
        assertTrue(missingOnPage.isEmpty(), "$PAGE does not name these tools: $missingOnPage")
        val unknown = NAMED_TOOLS.filter { it !in ADVERTISED_TOOLS }
        assertTrue(unknown.isEmpty(), "$PAGE names tools missing from tools/list: $unknown")

        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("undo-agent" in commands, "$PAGE must name `svod-engine undo-agent`")
        assertTrue("lint" in commands, "$PAGE must name `svod-engine lint`")
        val badCommands = commands.filter { cmd ->
            when (parseCommand(arrayOf(cmd))) {
                is Command.Run, is Command.Unknown, Command.Help, Command.Version -> true
                else -> false
            }
        }
        assertTrue(badCommands.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $badCommands")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val broken = mutableListOf<String>()
        LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http://") && !it.startsWith("https://") && !it.startsWith("mailto:") }
            .forEach { target ->
                val file = target.substringBefore('#')
                val anchor = target.substringAfter('#', "")
                val resolved = if (file.isEmpty()) pagePath else docsDir.resolve(file).normalize()
                if (!Files.exists(resolved)) {
                    broken += "$target (no file)"
                } else if (anchor.isNotEmpty() && resolved.toString().endsWith(".md") && anchor !in anchorsOf(resolved)) {
                    broken += "$target (no heading '#$anchor')"
                }
            }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page is linked from the guide, the README and llms txt`() {
        val guideName = "docs/choose-memory-tool.md"
        val guide = read(guideName)
        listOf("Find your situation", "All comparison pages").forEach { heading ->
            assertTrue(
                "](compare-engram.md)" in section(heading, guide, guideName),
                "$guideName '## $heading' does not link $PAGE",
            )
        }
        assertTrue(
            "](docs/compare-engram.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE",
        )
        assertTrue(
            "](docs/compare-engram.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE",
        )
    }
}
