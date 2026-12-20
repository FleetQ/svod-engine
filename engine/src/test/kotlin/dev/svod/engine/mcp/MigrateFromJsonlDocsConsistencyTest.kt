package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/** Keeps docs/migrate-from-jsonl.md honest: sections, real subcommands, links, review queue, dated sources. */
class MigrateFromJsonlDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    private companion object {
        const val PAGE = "docs/migrate-from-jsonl.md"
        const val LINK_FROM_ROOT = "](docs/migrate-from-jsonl.md)"
        const val LINK_FROM_DOCS = "](migrate-from-jsonl.md)"
        val SECTIONS = listOf(
            "Why move", "The JSONL format", "Getting your memories out", "Importing into Svod",
            "Reviewing what you imported", "What does not carry over", "Sources and date",
        )
        val LINK = Regex("""\]\(([^)\s#]+)(#[^)\s]*)?\)""")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# Moving from Hindsight, agentmemory, Statewave or a custom store"))
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists`() {
        val words = SUBCOMMAND.findAll(page).map { it.groupValues[1] }.distinct().toList()
        assertTrue("import-jsonl" in words)
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names subcommands that do not exist: $bad")
        assertTrue("import-jsonl <config.json> <file.jsonl> [into] [--review]" in page)
    }

    @Test
    fun `every relative link on the page resolves`() {
        val broken = LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("mailto:") }
            .filter { !Files.exists(docsDir.resolve(it).normalize()) }.toList()
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        assertTrue("](migrate-from-mem0.md)" in page && "](quickstart-reviewed-memory.md)" in page)
    }

    @Test
    fun `the page is linked from README, llms txt, the decision guide and the compare pages`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "How it compares", "README"))
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Comparisons", "llms.txt"))
        val guide = Files.readString(docsDir.resolve("choose-memory-tool.md"))
        assertTrue(LINK_FROM_DOCS in section(guide, "Find your situation", "guide"))
        assertTrue(LINK_FROM_DOCS in section(guide, "All comparison pages", "guide"))
        listOf("compare-hindsight.md", "compare-agentmemory.md", "compare-statewave.md").forEach {
            assertTrue(LINK_FROM_DOCS in Files.readString(docsDir.resolve(it)), "$it must link $LINK_FROM_DOCS")
        }
    }

    @Test
    fun `the page points at the review queue, marks vendor claims and dates sources`() {
        listOf("status: provisional", "/api/v1/memory/review", "`remember`", "⚠️").forEach {
            assertTrue(it in page, "$PAGE must contain '$it'")
        }
        val sources = section(page, "Sources and date", PAGE)
        assertTrue(Regex("""\d{4}-\d{2}(-\d{2})?""").containsMatchIn(sources))
    }
}
