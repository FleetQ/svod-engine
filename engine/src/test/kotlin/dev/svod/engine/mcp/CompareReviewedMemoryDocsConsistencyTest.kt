package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-reviewed-memory.md honest: its sections, its MCP tool count (the live tools/list), its App API
 * contract version, a non-empty "where the others fit better" section, linked, dated sources, and a ⚠️ plus a date
 * on every competitor table cell and every bullet that names a competitor. It also pins the install-paths row (its
 * Svod cell checked against the repo's plugin marketplace and server.json), the latest ipiton research date in the
 * sources, and a note on where agent-memory-mcp is ahead of Svod (Homebrew, drift_scan).
 */
class CompareReviewedMemoryDocsConsistencyTest {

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

    private companion object {
        const val PAGE = "docs/compare-reviewed-memory.md"
        const val TITLE = "# Svod vs human-reviewed agent memory (Memmo, agent-memory-mcp)"

        val SECTIONS = listOf("What they share", "Where Svod differs", "Where the others fit better", "Sources and date")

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
    fun `the Where the others fit better section is not empty`() {
        val bullets = section("Where the others fit better").lines().drop(1).count { it.startsWith("- ") }
        assertTrue(bullets >= 2, "$PAGE '## Where the others fit better' needs at least two '- ' bullets, found $bullets")
    }

    @Test
    fun `every competitor claim in the prose bullets is marked and dated`() {
        // A bullet is its '- ' line plus the indented lines that continue it.
        val bad = listOf("What they share", "Where the others fit better").flatMap { heading ->
            val bullets = mutableListOf<StringBuilder>()
            section(heading).lines().drop(1).forEach { line ->
                when {
                    line.startsWith("- ") -> bullets += StringBuilder(line)
                    line.startsWith("  ") && bullets.isNotEmpty() -> bullets.last().append(' ').append(line.trim())
                }
            }
            bullets.map { it.toString() }
                .filter { "Memmo" in it || "agent-memory-mcp" in it }
                .filter { "⚠️" !in it || !DATE.containsMatchIn(it) }
                .map { "'## $heading': $it" }
        }
        assertTrue(bad.isEmpty(), "$PAGE bullets about Memmo or agent-memory-mcp must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue("https://" in sources, "$PAGE '## Sources and date' links no https:// source")
        assertTrue(DATE.containsMatchIn(sources), "$PAGE '## Sources and date' has no YYYY-MM-DD date")
        // Exclude the Sources section by position, not by line text, so an identical line elsewhere is still checked.
        val sourceLines = sectionLines("Sources and date")
        val undated = page.lines().withIndex()
            .filter { (i, line) -> URL.containsMatchIn(line) && i !in sourceLines && !DATE.containsMatchIn(line) }
            .map { (i, line) -> "line ${i + 1}: '${line.trim()}'" }
        assertTrue(undated.isEmpty(), "$PAGE links outside '## Sources and date' must carry a date: $undated")
        // Each vendor gets its own '- ' source bullet with the date its facts were reported.
        val bullets = sources.lines().filter { it.startsWith("- ") }
        val memmo = bullets.filter { "Memmo" in it }
        val ipiton = bullets.filter { "ipiton/agent-memory-mcp" in it && URL.containsMatchIn(it) }
        assertTrue(memmo.isNotEmpty(), "$PAGE '## Sources and date' has no Memmo source bullet")
        assertTrue(ipiton.isNotEmpty(), "$PAGE '## Sources and date' does not link the ipiton agent-memory-mcp repository")
        val undatedSources = (memmo + ipiton).filter { !DATE.containsMatchIn(it) }
        assertTrue(undatedSources.isEmpty(), "$PAGE vendor sources must carry their checked date: $undatedSources")
    }

    @Test
    fun `every competitor cell in the comparison table is marked and dated`() {
        val rows = section("Where Svod differs").lines().filter { it.startsWith("| **") }
        assertTrue(rows.isNotEmpty(), "$PAGE '## Where Svod differs' has no comparison table rows")
        // Rows are `| **aspect** | Svod | Memmo | agent-memory-mcp |`; a missing cell must not let another pass.
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 4 || (2..3).any { i ->
                val cell = cells[i]
                "⚠️" !in cell || !DATE.containsMatchIn(cell)
            }
        }
        assertTrue(bad.isEmpty(), "$PAGE Memmo and agent-memory-mcp cells must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `the table has an install paths row backed by the repo`() {
        val row = assertNotNull(
            section("Where Svod differs").lines().firstOrNull { it.startsWith("| **Install paths** |") },
            "$PAGE '## Where Svod differs' has no '| **Install paths** |' row",
        )
        val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
        assertEquals(4, cells.size, "$PAGE Install paths row must have 4 cells: $row")
        val svod = cells[1]
        assertTrue("/plugin install svod@svod" in svod, "$PAGE Install paths Svod cell must name '/plugin install svod@svod'")
        assertTrue("server.json" in svod, "$PAGE Install paths Svod cell must name 'server.json'")
        // The Svod claims must be true of this repository.
        listOf("server.json", "gemini-extension.json", ".claude-plugin/marketplace.json", ".claude-plugin/plugin.json")
            .forEach { assertTrue(Files.exists(repoRoot.resolve(it)), "$PAGE claims an install path but $it does not exist") }
        val marketplace = Files.readString(repoRoot.resolve(".claude-plugin/marketplace.json"))
        assertTrue(Regex(""""name"\s*:\s*"svod"""").findAll(marketplace).count() >= 2,
            ".claude-plugin/marketplace.json must name the marketplace and the plugin 'svod' for 'svod@svod'")
        val ipiton = cells[3]
        assertTrue("⚠️" in ipiton && "2026-12-06" in ipiton, "$PAGE Install paths agent-memory-mcp cell must be ⚠️ and dated 2026-12-06")
    }

    @Test
    fun `the ipiton source bullet carries the latest research date`() {
        val bullets = section("Sources and date").lines().filter { it.startsWith("- ") && "ipiton/agent-memory-mcp" in it }
        assertTrue(bullets.isNotEmpty(), "$PAGE '## Sources and date' has no ipiton/agent-memory-mcp bullet")
        assertTrue(bullets.any { "2026-12-06" in it }, "$PAGE ipiton source bullet must carry 2026-12-06: $bullets")
    }

    @Test
    fun `Where the others fit better notes where agent-memory-mcp is ahead`() {
        val bullets = mutableListOf<StringBuilder>()
        section("Where the others fit better").lines().drop(1).forEach { line ->
            when {
                line.startsWith("- ") -> bullets += StringBuilder(line)
                line.startsWith("  ") && bullets.isNotEmpty() -> bullets.last().append(' ').append(line.trim())
            }
        }
        val ahead = bullets.map { it.toString() }
            .filter { "agent-memory-mcp" in it && "drift_scan" in it && "Homebrew" in it }
        assertTrue(ahead.isNotEmpty(), "$PAGE '## Where the others fit better' needs a bullet naming agent-memory-mcp, drift_scan and Homebrew")
    }
}
