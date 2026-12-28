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
 * Keeps docs/compare-tolaria.md honest: it is linked where people look for comparisons, its Svod tools, commands and
 * tool count are real, its links resolve, and every paragraph with a Tolaria fact carries the date it was read.
 */
class CompareTolariaDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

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

    private companion object {
        const val PAGE = "docs/compare-tolaria.md"
        const val READ_ON = "2026-12-27"
        val SVOD_TOOLS = listOf("tree", "write", "edit", "blame", "restore", "remember")
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page is linked from every list of comparisons`() {
        assertTrue("](docs/compare-tolaria.md)" in section("How it compares", read("README.md"), "README.md"))
        assertTrue("](docs/compare-tolaria.md)" in section("Comparisons", read("llms.txt"), "llms.txt"))
        val guide = read("docs/choose-memory-tool.md")
        assertTrue("](compare-tolaria.md)" in section("Find your situation", guide, "docs/choose-memory-tool.md"))
        assertTrue("](compare-tolaria.md)" in section("All comparison pages", guide, "docs/choose-memory-tool.md"))
        assertTrue("](compare-tolaria.md)" in read("docs/README.md") && "](compare-tolaria.md)" in read("docs/overview-for-buyers.md"))
    }

    @Test
    fun `every Svod tool, command and tool count on the page is real`() {
        assertEquals(emptyList(), SVOD_TOOLS.filter { "`$it`" !in page || it !in ADVERTISED_TOOLS })
        val counts = Regex("""(\d+) MCP tools""").findAll(page).map { it.groupValues[1].toInt() }.toList()
        assertEquals(listOf(ADVERTISED_TOOLS.size), counts)
        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue(commands.isNotEmpty())
        assertEquals(emptyList(), commands.filter { parseCommand(arrayOf(it)).let { c -> c is Command.Run || c is Command.Unknown } })
    }

    @Test
    fun `every paragraph and bullet about Tolaria carries the date it was read`() {
        val blocks = page.split(Regex("""\n\n|\n(?=- )""")).filter { "Tolaria" in it && !it.startsWith("#") && !it.startsWith("|") }
        assertTrue(blocks.size > 5)
        assertEquals(emptyList(), blocks.filter { READ_ON !in it && "tolaria.md" !in it })
        assertTrue(section("Side by side").lines().any { it.startsWith("| | Svod | Tolaria (as of $READ_ON) |") })
    }

    @Test
    fun `the page's own links resolve`() {
        val links = Regex("""]\(([^)#]+)[^)]*\)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue(links.isNotEmpty())
        assertEquals(emptyList(), links.filter { !Files.exists(pagePath.parent.resolve(it).normalize()) })
    }
}
