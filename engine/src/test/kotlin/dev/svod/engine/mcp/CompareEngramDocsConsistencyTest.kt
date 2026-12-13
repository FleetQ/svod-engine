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
 * Keeps docs/compare-engram.md honest: its sections, its MCP tool count and tool names (the live tools/list), the
 * svod-engine subcommands and Svod facts it relies on, a ⚠️ plus a date on the introduction's Engram facts, a
 * "where Engram fits better" section that admits Svod has no SSO and no hosted tier, linked, dated sources, a ⚠️ plus a date on every Engram table cell and every bullet that names Engram, relative
 * links that resolve, and links to it from the decision guide, README '## How it compares' and llms.txt.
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

    /** The line indices of [text] from the `## <heading>` line up to (not including) the next `## ` heading. */
    private fun sectionLines(text: String, heading: String, name: String): IntRange {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    private fun sectionLines(heading: String): IntRange = sectionLines(page, heading, PAGE)

    private fun section(text: String, heading: String, name: String): String =
        text.lines().slice(sectionLines(text, heading, name)).joinToString("\n")

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String = section(page, heading, PAGE)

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

    /**
     * GitHub-style heading anchors of a markdown file: ATX headings outside fenced code blocks, so a `# comment`
     * line in a shell snippet is not mistaken for a heading; repeated headings get GitHub's `-1`, `-2` suffixes.
     */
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
        const val RESEARCH_DATE = "2026-12-11"

        val SECTIONS = listOf("What they share", "Where Svod differs", "Where Engram fits better", "Sources and date")

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        val LINK = Regex("""\]\(([^)\s]+)\)""")

        /** An ATX heading line; the group is its text without an optional closing `#` sequence. */
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")

        /** The MCP tools the Svod column relies on; each must be in the live tools/list. */
        val NAMED_TOOLS = listOf("history", "diff", "delete", "restore", "remember")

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
    fun `the MCP tools the page names are advertised`() {
        NAMED_TOOLS.forEach { tool ->
            assertTrue("`$tool`" in page, "$PAGE does not name the `$tool` MCP tool")
            assertTrue(tool in ADVERTISED_TOOLS, "$PAGE names `$tool`, which tools/list does not advertise: $ADVERTISED_TOOLS")
        }
    }

    @Test
    fun `every svod-engine subcommand the page names exists`() {
        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("undo-agent" in commands, "$PAGE must name `svod-engine undo-agent`")
        assertTrue("lint" in commands, "$PAGE must name `svod-engine lint`")
        val bad = commands.filter { cmd ->
            when (parseCommand(arrayOf(cmd))) {
                is Command.Run, is Command.Unknown, Command.Help, Command.Version -> true
                else -> false
            }
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `the Engram facts in the introduction are marked and dated`() {
        val intro = page.lines().drop(1).takeWhile { !it.startsWith("## ") }.joinToString(" ")
        assertTrue("Engram (rwnalds/engram) is reported" in intro, "$PAGE introduction must describe Engram as reported")
        assertTrue("⚠️" in intro && RESEARCH_DATE in intro, "$PAGE introduction's Engram facts must be marked ⚠️ with $RESEARCH_DATE")
    }

    @Test
    fun `the Svod column names history, rollback, restore, provenance, review and roles`() {
        val table = section("Where Svod differs")
        listOf(
            "undo-agent", ".trash/", "bearer token", "hash-chained", "requireReview", "Memory review queue",
            "ADR-0020", "RRF", "contradicts:", "svod-engine lint", "no LLM adjudicator",
        ).forEach {
            assertTrue(it in table, "$PAGE '## Where Svod differs' does not mention '$it'")
        }
    }

    @Test
    fun `every Engram cell in the comparison table is marked and dated`() {
        val lines = section("Where Svod differs").lines()
        assertTrue(lines.any { it.trim() == "| | Svod | Engram |" }, "$PAGE table header must be '| | Svod | Engram |'")
        // Every body row (not the header or the |---| separator) must use the bold-aspect form checked below.
        val body = lines.filter { it.startsWith("|") && it.trim() != "| | Svod | Engram |" && !it.startsWith("|---") }
        val unbolded = body.filter { !it.startsWith("| **") }
        assertTrue(unbolded.isEmpty(), "$PAGE comparison rows must start with '| **aspect**': $unbolded")
        assertTrue(body.size >= 7, "$PAGE '## Where Svod differs' needs a comparison table, found ${body.size} rows")
        // Rows are `| **aspect** | Svod | Engram |`; a missing cell must not let another pass.
        val bad = body.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 3 || "⚠️" !in cells[2] || RESEARCH_DATE !in cells[2]
        }
        assertTrue(bad.isEmpty(), "$PAGE Engram cells must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `every Engram claim in the prose bullets is marked and dated`() {
        val bad = listOf("What they share", "Where Engram fits better").flatMap { heading ->
            bullets(heading).filter { "Engram" in it }
                .filter { "⚠️" !in it || RESEARCH_DATE !in it }
                .map { "'## $heading': $it" }
        }
        assertTrue(bad.isEmpty(), "$PAGE bullets about Engram must be marked ⚠️ with $RESEARCH_DATE: $bad")
    }

    @Test
    fun `the Where Engram fits better section admits no SSO and no hosted tier`() {
        val fit = bullets("Where Engram fits better")
        assertTrue(fit.size >= 2, "$PAGE '## Where Engram fits better' needs at least two '- ' bullets, found ${fit.size}")
        assertTrue(fit.any { "no SSO" in it }, "$PAGE '## Where Engram fits better' must say plainly that Svod has no SSO")
        assertTrue(
            fit.any { "no hosted tier" in it },
            "$PAGE '## Where Engram fits better' must say plainly that Svod has no hosted tier",
        )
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
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }
            .filter { !it.startsWith("http://") && !it.startsWith("https://") && !it.startsWith("mailto:") }
            .toList()
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        val broken = mutableListOf<String>()
        targets.forEach { target ->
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
    fun `the page is linked from the guide, README and llms txt`() {
        val guide = Files.readString(repoRoot.resolve("docs/choose-memory-tool.md"))
        listOf("Find your situation", "All comparison pages").forEach { heading ->
            assertTrue(
                "](compare-engram.md)" in section(guide, heading, "docs/choose-memory-tool.md"),
                "docs/choose-memory-tool.md '## $heading' does not link compare-engram.md",
            )
        }
        val readme = section(Files.readString(repoRoot.resolve("README.md")), "How it compares", "README")
        assertTrue("](docs/compare-engram.md)" in readme, "README '## How it compares' does not link docs/compare-engram.md")
        val llms = section(Files.readString(repoRoot.resolve("llms.txt")), "Comparisons", "llms.txt")
        assertTrue("](docs/compare-engram.md)" in llms, "llms.txt '## Comparisons' does not link docs/compare-engram.md")
    }
}
