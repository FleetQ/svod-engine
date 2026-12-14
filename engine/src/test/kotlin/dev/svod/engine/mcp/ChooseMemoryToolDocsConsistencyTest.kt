package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/choose-memory-tool.md in step with the docs/compare-*.md pages and README '## How it compares':
 * it links every comparison page, its relative links resolve, it has six situations and an honest
 * "not the right pick" section, and any tool count matches the live tools/list.
 */
class ChooseMemoryToolDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val readme: String by lazy { Files.readString(repoRoot.resolve("README.md")) }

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

    /** The text of the guide's `### <title>` situation up to the next heading of any level. */
    private fun situation(title: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("### ") && title in it }
        assertTrue(start >= 0, "$PAGE has no '### $title' situation")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("#") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /** Markdown link targets on the page, e.g. `compare-mem0.md#importing-an-existing-mem0-export`. */
    private fun linkTargets(text: String): List<String> = LINK.findAll(text).map { it.groupValues[1].trim() }.toList()

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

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

    private fun comparePages(): List<String> = Files.list(docsDir).use { stream ->
        stream.map { it.fileName.toString() }
            .filter { it.startsWith("compare-") && it.endsWith(".md") }
            .sorted()
            .toList()
    }

    private companion object {
        const val PAGE = "docs/choose-memory-tool.md"
        const val TITLE = "# Which agent memory tool fits you?"

        val LINK = Regex("""\]\(([^)\s]+)\)""")

        /** An ATX heading line; the group is its text without an optional closing `#` sequence. */
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")

        val UNESCAPED_PIPE = Regex("""(?<!\\)\|""")
        val SEPARATOR_CELL = Regex(""":?-+:?""")

        /** A reported competitor claim: the ⚠️ marker, then `reported (as of <date>)` like the compare pages. */
        val REPORTED = Regex("""⚠️ reported \(as of \d{4}-\d{2}-\d{2}\)""")

        /** The git-first table header cells after the empty corner cell: Svod, then the competitors. */
        val GIT_FIRST_COLUMNS = listOf("Svod", "mnemonic", "Hypermnesic", "memory-mcp")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and starts with the guide title`() {
        assertEquals(TITLE, page.lines().first().trim(), "$PAGE must start with '$TITLE'")
    }

    @Test
    fun `the guide links every docs compare page`() {
        val pages = comparePages()
        assertTrue(pages.isNotEmpty(), "docs/ has no compare-*.md pages")
        val missing = pages.filter { "]($it" !in page }
        assertTrue(missing.isEmpty(), "$PAGE does not link these comparison pages: $missing")
    }

    @Test
    fun `every relative link on the guide resolves to an existing file`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        val broken = mutableListOf<String>()
        targets.forEach { target ->
            val file = target.substringBefore('#')
            val anchor = target.substringAfter('#', "")
            val resolved = docsDir.resolve(file).normalize()
            if (!Files.exists(resolved)) {
                broken += "$target (no file)"
            } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorsOf(resolved)) {
                broken += "$target (no heading '#$anchor')"
            }
        }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `every comparison page the guide links is also linked from README How it compares`() {
        val compares = section(readme, "How it compares", "README")
        val linked = linkTargets(page).map { it.substringBefore('#') }
            .filter { it.startsWith("compare-") && it.endsWith(".md") }
            .distinct()
        assertTrue(linked.isNotEmpty(), "$PAGE links no comparison page")
        val missing = linked.filter { "](docs/$it)" !in compares }
        assertTrue(missing.isEmpty(), "README '## How it compares' does not link: $missing")
    }

    @Test
    fun `the guide has the six situations, each with a link`() {
        val lines = section("Find your situation").lines()
        val starts = lines.indices.filter { lines[it].startsWith("### ") }
        assertEquals(6, starts.size, "$PAGE '## Find your situation' needs exactly six '### ' subsections")
        val bounds = starts + lines.size
        val unlinked = starts.indices.filter { i ->
            val body = lines.subList(bounds[i] + 1, bounds[i + 1]).joinToString("\n")
            linkTargets(body).none { isRelative(it) && it.substringBefore('#').endsWith(".md") }
        }.map { lines[starts[it]] }
        assertTrue(unlinked.isEmpty(), "$PAGE situations without a relative .md link: $unlinked")
    }

    @Test
    fun `the When Svod is not the right pick section is not empty`() {
        val bullets = section("When Svod is not the right pick").lines().drop(1).filter { it.startsWith("- ") }
        assertTrue(bullets.size >= 2, "$PAGE '## When Svod is not the right pick' needs at least two '- ' bullets, found ${bullets.size}")
        assertTrue(bullets.any { "hosted" in it.lowercase() }, "$PAGE '## When Svod is not the right pick' must name hosted")
    }

    @Test
    fun `the hosted-store situation names the import-mem0 command`() {
        val text = situation("You are moving off a hosted store")
        assertTrue("import-mem0" in text, "$PAGE hosted-store situation does not name svod-engine import-mem0")
        assertTrue("There is no CLI subcommand" !in text, "$PAGE hosted-store situation still says there is no CLI subcommand")
    }

    @Test
    fun `the shared-memory situation links the Engram page and names per-agent tokens`() {
        val text = situation("Several agents or people share one memory")
        assertTrue("](compare-engram.md" in text, "$PAGE shared-memory situation does not link compare-engram.md")
        assertTrue("bearer token" in text, "$PAGE shared-memory situation does not name the per-agent bearer token")
    }

    /**
     * The git-first table: rows starting with '|', separator row removed, trimmed cells split on unescaped `|`.
     * Asserts the table exists and every body row has as many cells as the header.
     */
    private fun gitFirstTable(): List<List<String>> {
        val table = section("Git-first memory servers").lines()
            .filter { it.trimStart().startsWith("|") }
            .map { line -> line.trim().removePrefix("|").removeSuffix("|").split(UNESCAPED_PIPE).map { it.trim() } }
            .filterNot { row -> row.all { SEPARATOR_CELL.matches(it) } }
        assertTrue(table.size >= 2, "$PAGE '## Git-first memory servers' has no table with a header and body rows")
        val width = table.first().size
        val ragged = table.drop(1).filter { it.size != width }
        assertTrue(ragged.isEmpty(), "$PAGE git-first table rows must have $width cells like the header: $ragged")
        return table
    }

    @Test
    fun `the guide has a Git-first memory servers section`() {
        val header = gitFirstTable().first()
        GIT_FIRST_COLUMNS.forEach {
            assertTrue(it in header, "$PAGE git-first table header has no '$it' column: $header")
        }
    }

    @Test
    fun `every competitor cell in the git-first table is marked or says not verified`() {
        val table = gitFirstTable()
        val cols = GIT_FIRST_COLUMNS.drop(1).map { table.first().indexOf(it) }
        assertTrue(cols.all { it >= 0 }, "$PAGE git-first table is missing a competitor column: ${table.first()}")
        val bad = table.drop(1).flatMap { row -> cols.map { row[it] } }
            .filter { !REPORTED.containsMatchIn(it) && "not verified" !in it.lowercase() }
        assertTrue(
            bad.isEmpty(),
            "$PAGE git-first competitor cells neither marked '⚠️ reported (as of YYYY-MM-DD)' nor 'not verified': $bad",
        )
    }

    @Test
    fun `the git-first table rows cover review, rollback, audit chain and access control`() {
        val first = gitFirstTable().drop(1).map { it.first() }
        listOf("Review queue", "Rollback", "Audit chain", "Access control").forEach { name ->
            assertTrue(first.any { name in it }, "$PAGE git-first table has no '$name' row: $first")
        }
    }

    @Test
    fun `the git-first section tells memory-mcp apart from agent-memory-mcp`() {
        val text = section("Git-first memory servers")
        assertTrue("agent-memory-mcp" in text, "$PAGE git-first section does not mention agent-memory-mcp")
        assertTrue("](compare-reviewed-memory.md" in text, "$PAGE git-first section does not link compare-reviewed-memory.md")
    }

    @Test
    fun `any tool count on the guide equals the advertised tool list`() {
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        if (matches.isEmpty()) return
        val count = ADVERTISED_TOOLS.size
        val wrong = matches.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }
}
