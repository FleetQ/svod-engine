package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-basic-memory.md honest: its sections and date, the Basic Memory v1.0/v1.1 features (marked ⚠️
 * with their reported date, since they were not independently verified), git history and per-agent review as
 * Svod's real differences, a plain admission that Svod has no hosted tier, and linked, dated release sources.
 */
class CompareBasicMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val lines: List<String> by lazy { page.lines() }

    /** The line indices of the page from the `## <heading>` line up to (not including) the next `## ` heading. */
    private fun sectionLines(heading: String): IntRange {
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String = lines.slice(sectionLines(heading)).joinToString("\n")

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

    /** The `| **aspect** | Svod | Basic Memory |` rows of the comparison table, as trimmed cells. */
    private fun tableRows(): List<List<String>> {
        val rows = section("Where Svod differs").lines().filter { it.startsWith("| **") }
        assertTrue(rows.size >= 5, "$PAGE '## Where Svod differs' needs a comparison table, found ${rows.size} rows")
        return rows.map { row -> row.trim().removePrefix("|").removeSuffix("|").split(UNESCAPED_PIPE).map { it.trim() } }
    }

    private fun row(name: String): List<String> {
        val row = tableRows().firstOrNull { it.first().contains(name, ignoreCase = true) }
        assertTrue(row != null, "$PAGE '## Where Svod differs' has no '$name' row")
        assertEquals(3, row.size, "$PAGE '$name' row must have exactly 3 cells: $row")
        return row
    }

    private fun markedAndDated(text: String): Boolean = "⚠️" in text && DATE.containsMatchIn(text)

    private companion object {
        const val PAGE = "docs/compare-basic-memory.md"
        const val TITLE = "# Svod vs Basic Memory"

        val SECTIONS = listOf("What both share", "Where Svod differs", "Where Basic Memory is ahead", "Sources and date")

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val URL = Regex("""https?://""")

        /** A Markdown table cell boundary: a `|` not escaped as `\|`. */
        val UNESCAPED_PIPE = Regex("""(?<!\\)\|""")

        /** Words that name a Basic Memory v1.0/v1.1 feature. */
        val V1_FEATURES = listOf("expected_checksum", "review queue", "read-only", "/changes", "author", "locked")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertEquals(TITLE, lines.first().trim(), "$PAGE must start with '$TITLE'")
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the page is dated 2026-12 or later`() {
        val match = Regex("""Written in (\d{4})-(\d{2})""").find(section("Sources and date"))
        assertTrue(match != null, "$PAGE '## Sources and date' has no 'Written in YYYY-MM'")
        val (year, month) = match.destructured
        assertTrue(year.toInt() * 100 + month.toInt() >= 202612, "$PAGE must be dated 2026-12 or later; found '${match.value}'")
    }

    @Test
    fun `the Concurrency, Provenance and Review rows reflect Basic Memory v1x`() {
        val concurrency = row("Concurrency")
        assertTrue("expectedRevision" in concurrency[1], "Svod Concurrency cell must name expectedRevision: ${concurrency[1]}")
        assertTrue("expected_checksum" in concurrency[2], "Basic Memory Concurrency cell must name expected_checksum: ${concurrency[2]}")
        val provenance = row("Provenance")
        assertTrue("author" in provenance[2], "Basic Memory Provenance cell must name author stamps: ${provenance[2]}")
        val review = row("review")
        assertTrue("requireReview" in review[1], "Svod review cell must name requireReview: ${review[1]}")
        assertTrue("Memory review queue" in review[1], "Svod review cell must name the Memory review queue: ${review[1]}")
        assertTrue("review queue" in review[2] && "beta" in review[2], "Basic Memory review cell must name its beta review queue: ${review[2]}")
    }

    @Test
    fun `v1x Basic Memory cells are marked and dated`() {
        val bad = tableRows().filter { cells ->
            cells.size != 3 || (V1_FEATURES.any { it in cells[2] } && !markedAndDated(cells[2]))
        }
        assertTrue(bad.isEmpty(), "$PAGE Basic Memory cells naming v1.x features must be ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `the History row keeps git history as Svod's difference`() {
        val history = row("History")
        val svod = history[1]
        assertTrue("git" in svod, "Svod History cell must mention git: $svod")
        listOf("log", "diff", "restore").forEach { assertTrue(it in svod, "Svod History cell must mention '$it': $svod") }
        val bm = history[2]
        assertTrue(markedAndDated(bm), "Basic Memory History cell must be ⚠️ and dated: $bm")
        assertTrue("✅" !in bm, "Basic Memory History cell must not claim ✅: $bm")
    }

    @Test
    fun `Where Basic Memory is ahead names the v1x features and admits no hosted tier`() {
        val ahead = bullets("Where Basic Memory is ahead")
        listOf("read-only", "/changes", "locked").forEach { feature ->
            val match = ahead.filter { it.contains(feature, ignoreCase = true) }
            assertTrue(match.isNotEmpty(), "$PAGE '## Where Basic Memory is ahead' has no bullet about '$feature'")
            assertTrue(match.all { markedAndDated(it) }, "$PAGE bullets about '$feature' must be ⚠️ and dated: $match")
        }
        assertTrue(
            ahead.any { "self-host only" in it },
            "$PAGE '## Where Basic Memory is ahead' must say plainly that Svod is self-host only",
        )
    }

    @Test
    fun `the changes feed bullet names Svod's existing feed`() {
        // Svod already has a vault-wide change feed (MCP recent_changes, App API GET /api/v1/changes),
        // so the page must not claim Svod lacks one.
        val appApi = repoRoot.resolve("engine/src/main/kotlin/dev/svod/engine/api/AppApiServer.kt")
        assertTrue("get(\"/api/v1/changes\")" in Files.readString(appApi), "AppApiServer no longer serves GET /api/v1/changes")
        val feed = bullets("Where Basic Memory is ahead").filter { "/changes" in it }
        assertTrue(feed.isNotEmpty(), "$PAGE '## Where Basic Memory is ahead' has no bullet about '/changes'")
        feed.forEach { bullet ->
            assertTrue("recent_changes" in bullet, "$PAGE /changes bullet must name Svod's recent_changes tool: $bullet")
            assertTrue("GET /api/v1/changes" in bullet, "$PAGE /changes bullet must name Svod's GET /api/v1/changes: $bullet")
            assertTrue(
                !Regex("""Svod\s+has\s+no\b[^.]*(changes|feed)""", RegexOption.IGNORE_CASE).containsMatchIn(bullet),
                "$PAGE /changes bullet must not claim Svod has no change feed: $bullet",
            )
        }
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        val release = sources.lines().filter {
            it.startsWith("- ") && "https://github.com/basicmachines-co/basic-memory/releases" in it
        }
        assertTrue(release.isNotEmpty(), "$PAGE '## Sources and date' does not link Basic Memory's releases")
        listOf("2026-10-29", "2026-12-04").forEach { date ->
            assertTrue(release.any { date in it }, "$PAGE release source bullet must name the reported date $date: $release")
        }
        val sourceLines = sectionLines("Sources and date")
        val undated = lines.withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
    }
}
