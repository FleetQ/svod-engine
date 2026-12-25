package dev.svod.engine.mcp

import dev.svod.engine.memory.VaultLint
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/audit-fence-2026-12-06.md honest: its sections and date, every `File.kt:line` citation (the file exists
 * once under engine/src/main/kotlin and has that line), the key citations still point at what the page says they do,
 * the tools it says exist or are missing match the live tools/list, and any MCP tool count it states is right.
 */
class AuditFenceDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val mainSources: Path = repoRoot.resolve("engine/src/main/kotlin")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val kotlinFiles: List<Path> by lazy {
        Files.walk(mainSources).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() }
    }

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /** The source file a citation names: a repo-relative path, or a bare file name unique under engine/src/main/kotlin. */
    private fun resolve(name: String): Path {
        if ('/' in name) {
            val p = repoRoot.resolve(name)
            assertTrue(Files.isRegularFile(p), "$PAGE cites $name, which does not exist")
            return p
        }
        val hits = kotlinFiles.filter { it.name == name }
        assertTrue(hits.isNotEmpty(), "$PAGE cites $name, which is not under engine/src/main/kotlin")
        assertTrue(hits.size == 1, "$PAGE cites $name, which is ambiguous: $hits")
        return hits.single()
    }

    private val sourceCache = HashMap<String, List<String>>()

    /** The lines of a cited file, read once per file however often the page cites it. */
    private fun sourceLines(name: String): List<String> = sourceCache.getOrPut(name) { Files.readAllLines(resolve(name)) }

    private companion object {
        const val PAGE = "docs/audit-fence-2026-12-06.md"
        const val TITLE_PREFIX = "# Fence audit"

        val SECTIONS = listOf("F1", "F2", "F3", "Method and date")

        val CITATION = Regex("""([\w/]+\.kt):(\d+)(?:[-–](\d+))?""")

        /** Citations the audit's conclusions rest on, and text their cited line must still contain. */
        val ANCHORS = mapOf(
            "SvodMcpServer.kt:458" to "tool(\"promote\"",
            "SvodTools.kt:831" to "fun promote(",
            "GrantResolver.kt:15" to "put(\"promote\", GrantRole.MAINTAINER)",
            "GrantResolver.kt:34" to "if (!optedIn(agent)) return null",
            "SvodTools.kt:1153" to "superseded_by",
            "SvodEngine.kt:257" to "fun promote(",
            "SvodTools.kt:1185" to "fm[\"source\"]",
            "MemoryReview.kt:327" to "\"source\"",
            "MemoryReview.kt:198" to "needs-review",
            "MemoryReview.kt:195" to "ReviewOutcome.Superseded",
            "SvodMcpServer.kt:475" to "tool(\"remember\"",
            "VaultLint.kt:19" to "enum class Kind",
            "IndexService.kt:553" to "fun searchAsOf(",
            "IndexService.kt:594" to "fun provenanceAt(",
        )

        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections and date`() {
        assertTrue(page.lines().first().trim().startsWith(TITLE_PREFIX), "$PAGE must start with '$TITLE_PREFIX'")
        SECTIONS.forEach { section(it) }
        assertTrue("2026-12-06" in section("Method and date"), "$PAGE '## Method and date' must carry 2026-12-06")
    }

    @Test
    fun `every file and line citation resolves`() {
        val citations = CITATION.findAll(page).toList()
        assertTrue(citations.size >= 20, "$PAGE should cite its evidence as File.kt:line, found ${citations.size}")
        val bad = citations.mapNotNull { m ->
            val lines = sourceLines(m.groupValues[1])
            val from = m.groupValues[2].toInt()
            val to = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: from
            if (from < 1 || to < from || to > lines.size) "line ${lineOf(page, m.range.first)}: '${m.value}' (file has ${lines.size} lines)" else null
        }
        assertTrue(bad.isEmpty(), "$PAGE has citations outside their file: $bad")
    }

    @Test
    fun `the key citations still point at what the page says`() {
        // Compare whole citations, so "VaultLint.kt:190" does not count as citing "VaultLint.kt:19".
        val cited = CITATION.findAll(page).map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toSet()
        ANCHORS.forEach { (citation, expected) ->
            assertTrue(citation in cited, "$PAGE no longer cites $citation")
            val (file, line) = citation.split(':')
            val text = sourceLines(file)[line.toInt() - 1]
            assertTrue(expected in text, "$citation should contain '$expected' but is: '${text.trim()}'")
        }
    }

    @Test
    fun `the lint kind count matches VaultLint`() {
        assertEquals(11, VaultLint.Kind.entries.size, "VaultLint kinds changed; update $PAGE F1 (e) and F2")
        assertTrue("eleven finding kinds" in section("F1"), "$PAGE F1 must state VaultLint's eleven finding kinds")
        VaultLint.Kind.entries.forEach { assertTrue("`${it.name}`" in section("F1"), "$PAGE F1 does not name lint kind ${it.name}") }
    }

    @Test
    fun `the tools the page says exist or are missing match the advertised list`() {
        assertTrue("promote" in ADVERTISED_TOOLS, "$PAGE says a 'promote' tool exists, but tools/list does not have it")
        assertTrue("remember" in ADVERTISED_TOOLS, "$PAGE cites 'remember', but tools/list does not have it")
        listOf("verify", "synthesize").forEach {
            assertTrue(it !in ADVERTISED_TOOLS, "$PAGE says there is no '$it' tool, but tools/list has one")
            assertTrue(it in section("F3"), "$PAGE F3 must name the missing '$it' tool")
        }
    }

    @Test
    fun `every vault count is marked not checked`() {
        val rows = section("F2").lines().filter { it.startsWith("| ") && !it.startsWith("| Count") }
        assertTrue(rows.size >= 6, "$PAGE F2 needs a row per count, found ${rows.size}")
        val bad = rows.filter { "not checked: no vault data in the checkout" !in it }
        assertTrue(bad.isEmpty(), "$PAGE F2 vault counts must be marked 'not checked': $bad")
    }

    @Test
    fun `any tool count on the page equals the advertised tool list`() {
        val count = ADVERTISED_TOOLS.size
        val wrong = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page)
            .filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }.toList()
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }
}
