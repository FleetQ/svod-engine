package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-supermemory.md honest: its sections, its MCP tool count (the live tools/list), its App API
 * contract version, a "where Supermemory fits better" section that admits Svod has no hosted tier, linked, dated
 * sources, no prices, resolving links, and a ⚠️ plus a date on every Supermemory table cell and bullet.
 */
class CompareSupermemoryDocsConsistencyTest {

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

    private companion object {
        const val PAGE = "docs/compare-supermemory.md"
        const val TITLE = "# Svod vs Supermemory"
        const val LINK_FROM_ROOT = "](docs/compare-supermemory.md)"
        const val LINK_FROM_DOCS = "](compare-supermemory.md)"

        val SECTIONS = listOf("What they share", "Where Svod differs", "Where Supermemory fits better", "Sources and date")

        val DATE = Regex("""\b\d{4}-\d{2}-\d{2}\b""")

        val LINK = Regex("""\]\(([^)\s]+)\)""")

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
    fun `the Where Supermemory fits better section admits Svod has no hosted tier`() {
        val fit = bullets("Where Supermemory fits better")
        assertTrue(fit.size >= 2, "$PAGE '## Where Supermemory fits better' needs at least two '- ' bullets")
        assertTrue(fit.any { "no hosted tier" in it }, "$PAGE must say plainly that Svod has no hosted tier")
    }

    @Test
    fun `every Supermemory claim in the prose bullets is marked and dated`() {
        val bad = listOf("What they share", "Where Supermemory fits better").flatMap { heading ->
            bullets(heading).filter { "Supermemory" in it }
                .filter { "⚠️" !in it || !DATE.containsMatchIn(it) }
                .map { "'## $heading': $it" }
        }
        assertTrue(bad.isEmpty(), "$PAGE bullets about Supermemory must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `every Supermemory cell in the comparison table is marked and dated`() {
        val rows = section("Where Svod differs").lines().filter { it.startsWith("| **") }
        assertTrue(rows.size >= 5, "$PAGE '## Where Svod differs' needs a comparison table, found ${rows.size} rows")
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 3 || "⚠️" !in cells[2] || !DATE.containsMatchIn(cells[2])
        }
        assertTrue(bad.isEmpty(), "$PAGE Supermemory cells must be marked ⚠️ with a YYYY-MM-DD date: $bad")
    }

    @Test
    fun `the Svod column names history and per-agent review`() {
        val table = section("Where Svod differs")
        listOf("blame", "requireReview", "Memory review queue", "bearer token").forEach {
            assertTrue(it in table, "$PAGE '## Where Svod differs' does not mention '$it'")
        }
    }

    @Test
    fun `the page admits Supermemory is reported to have a review queue`() {
        // docs/design-supermemory-borrow.md names Supermemory's memory-review queue as the source of Svod's own.
        val row = section("Where Svod differs").lines().first { it.startsWith("| **Review**") }
        val cell = row.trim().removePrefix("|").removeSuffix("|").split('|')[2]
        assertTrue("memory-review queue" in cell, "$PAGE must report Supermemory's memory-review queue: $cell")
        val picks = section("Which one to pick").lines().filter { it.startsWith("|") }
        val reviewPicks = picks.filter { "approve" in it || "review" in it.lowercase() }
        assertTrue(reviewPicks.isEmpty(), "$PAGE must not present human review as a reason to pick one side: $reviewPicks")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = bullets("Sources and date")
        listOf("https://supermemory.ai/docs", "https://github.com/supermemoryai/supermemory").forEach { url ->
            assertTrue(sources.any { url in it && DATE.containsMatchIn(it) }, "$PAGE has no dated source bullet for $url")
        }
    }

    @Test
    fun `the page states no price`() {
        assertTrue('$' !in page, "$PAGE must not state a price")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("#") }.toList()
        assertTrue("migrate-from-supermemory.md" in targets, "$PAGE must link the migration guide")
        val broken = targets.filter { !Files.exists(docsDir.resolve(it.substringBefore('#')).normalize()) }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page is linked from README, llms txt, the decision guide, the buyers overview and the docs index`() {
        fun read(path: String) = Files.readString(repoRoot.resolve(path))
        assertTrue(LINK_FROM_ROOT in section(read("README.md"), "How it compares", "README"), "README must link $LINK_FROM_ROOT")
        assertTrue(LINK_FROM_ROOT in section(read("llms.txt"), "Comparisons", "llms.txt"), "llms.txt must link $LINK_FROM_ROOT")
        val guide = read("docs/choose-memory-tool.md")
        listOf("Find your situation", "All comparison pages").forEach {
            assertTrue(LINK_FROM_DOCS in section(guide, it, "the decision guide"), "the decision guide '$it' must link $LINK_FROM_DOCS")
        }
        val table = section(read("docs/overview-for-buyers.md"), "Which page do I read", "the buyers overview")
        assertTrue(table.lines().any { it.startsWith("|") && LINK_FROM_DOCS in it }, "the buyers table must link $LINK_FROM_DOCS")
        val compareLine = read("docs/README.md").lines().first { it.startsWith("- **Compare**") }
        assertTrue(LINK_FROM_DOCS in compareLine, "docs/README.md Compare line must link $LINK_FROM_DOCS")
    }
}
