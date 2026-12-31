package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps the scenario-first use-case pages honest: sections, required links, resolving relative links,
 * no stale claims, and links from README and llms.txt.
 */
class UseCaseDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")

    private fun read(page: String): String {
        val path = repoRoot.resolve(page)
        assertTrue(Files.exists(path), "$page does not exist")
        return Files.readString(path)
    }

    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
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

    private companion object {
        val PAGES = listOf("docs/use-case-coding-agent-team.md", "docs/use-case-compliance-audit.md")
        val SECTIONS = listOf("The problem", "How Svod solves it", "What Svod does not do", "Try it")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
    }

    @Test
    fun `each use-case page exists and has the expected sections`() {
        PAGES.forEach { p ->
            val page = read(p)
            assertTrue(page.lines().first().startsWith("# "), "$p must start with an H1")
            val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
            val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
            assertTrue(missing.isEmpty(), "$p is missing '## ' sections: $missing")
        }
    }

    @Test
    fun `each use-case page links quickstart, layered memory, security questionnaire and evaluation`() {
        PAGES.forEach { p ->
            val page = read(p)
            assertTrue("](../README.md#quickstart)" in page || "](quickstart-reviewed-memory.md)" in page, "$p must link a quickstart")
            assertTrue("](layered-memory.md" in page, "$p must link layered-memory.md")
            assertTrue("](security-questionnaire.md" in page, "$p must link security-questionnaire.md")
            assertTrue("](evaluate-svod.md" in page, "$p must link evaluate-svod.md")
        }
    }

    @Test
    fun `every relative link on the use-case pages resolves`() {
        val broken = mutableListOf<String>()
        val anchorCache = mutableMapOf<Path, Set<String>>()
        PAGES.forEach { p ->
            val page = read(p)
            val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
            assertTrue(targets.isNotEmpty(), "$p has no relative links")
            val own = anchorsOf(repoRoot.resolve(p))
            Regex("""\]\(#([^)\s]+)\)""").findAll(page).map { it.groupValues[1] }.filter { it !in own }
                .forEach { broken += "$p: #$it (no heading in page)" }
            targets.forEach { target ->
                val file = target.substringBefore('#')
                val anchor = target.substringAfter('#', "")
                val resolved = docsDir.resolve(file).normalize()
                if (!Files.exists(resolved)) {
                    broken += "$p: $target (no file)"
                } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorCache.getOrPut(resolved) { anchorsOf(resolved) }) {
                    broken += "$p: $target (no heading '#$anchor')"
                }
            }
        }
        assertTrue(broken.isEmpty(), "broken relative links: $broken")
    }

    @Test
    fun `use-case pages make no claim that goes stale`() {
        PAGES.forEach { p ->
            val page = read(p)
            val versions = Regex("""\b\d+\.\d+\.\d+\b""").findAll(page).map { it.value }.toList()
            assertTrue(versions.isEmpty(), "$p must not state a version: $versions")
            val counts = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools?\b""", RegexOption.IGNORE_CASE).findAll(page).map { it.value }.toList()
            assertTrue(counts.isEmpty(), "$p must not state an MCP tool count: $counts")
        }
        val compliance = read(PAGES[1])
        assertTrue("self-host" in compliance, "compliance page must say self-host")
        assertTrue("not certified" in compliance || "no certification" in compliance, "compliance page must say Svod holds no certification")
    }

    @Test
    fun `the compliance page describes asOf and its limit`() {
        val page = read(PAGES[1])
        val solves = section(page, "How Svod solves it", PAGES[1])
        listOf("`asOf`", "`context_pack`", "`enumerate=true`").forEach {
            assertTrue(it in solves, "compliance page '## How Svod solves it' does not mention $it")
        }
        val limits = section(page, "What Svod does not do", PAGES[1])
        assertTrue(
            "`asOf`" in limits && "not proof of what an agent actually read" in limits,
            "compliance page '## What Svod does not do' must say asOf does not prove what an agent read",
        )
    }

    @Test
    fun `use-case pages are linked from README and llms txt`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        val readmeScenarios = section(readme, "Example scenarios", "README")
        val llmsDocs = section(llms, "Docs", "llms.txt")
        PAGES.forEach { p ->
            val link = "]($p)"
            assertTrue(link in readmeScenarios, "README '## Example scenarios' must link $link")
            assertTrue(link in llmsDocs, "llms.txt '## Docs' must link $link")
        }
    }
}
