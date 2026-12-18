package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/upgrade.md honest: its sections exist, every `svod-engine` subcommand it names is real and in the
 * CLI help, its relative links resolve, and README, llms.txt, the FAQ, troubleshooting and cost of ownership link to it.
 */
class UpgradeDocsConsistencyTest {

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

    private fun codeOf(text: String): List<String> {
        val out = mutableListOf<String>()
        val prose = StringBuilder()
        var inFence = false
        val fence = StringBuilder()
        text.lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) out += fence.toString().also { fence.clear() }
                inFence = !inFence
            } else if (inFence) {
                fence.append(line).append('\n')
            } else {
                prose.append(line).append('\n')
            }
        }
        if (inFence) out += fence.toString()
        out += INLINE_CODE.findAll(prose).map { it.groupValues[1] }
        return out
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
        const val PAGE = "docs/upgrade.md"
        const val LINK_FROM_ROOT = "](docs/upgrade.md)"

        val SECTIONS = listOf("Before you upgrade", "Back up", "Upgrade", "Check after the upgrade", "Roll back", "CHANGELOG checklist")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+(--?[a-z][a-z-]*|[a-z][a-z-]*)""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("--version", "doctor", "lint", "audit-verify", "undo-agent").forEach {
            assertTrue(it in words, "$PAGE must name `svod-engine $it`")
        }
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            if (it == "--version") cmd !is Command.Version else cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("troubleshooting.md", "cost-of-ownership.md", "runbook-central-instance.md", "../CHANGELOG.md").forEach { f ->
            assertTrue(targets.any { it.substringBefore('#') == f }, "$PAGE must link $f")
        }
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
    fun `the page names the CHANGELOG items to check`() {
        val s = section(page, "CHANGELOG checklist", PAGE).lowercase()
        listOf("breaking", "mcp tool", "app api contract", "reindex").forEach {
            assertTrue(it in s, "$PAGE 'CHANGELOG checklist' must mention '$it'")
        }
    }

    @Test
    fun `the page is linked from README, llms txt Docs, the FAQ, troubleshooting and cost of ownership`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Download & install", "README"), "README '## Download & install' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val faq = Files.readString(repoRoot.resolve("docs/faq.md"))
        assertTrue("](upgrade.md)" in faq, "docs/faq.md must link upgrade.md")
        val trouble = Files.readString(repoRoot.resolve("docs/troubleshooting.md"))
        assertTrue("](upgrade.md)" in trouble, "docs/troubleshooting.md must link upgrade.md")
        val cost = Files.readString(repoRoot.resolve("docs/cost-of-ownership.md"))
        assertTrue("](upgrade.md)" in cost, "docs/cost-of-ownership.md must link upgrade.md")
    }
}
