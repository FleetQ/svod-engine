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
 * Keeps docs/compliance-controls.md honest: its sections exist, every `svod-engine` subcommand it names is real and
 * in the CLI help, its relative links resolve, and README, llms.txt and the compliance use case link to it.
 */
class ComplianceControlsDocsConsistencyTest {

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
        const val PAGE = "docs/compliance-controls.md"
        const val LINK_FROM_ROOT = "](docs/compliance-controls.md)"

        val SECTIONS = listOf("Control map", "Run the checks", "What these commands do not prove")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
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
        listOf("doctor", "lint", "audit-verify", "agent-report", "undo-agent", "evidence-pack", "agents").forEach {
            assertTrue(it in words, "$PAGE must name `svod-engine $it`")
        }
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `the control map covers each control`() {
        val map = section(page, "Control map", PAGE)
        listOf("audit log", "review", "secretScanning", "writePaths", "role").forEach {
            assertTrue(it in map, "$PAGE 'Control map' must mention '$it'")
        }
        assertTrue("erasure-guide.md" in map, "$PAGE 'Control map' must link erasure-guide.md")
        assertTrue("erase" in map.lowercase(), "$PAGE 'Control map' must mention erase")
        val gaps = section(page, "What these commands do not prove", PAGE).lowercase()
        assertTrue("git history" in gaps, "$PAGE gaps section must mention 'git history'")
        listOf("token expiry", "certification", "encryption", "outside anchor", "session transcripts").forEach {
            assertTrue(it in gaps, "$PAGE gaps section must mention '$it'")
        }
        // lint and agent-report take the vault lock; on a running engine they exit 2 without a report.
        val run = section(page, "Run the checks", PAGE).lowercase()
        listOf("engine stopped", "default vault", "--vault").forEach {
            assertTrue(it in run, "$PAGE 'Run the checks' must mention '$it'")
        }
        val runExact = section(page, "Run the checks", PAGE)
        listOf("SHA256SUMS", "manifest.json", "agents.json").forEach {
            assertTrue(it in runExact, "$PAGE 'Run the checks' must mention '$it'")
        }
    }

    @Test
    fun `the approval row names require-approved and the gaps say git authorship is not signed`() {
        val row = section(page, "Control map", PAGE).lines().single { it.startsWith("| Do agent memories need") }
        assertTrue("--require-approved" in row, "$PAGE approval row must name --require-approved: $row")
        val gaps = section(page, "What these commands do not prove", PAGE).lowercase()
        assertTrue("git authorship is not signed" in gaps, "$PAGE gaps section must say git authorship is not signed")
    }

    @Test
    fun `the review log is named and described as a record, not proof`() {
        assertTrue("reviews.json" in section(page, "Run the checks", PAGE), "$PAGE 'Run the checks' must name reviews.json")
        val line = section(page, "What these commands do not prove", PAGE).lines().single { "reviews.json" in it }
        assertTrue("record" in line && "not cryptographic proof" in line, "$PAGE gaps must say reviews.json is a record: $line")
    }

    @Test
    fun `secret scanning is described as blocking, not review`() {
        val lines = page.lines().filter { "secretScanning" in it }
        assertTrue(lines.isNotEmpty(), "$PAGE must name secretScanning")
        lines.forEach { assertTrue("block" in it, "$PAGE line naming secretScanning must say it blocks: $it") }
        val personal = page.lines().filter { "personalDataScanning" in it }
        assertTrue(personal.isNotEmpty() && personal.all { "review" in it }, "$PAGE must tie personalDataScanning to review")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        assertTrue(targets.any { it.substringBefore('#') == "security-overview.md" }, "$PAGE must link security-overview.md")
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
    fun `the page is linked from README, llms txt Docs and the compliance use case`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val useCase = Files.readString(repoRoot.resolve("docs/use-case-compliance-audit.md"))
        assertTrue("](compliance-controls.md)" in useCase, "docs/use-case-compliance-audit.md must link compliance-controls.md")
    }
}
