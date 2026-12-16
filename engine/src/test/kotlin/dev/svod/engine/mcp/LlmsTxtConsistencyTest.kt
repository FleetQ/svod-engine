package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeps the repo-root `llms.txt` (the short summary for AI assistants and crawlers) in line with the
 * engine version, the live tools/list (and its read/write split), the default MCP and App API addresses,
 * the licence and the files it links.
 */
class LlmsTxtConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val llmsPath: Path = repoRoot.resolve("llms.txt")

    private fun llms(): String {
        assertTrue(Files.exists(llmsPath), "llms.txt is missing at the repo root")
        return Files.readString(llmsPath)
    }

    private fun readmeSection(heading: String): String {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun lineNo(text: String, index: Int): Int = text.substring(0, index).count { it == '\n' } + 1

    /** The backticked names on the llms.txt line starting with [label]. */
    private fun namesOn(text: String, label: String): Set<String> {
        val line = text.lines().firstOrNull { it.startsWith(label) }
        assertTrue(line != null, "llms.txt has no line starting with '$label'")
        return Regex("`([a-z0-9_]+)`").findAll(line.removePrefix(label)).map { it.groupValues[1] }.toSet()
    }

    private companion object {
        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }

        const val BLOB_PREFIX = "https://github.com/FleetQ/svod-engine/blob/main/"
    }

    @Test
    fun `llms txt Docs section links the connect-clients page`() {
        val lines = llms().lines()
        val start = lines.indexOfFirst { it.trim() == "## Docs" }
        assertTrue(start >= 0, "llms.txt has no '## Docs' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        val text = lines.subList(start, end).joinToString("\n")
        assertTrue("](docs/connect-clients.md)" in text, "llms.txt '## Docs' does not link docs/connect-clients.md")
    }

    @Test
    fun `llms txt exists and starts with an H1 and a blockquote summary`() {
        val lines = llms().lines()
        assertEquals("# Svod", lines.first(), "llms.txt line 1 must be '# Svod'")
        val summary = lines.drop(1).firstOrNull { it.isNotBlank() }.orEmpty()
        assertTrue(summary.startsWith("> "), "the first non-blank line after the H1 must be a '> ' blockquote summary, found: '$summary'")
    }

    @Test
    fun `llms txt points to the latest release and states no engine version that could go stale`() {
        val text = llms()
        val stated = Regex("""(?:\bversion:?\s+v?|\bv)(\d+\.\d+\.\d+)""", RegexOption.IGNORE_CASE).findAll(text)
            .map { "line ${lineNo(text, it.range.first)}: '${it.value}'" }.toList()
        assertTrue(stated.isEmpty(), "llms.txt must not state an engine version (it went stale between releases): $stated")
        assertTrue("github.com/FleetQ/svod-engine/releases/latest" in text, "llms.txt does not link the latest release")
    }

    @Test
    fun `llms txt lists exactly the advertised MCP tool names`() {
        val text = llms()
        val advertised = ADVERTISED_TOOLS.toSet()
        // A READ_ONLY agent is offered exactly the READER tools, so that is what "Read tools" must list.
        val readers = advertised.filter { GrantResolver.REQUIRED[it] == GrantRole.READER }.toSet()
        listOf("- Read tools:" to readers, "- Write tools:" to advertised - readers).forEach { (label, expected) ->
            val listed = namesOn(text, label)
            assertEquals(
                expected.sorted(), listed.sorted(),
                "llms.txt '$label' differs from tools/list: missing ${expected - listed}, extra ${listed - expected}",
            )
        }
        val count = ADVERTISED_TOOLS.size
        val counts = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(text).toList()
        val wrong = counts.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineNo(text, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "llms.txt tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `llms txt names the default MCP endpoint and stores no token`() {
        val text = llms()
        val defaults = SvodConfig()
        val url = ConfigInit.mcpUrl(defaults)
        assertTrue(url in text, "llms.txt does not name the default MCP endpoint $url")
        val appApi = "${defaults.host}:${defaults.appApiPort}"
        assertTrue(appApi in text, "llms.txt does not name the default App API address $appApi")
        assertFalse("friday-" in text, "llms.txt must not contain a sample token")
        val bearers = Regex("""Bearer (\S[^"`\n]*)""").findAll(text).map { it.groupValues[1].trim() }.toList()
        val bad = bearers.filterNot { Regex("""^<[^<>]+>$""").matches(it) }
        assertTrue(bad.isEmpty(), "every 'Bearer ' in llms.txt must be followed by an <angle-bracket> placeholder, found: $bad")
    }

    @Test
    fun `every relative link in llms txt resolves to a file in the repo`() {
        val text = llms()
        val targets = Regex("""\]\(([^)\s]+)\)""").findAll(text).map { it.groupValues[1] }.toList()
        assertTrue(targets.isNotEmpty(), "llms.txt has no links")
        val missing = targets.mapNotNull { target ->
            val relative = when {
                target.startsWith(BLOB_PREFIX) -> target.removePrefix(BLOB_PREFIX)
                target.startsWith("http://") || target.startsWith("https://") -> return@mapNotNull null
                else -> target
            }.substringBefore('#')
            val resolved = repoRoot.resolve(relative).normalize()
            if (relative.isEmpty() || !resolved.startsWith(repoRoot.normalize()) || !Files.isRegularFile(resolved)) target else null
        }
        assertTrue(missing.isEmpty(), "llms.txt links to files that do not exist in the repo: $missing")
    }

    @Test
    fun `llms txt Comparisons lists every docs compare page`() {
        val lines = llms().lines()
        val start = lines.indexOfFirst { it.trim() == "## Comparisons" }
        assertTrue(start >= 0, "llms.txt has no '## Comparisons' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        val section = lines.subList(start, end).joinToString("\n")
        val pages = Files.list(repoRoot.resolve("docs")).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.startsWith("compare-") && it.endsWith(".md") }.sorted().toList()
        }
        assertTrue(pages.isNotEmpty(), "docs/ has no compare-*.md pages")
        val missing = pages.filter { "](docs/$it)" !in section }
        assertTrue(missing.isEmpty(), "llms.txt '## Comparisons' does not link: $missing")
    }

    @Test
    fun `llms txt states the Apache-2_0 license and LICENSE agrees`() {
        assertTrue("Apache-2.0" in llms(), "llms.txt does not state the Apache-2.0 license")
        assertTrue("Apache License" in Files.readString(repoRoot.resolve("LICENSE")), "LICENSE is not the Apache License")
    }

    @Test
    fun `README mentions llms txt in Find Svod in MCP directories`() {
        val text = readmeSection("Find Svod in MCP directories")
        assertTrue("[`llms.txt`](llms.txt)" in text, "README '## Find Svod in MCP directories' does not link [`llms.txt`](llms.txt)")
        assertTrue("LlmsTxtConsistencyTest" in text, "README version-bump note does not name LlmsTxtConsistencyTest")
    }
}
