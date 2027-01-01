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
 * Keeps docs/troubleshooting.md honest: its symptom sections exist, every `svod-engine` subcommand and every
 * doctor check it names is real, its relative links resolve, and README, llms.txt and the FAQ link to it.
 */
class TroubleshootingDocsConsistencyTest {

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
        const val PAGE = "docs/troubleshooting.md"
        const val LINK_FROM_ROOT = "](docs/troubleshooting.md)"

        val SYMPTOMS = listOf(
            "MCP client does not connect", "Search returns nothing", "Note stuck in review",
            "Obsidian", "Write refused", "Port or token wrong", "Vault is not a git repo", "Engine does not start",
            "Agent does not get a note",
        )
        val CHECKS = listOf("config", "agents", "secrets", "tls", "vault", "obsidian", "engine", "ports", "embedder", "grants")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")
        val CHECK_MENTION = Regex("""doctor check `([a-z]+)`""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SYMPTOMS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' symptom sections: $missing")
    }

    @Test
    fun `the engine start section names the four messages`() {
        val start = section(page, "Engine does not start", PAGE)
        listOf("unknown command", "config", "cannot listen on", "vault is locked").forEach {
            assertTrue(it in start, "$PAGE 'Engine does not start' must mention '$it'")
        }
    }

    @Test
    fun `the client does not connect section names doctor --connect`() {
        val text = section(page, "MCP client does not connect", PAGE)
        assertTrue("svod-engine doctor <config.json> --connect --agent" in text, "$PAGE 'MCP client does not connect' must name doctor --connect")
    }

    @Test
    fun `the stuck in review section names the review command`() {
        val stuck = section(page, "Note stuck in review", PAGE)
        assertTrue("svod-engine review " in stuck, "$PAGE 'Note stuck in review' must name `svod-engine review`")
    }

    @Test
    fun `the reboot section and the README background service section name the service command`() {
        val reboot = section(page, "Engine is not running after a reboot", PAGE)
        assertTrue("svod-engine service " in reboot, "$PAGE 'Engine is not running after a reboot' must name `svod-engine service`")
        assertTrue("enable-linger" in reboot, "$PAGE 'Engine is not running after a reboot' must name enable-linger")
        val readme = Files.readString(repoRoot.resolve("README.md"))
        val service = section(readme, "Run it as a background service", "README", "#### ")
        assertTrue("service ~/svod/config.json --install" in service, "README background service section must name the command")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("doctor", "lint").forEach { assertTrue(it in words, "$PAGE must name `svod-engine $it`") }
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
    fun `every doctor check the page cites is one Doctor reports`() {
        val doctor = Files.readString(repoRoot.resolve("engine/src/main/kotlin/dev/svod/engine/lifecycle/Doctor.kt"))
        val reported = (
            Regex("""Check\(\s*Status\.[A-Z]+,\s*"([a-z]+)""").findAll(doctor).map { it.groupValues[1] } +
                Regex("""val name = "([a-z]+) '""").findAll(doctor).map { it.groupValues[1] }
            ).toSet()
        assertTrue(reported.containsAll(CHECKS), "Doctor.kt check names not read correctly: $reported")
        val cited = CHECK_MENTION.findAll(page).map { it.groupValues[1] }.toSet()
        assertTrue(cited.isNotEmpty(), "$PAGE cites no doctor check as 'doctor check `name`'")
        val unknown = cited - reported
        assertTrue(unknown.isEmpty(), "$PAGE cites doctor checks Doctor.kt does not report: $unknown")
        val missing = CHECKS.filter { it !in cited }
        assertTrue(missing.isEmpty(), "$PAGE never cites these doctor checks: $missing")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("obsidian.md", "connect-clients.md", "quickstart-reviewed-memory.md").forEach { f ->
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
    fun `the page is linked from README Troubleshooting, llms txt Docs and the FAQ`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Troubleshooting", "README", "### "), "README '### Troubleshooting' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val faq = Files.readString(repoRoot.resolve("docs/faq.md"))
        assertTrue("](troubleshooting.md)" in faq, "docs/faq.md must link troubleshooting.md")
    }
}
