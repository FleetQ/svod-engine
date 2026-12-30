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
 * Keeps docs/memory-poisoning-defense.md honest: its sections exist, every `svod-engine` subcommand it names is real
 * and in the CLI help, scanner wording matches the security overview, links resolve, and README, llms.txt and the
 * security questionnaire link to it.
 */
class MemoryPoisoningDefenseDocsConsistencyTest {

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
        const val PAGE = "docs/memory-poisoning-defense.md"
        const val LINK_FROM_ROOT = "](docs/memory-poisoning-defense.md)"

        val SECTIONS = listOf("Threat map", "Run the checks", "What Svod does not defend against", "If you suspect poisoning")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        val first = page.lines().first()
        assertTrue(first.startsWith("# ") && "Memory poisoning" in first, "$PAGE must start with an H1 containing 'Memory poisoning'")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("doctor", "lint", "agent-report", "audit-verify", "undo-agent").forEach {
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
    fun `the threat map covers each control`() {
        val map = section(page, "Threat map", PAGE)
        listOf("requireReview", "contentRules", "personalDataScanning", "secretScanning", "writePaths", "readOnly", "expiresAt", "audit log").forEach {
            assertTrue(it in map, "$PAGE 'Threat map' must mention '$it'")
        }
        val gaps = section(page, "What Svod does not defend against", PAGE).lowercase()
        listOf("prompt injection", "not a security boundary", "outside anchor", "git history", "does not limit reads").forEach {
            assertTrue(it in gaps, "$PAGE gaps section must mention '$it'")
        }
        assertTrue(
            gaps.lines().any { "`remember` ignores" in it && "`status`" in it && "`write` and `edit`" in it && "frontmatter" in it },
            "$PAGE gaps section must say remember ignores a caller's status under review, and write and edit can still change frontmatter",
        )
        assertTrue("skips the review" !in page, "$PAGE must no longer say that an explicit status skips the review")
        val run = section(page, "Run the checks", PAGE).lowercase()
        listOf("engine stopped", "default vault", "--vault").forEach {
            assertTrue(it in run, "$PAGE 'Run the checks' must mention '$it'")
        }
        val suspect = section(page, "If you suspect poisoning", PAGE)
        listOf("--apply", "restore", "audit-verify", "revoke").forEach {
            assertTrue(it in suspect.lowercase(), "$PAGE 'If you suspect poisoning' must mention '$it'")
        }
        assertTrue(
            suspect.lowercase().indexOf("revoke") < suspect.indexOf("undo-agent"),
            "$PAGE 'If you suspect poisoning' must revoke the agent's token before reverting its changes",
        )
    }

    @Test
    fun `scanner wording matches the security overview`() {
        val secret = page.lines().filter { "secretScanning" in it }
        assertTrue(secret.isNotEmpty() && secret.all { "block" in it }, "$PAGE lines naming secretScanning must say block")
        val personal = page.lines().filter { "personalDataScanning" in it }
        assertTrue(personal.isNotEmpty() && personal.all { "review" in it }, "$PAGE lines naming personalDataScanning must say review")
        val rules = page.lines().filter { "contentRules" in it }
        assertTrue(
            rules.isNotEmpty() && rules.all { "reject" in it && "review" in it },
            "$PAGE lines naming contentRules must mention both reject and review",
        )
        // secretScanning, personalDataScanning and contentRules are off by default (security-overview.md).
        val overview = Files.readString(docsDir.resolve("security-overview.md"))
        listOf("Pre-commit secret scan" to "secretScanning", "Personal data review" to "personalDataScanning", "Content rules" to "contentRules")
            .forEach { (heading, control) ->
                val s = section(overview, heading, "docs/security-overview.md")
                assertTrue("`$control`" in s && "off by default" in s, "security-overview.md '$heading' no longer calls $control off by default; update $PAGE")
            }
        val map = section(page, "Threat map", PAGE).lines()
        listOf("secretScanning", "personalDataScanning", "contentRules").forEach { control ->
            assertTrue(
                map.any { control in it } && map.filter { control in it }.all { Regex("[Oo]pt-in `$control`").containsMatchIn(it) },
                "$PAGE 'Threat map' must call $control opt-in",
            )
        }
        val gaps = section(page, "What Svod does not defend against", PAGE).lines()
        val offLine = gaps.firstOrNull { "off by default" in it && "secretScanning" in it && "personalDataScanning" in it && "contentRules" in it }
        assertTrue(offLine != null, "$PAGE gaps section must say secretScanning, personalDataScanning and contentRules are off by default")
        page.lines().filter { "encrypt" in it.lowercase() }.forEach {
            assertTrue("disk" in it.lowercase() || "host" in it.lowercase(), "$PAGE line says encrypt without host/disk wording: $it")
        }
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("security-overview.md", "compliance-controls.md", "quickstart-reviewed-memory.md").forEach { f ->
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
    fun `the page is linked from README, llms txt Docs and the security questionnaire`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val questionnaire = Files.readString(repoRoot.resolve("docs/security-questionnaire.md"))
        assertTrue("](memory-poisoning-defense.md)" in questionnaire, "docs/security-questionnaire.md must link memory-poisoning-defense.md")
    }
}
