package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-zep.md honest: its sections, its MCP tool count (the live tools/list), its App API contract
 * version, a "where Zep fits better" section that admits Svod has no hosted tier, linked, dated sources, and a ⚠️
 * plus a date on every Zep table cell and every bullet that names Zep.
 */
class CompareZepDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** The line indices of the page from the `## <heading>` line up to (not including) the next `## ` heading. */
    private fun sectionLines(heading: String): IntRange {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String = page.lines().slice(sectionLines(heading)).joinToString("\n")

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

    private companion object {
        const val PAGE = "docs/compare-zep.md"
        const val TITLE = "# Svod vs Zep"

        val SECTIONS = listOf("What they share", "Where Svod differs", "Where Zep fits better", "Sources and date")

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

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
    fun `every contract version on the page equals openapi info version`() {
        // VersionConsistencyTest pins this constant to openapi.yaml info.version
        val version = dev.svod.engine.lifecycle.ApiCompatibility.CURRENT_CONTRACT_VERSION
        val matches = Regex("""contract \*{0,2}(\d+\.\d+\.\d+)""").findAll(page).toList()
        assertTrue(matches.isNotEmpty(), "$PAGE states no contract version")
        val wrong = matches.filter { it.groupValues[1] != version }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE contract versions must be $version (openapi info.version): $wrong")
    }

    @Test
    fun `the Where Zep fits better section is not empty and admits Svod has no hosted tier`() {
        val fit = bullets("Where Zep fits better")
        assertTrue(fit.size >= 2, "$PAGE '## Where Zep fits better' needs at least two '- ' bullets, found ${fit.size}")
        assertTrue(
            fit.any { "no hosted tier" in it },
            "$PAGE '## Where Zep fits better' must say plainly that Svod has no hosted tier",
        )
    }

    @Test
    fun `every Zep claim in the prose bullets is marked and dated`() {
        val bad = listOf("What they share", "Where Zep fits better").flatMap { heading ->
            bullets(heading).filter { "Zep" in it }
                .filter { "⚠️" !in it || !DATE.containsMatchIn(it) }
                .map { "'## $heading': $it" }
        }
        assertTrue(bad.isEmpty(), "$PAGE bullets about Zep must be marked ⚠️ with a YYYY-MM-DD date: $bad")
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
        val zep = sources.lines().filter { it.startsWith("- ") && "Zep" in it }
        assertTrue(zep.isNotEmpty(), "$PAGE '## Sources and date' has no Zep source bullet")
        assertTrue(zep.any { "https://www.getzep.com" in it }, "$PAGE Zep source bullet does not link https://www.getzep.com")
        assertTrue(zep.all { DATE.containsMatchIn(it) }, "$PAGE Zep source bullets must carry their reported date: $zep")
    }

    @Test
    fun `every Zep cell in the comparison table is marked and dated`() {
        val rows = section("Where Svod differs").lines().filter { it.startsWith("| **") }
        assertTrue(rows.size >= 5, "$PAGE '## Where Svod differs' needs a comparison table, found ${rows.size} rows")
        // Rows are `| **aspect** | Svod | Zep |`; a missing cell must not let another pass.
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 3 || "⚠️" !in cells[2] || !DATE.containsMatchIn(cells[2])
        }
        assertTrue(bad.isEmpty(), "$PAGE Zep cells must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `the page describes asOf and says Svod has no separate valid-time`() {
        val row = section("Where Svod differs").lines().firstOrNull { it.startsWith("| **Past state**") }
        assertTrue(row != null, "$PAGE '## Where Svod differs' has no '**Past state**' row")
        val svod = row.split('|')[2]
        listOf("`asOf`", "`context_pack`", "commit time").forEach {
            assertTrue(it in svod, "$PAGE Past state Svod cell does not say $it: '$svod'")
        }
        assertTrue(
            bullets("Where Zep fits better").any { "no separate valid-time" in it },
            "$PAGE '## Where Zep fits better' must say Svod has no separate valid-time",
        )
    }

    @Test
    fun `the Svod column names procedure history and per-agent review`() {
        val table = section("Where Svod differs")
        listOf("blame", "requireReview", "Memory review queue", "bearer token").forEach {
            assertTrue(it in table, "$PAGE '## Where Svod differs' does not mention '$it'")
        }
    }
}
