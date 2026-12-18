package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/overview-for-buyers.md honest: it has its sections, routes to every compare and migrate page,
 * links the evaluation pages, its relative links resolve, it states nothing that goes stale, and README and
 * llms.txt link to it.
 */
class OverviewForBuyersDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun section(text: String, heading: String, name: String, level: String = "## "): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith(level) && it.removePrefix(level).trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '$level$heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") || lines[it].startsWith("### ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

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

    private fun docsMatching(prefix: String): List<String> =
        Files.list(docsDir).use { s ->
            s.map { it.fileName.toString() }.filter { it.startsWith(prefix) && it.endsWith(".md") }.sorted().toList()
        }

    private companion object {
        const val PAGE = "docs/overview-for-buyers.md"
        const val LINK_FROM_ROOT = "](docs/overview-for-buyers.md)"

        val SECTIONS = listOf("What Svod is", "Who it is for", "When Svod is not the right pick", "Which page do I read", "Evaluate it")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `the decision table links every compare and migrate page`() {
        val table = section(page, "Which page do I read", PAGE)
        assertTrue(table.lines().any { it.trimStart().startsWith("|") }, "$PAGE 'Which page do I read' must contain a table")
        val pages = docsMatching("compare-") + docsMatching("migrate-from-")
        assertTrue(pages.isNotEmpty(), "no compare or migrate pages found in docs/")
        val missing = pages.filter { "]($it)" !in table }
        assertTrue(missing.isEmpty(), "$PAGE 'Which page do I read' does not link: $missing")
        assertTrue("](choose-memory-tool.md)" in table, "$PAGE 'Which page do I read' must link choose-memory-tool.md")
    }

    @Test
    fun `the evaluation section links the quickstart, security, cost and FAQ pages`() {
        val eval = section(page, "Evaluate it", PAGE)
        listOf(
            "../README.md#quickstart", "quickstart-reviewed-memory.md", "troubleshooting.md", "security-overview.md",
            "security-questionnaire.md", "cost-of-ownership.md", "faq.md",
        ).forEach { assertTrue("]($it)" in eval, "$PAGE 'Evaluate it' must link $it") }
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        val broken = mutableListOf<String>()
        val anchorCache = mutableMapOf<Path, Set<String>>()
        targets.forEach { target ->
            val file = target.substringBefore('#')
            val anchor = target.substringAfter('#', "")
            val resolved = docsDir.resolve(file).normalize()
            if (!Files.exists(resolved)) {
                broken += "$target (no file)"
            } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorCache.getOrPut(resolved) { anchorsOf(resolved) }) {
                broken += "$target (no heading '#$anchor')"
            }
        }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page makes no claim that goes stale`() {
        assertTrue("Apache-2.0" in page, "$PAGE must name the Apache-2.0 license")
        assertTrue("self-host" in page, "$PAGE must say Svod is self-host only")
        val stated = Regex("""(?:\bversion:?\s+v?|\bv)(\d+\.\d+\.\d+)""", RegexOption.IGNORE_CASE).findAll(page).map { it.value }.toList()
        assertTrue(stated.isEmpty(), "$PAGE must not state an engine version: $stated")
    }

    @Test
    fun `the page is linked from README and llms txt`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "How it compares", "README"), "README '## How it compares' must link $LINK_FROM_ROOT")
        val jump = readme.lines().firstOrNull { it.startsWith("**Jump to:**") }
        val jumpBlock = readme.lines().dropWhile { !it.startsWith("**Jump to:**") }.takeWhile { it.isNotBlank() }.joinToString("\n")
        assertTrue(jump != null && LINK_FROM_ROOT in jumpBlock, "README 'Jump to' list must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
    }
}
