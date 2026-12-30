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
 * Keeps docs/incident-response.md honest: sections exist, every `svod-engine` subcommand it names is real and in the
 * CLI help, the timeline order is contain, stop, scope, preview, verify, record, links resolve, and the entry pages
 * link to it.
 */
class IncidentResponseDocsConsistencyTest {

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
        const val PAGE = "docs/incident-response.md"
        const val LINK_FROM_ROOT = "](docs/incident-response.md)"
        const val RUNBOOK_LINK = "runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation"

        val SECTIONS = listOf("Before you start", "Timeline", "What this does not cover")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
        val NUMBERED_STEP = Regex("""^\d+\. """)
    }

    @Test
    fun `the page exists and has the expected sections`() {
        val first = page.lines().first()
        assertTrue(first.startsWith("# ") && "Incident" in first, "$PAGE must start with an H1 containing 'Incident'")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("agent-report", "undo-agent", "audit-verify", "doctor", "evidence-pack").forEach {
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
    fun `the timeline is ordered and complete`() {
        val t = section(page, "Timeline", PAGE)
        listOf("--since", "--apply", "--out", "DELETE /api/v1/agents", "PUT /api/v1/agents", "tokenRef", "svod-undo").forEach {
            assertTrue(it in t, "$PAGE 'Timeline' must mention '$it'")
        }
        val order = listOf(
            t.indexOf("DELETE /api/v1/agents"),
            t.indexOf("**Stop the engine"),
            t.indexOf("agent-report"),
            t.indexOf("undo-agent"),
            t.indexOf("--apply"),
            t.indexOf("audit-verify"),
            t.indexOf("doctor"),
            t.indexOf("evidence-pack"),
            t.indexOf("restore-from-backup.md"),
        )
        assertTrue(order.all { it >= 0 }, "$PAGE 'Timeline' is missing a step: $order")
        assertTrue(order == order.sorted(), "$PAGE 'Timeline' steps are out of order: $order")
        assertTrue(t.lines().count { NUMBERED_STEP.containsMatchIn(it) } >= 7, "$PAGE 'Timeline' must be a numbered list of at least 7 steps")
    }

    @Test
    fun `the timeline names the review log`() {
        assertTrue("reviews.json" in section(page, "Timeline", PAGE), "$PAGE 'Timeline' must name reviews.json")
    }

    @Test
    fun `the engine-stopped rotation is named where it applies`() {
        val t = section(page, "Timeline", PAGE)
        val stop = t.indexOf("**Stop the engine")
        assertTrue(stop >= 0 && t.indexOf("svod-engine rotate-token") > stop, "$PAGE 'Timeline' must name `svod-engine rotate-token` after stopping the engine")
        val runbook = Files.readString(docsDir.resolve("runbook-central-instance.md"))
        val seven = runbook.substringAfter("\n## 7. ", "").substringBefore("\n## ")
        assertTrue("svod-engine rotate-token" in seven, "runbook section 7 must name `svod-engine rotate-token`")
    }

    @Test
    fun `the claims match the code`() {
        val main = "engine/src/main/kotlin/dev/svod/engine"
        assertTrue("\"svod-undo\"" in Files.readString(repoRoot.resolve("$main/core/Model.kt")), "undo author is no longer svod-undo; update $PAGE")
        // The config field is `token`; `tokenRef` is only the App API name.
        assertTrue("val token: String" in Files.readString(repoRoot.resolve("$main/lifecycle/SvodConfig.kt")), "SvodConfig agent token field renamed; update $PAGE")
        val configLines = page.lines().filter { "agents[]" in it && "config" in it }
        assertTrue(configLines.isNotEmpty() && configLines.all { "`token`" in it && "tokenRef" !in it }, "$PAGE must name the config field `token`, not tokenRef")
        // A deleted unbound agent has no trailer and no config entry, so only its author email finds its commits.
        assertTrue("@agents.svod.local" in Files.readString(repoRoot.resolve("$main/Main.kt")), "Main.kt no longer uses @agents.svod.local; update $PAGE")
        assertTrue("@agents.svod.local" in section(page, "Timeline", PAGE), "$PAGE 'Timeline' must name the unbound agent email `‹agentId›@agents.svod.local`")
        val before = section(page, "Before you start", PAGE)
        assertTrue("default vault" in before && "engine" in before, "$PAGE 'Before you start' must cover the engine state and the default vault")
    }

    @Test
    fun `the page says how to reach other vaults`() {
        listOf("Before you start", "Timeline").forEach {
            assertTrue("--vault" in section(page, it, PAGE), "$PAGE '$it' must name `--vault`")
        }
        assertTrue("do not look at other vaults" !in page, "$PAGE still says the commands do not look at other vaults")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        assertTrue(RUNBOOK_LINK in targets, "$PAGE must link $RUNBOOK_LINK")
        listOf("offboarding-agents.md", "memory-poisoning-defense.md", "restore-from-backup.md", "security-overview.md").forEach { f ->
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
    fun `the page is linked from README, llms txt and the security questionnaire`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val q = section(Files.readString(docsDir.resolve("security-questionnaire.md")), "Incident response", "docs/security-questionnaire.md")
        assertTrue("](incident-response.md)" in q, "security-questionnaire '## Incident response' must link incident-response.md")
    }
}
