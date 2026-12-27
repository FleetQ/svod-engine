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
 * Keeps docs/offboarding-agents.md honest: sections exist, every `svod-engine` subcommand it names is real and in the
 * CLI help, the checklist order is revoke, revert, verify, the revoke and undo claims match the code, doctor check
 * names exist, links resolve, and the entry
 * pages link to it.
 */
class OffboardingAgentsDocsConsistencyTest {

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
        const val PAGE = "docs/offboarding-agents.md"
        const val LINK_FROM_ROOT = "](docs/offboarding-agents.md)"
        const val RUNBOOK_LINK = "runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation"

        val SECTIONS = listOf("Before you start", "Checklist", "What this does not cover")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        val first = page.lines().first()
        assertTrue(first.startsWith("# ") && "Offboarding" in first, "$PAGE must start with an H1 containing 'Offboarding'")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("agent-report", "undo-agent", "doctor", "audit-verify", "agents").forEach {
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
    fun `the checklist is ordered and complete`() {
        val check = section(page, "Checklist", PAGE)
        val lower = check.lowercase()
        listOf("--since", "--apply", "DELETE /api/v1/agents", "DELETE /api/v1/users", "token file", "default vault").forEach {
            assertTrue(it.lowercase() in lower, "$PAGE 'Checklist' must mention '$it'")
        }
        assertTrue(lower.indexOf("revoke") in 0 until check.indexOf("undo-agent"), "$PAGE must revoke before undo-agent")
        assertTrue(check.indexOf("undo-agent") < check.indexOf("audit-verify"), "$PAGE must run undo-agent before audit-verify")
        assertTrue(check.indexOf("DELETE /api/v1/agents") < check.indexOf("DELETE /api/v1/users"), "$PAGE must delete agents before the person")
    }

    @Test
    fun `revoke and undo claims match the code`() {
        val main = "engine/src/main/kotlin/dev/svod/engine"
        val users = Files.readString(repoRoot.resolve("$main/lifecycle/UserController.kt"))
        assertTrue("bound to agent(s)" in users, "UserController no longer refuses deleting a person with bound agents; update $PAGE")
        assertTrue("refuses to delete a person who still has bound agents" in page, "$PAGE must say the engine refuses deleting a person with bound agents")
        assertTrue("@agents.svod.local" in Files.readString(repoRoot.resolve("$main/Main.kt")), "Main.kt no longer uses @agents.svod.local; update $PAGE")
        assertTrue("@agents.svod.local" in page, "$PAGE must name the unbound agent email `‹agentId›@agents.svod.local`")
        assertTrue("\"svod-undo\"" in Files.readString(repoRoot.resolve("$main/core/Model.kt")), "undo author is no longer svod-undo; update $PAGE")
        assertTrue("`svod-undo`" in page, "$PAGE must name the `svod-undo` author")
        // The config field is `token`; `tokenRef` is only the App API name.
        assertTrue("val token: String" in Files.readString(repoRoot.resolve("$main/lifecycle/SvodConfig.kt")), "SvodConfig agent token field renamed; update $PAGE")
        val configLines = page.lines().filter { "agents[]" in it && "config" in it }
        assertTrue(configLines.isNotEmpty() && configLines.all { "`token`" in it && "tokenRef" !in it }, "$PAGE must name the config field `token`, not tokenRef")
    }

    @Test
    fun `doctor check names exist in Doctor kt`() {
        val doctor = Files.readString(repoRoot.resolve("engine/src/main/kotlin/dev/svod/engine/lifecycle/Doctor.kt"))
        val names = codeOf(page).filter { it == "grants" || it == "expiry" }.distinct()
        listOf("grants", "expiry").forEach {
            assertTrue(it in names, "$PAGE must name `$it` in backticks")
            assertTrue("\"$it\"" in doctor, "Doctor.kt has no check named \"$it\"")
        }
    }

    @Test
    fun `the page says how to reach other vaults`() {
        listOf("Before you start", "Checklist").forEach {
            assertTrue("--vault" in section(page, it, PAGE), "$PAGE '$it' must name `--vault`")
        }
        assertTrue("do not look there" !in page, "$PAGE still says the commands do not look outside the default vault")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        assertTrue(RUNBOOK_LINK in targets, "$PAGE must link $RUNBOOK_LINK")
        listOf("security-overview.md", "compliance-controls.md").forEach { f ->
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
    fun `the page is linked from README, llms txt, the FAQ and the compliance map`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        listOf("faq.md", "compliance-controls.md").forEach {
            assertTrue("](offboarding-agents.md)" in Files.readString(docsDir.resolve(it)), "docs/$it must link offboarding-agents.md")
        }
    }
}
