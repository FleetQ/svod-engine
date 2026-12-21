package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/adoption-playbook.md honest: its sections exist, every week names a real `svod-engine` subcommand, every
 * lint flag and check it names is real, every config key exists, it says the acceptance rate is counted by hand, its
 * links resolve, and README, llms.txt, the docs map and evaluate-svod link to it.
 */
class AdoptionPlaybookDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** GitHub-style heading anchors of [text] (fenced code skipped, duplicates suffixed -1, -2, ...). */
    private fun anchorsOf(text: String): Set<String> {
        var inFence = false
        val seen = mutableMapOf<String, Int>()
        val anchors = mutableSetOf<String>()
        for (line in text.lines()) {
            if (line.trimStart().startsWith("```")) inFence = !inFence
            if (inFence) continue
            val heading = HEADING.matchEntire(line) ?: continue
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
        const val PAGE = "docs/adoption-playbook.md"
        val WEEKS = listOf("Week 1", "Week 2", "Week 3", "Week 4")
        val SECTIONS = listOf("Before week 1") + WEEKS + listOf("Success metrics", "Common failure modes")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
        /** One `svod-engine <cmd> args...` invocation, args up to the closing backtick or end of line. */
        val INVOCATION = Regex("""svod-engine\s+([a-z][a-z0-9-]*)([^`\n]*)""")
        val FLAG = Regex("""--[a-z][a-z-]*""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every week names a real svod-engine subcommand`() {
        // exact subcommand words from the help's usage lines, so a prefix such as `audit` does not match `audit-verify`
        val helpCommands = usageText().lines().map { it.trim() }.filter { it.startsWith("svod-engine ") }
            .map { it.removePrefix("svod-engine ").substringBefore(' ') }.toSet()
        for (week in WEEKS) {
            val words = SUBCOMMAND.findAll(section(page, week, PAGE)).map { it.groupValues[1] }.distinct().toList()
            assertTrue(words.isNotEmpty(), "$PAGE '$week' must quote at least one svod-engine subcommand")
            // An unrecognised word parses as a config path, so it would start the engine instead.
            val bad = words.filter { parseCommand(arrayOf(it)) is Command.Run }
            assertTrue(bad.isEmpty(), "$PAGE '$week' names svod-engine subcommands that do not exist: $bad")
        }
        val all = SUBCOMMAND.findAll(page).map { it.groupValues[1] }.distinct().toList()
        val bad = all.filter { it !in helpCommands }
        assertTrue(bad.isEmpty(), "$PAGE names subcommands missing from the CLI help: $bad")
    }

    /** Flags the CLI help lists for [cmd]: its usage line and the indented description lines under it. */
    private fun helpFlagsOf(usage: String, cmd: String): Set<String> {
        val lines = usage.lines().map { it.trim() }
        val start = lines.indexOfFirst { it == "svod-engine $cmd" || it.startsWith("svod-engine $cmd ") }
        if (start < 0) return emptySet()
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("svod-engine") } ?: lines.size
        return lines.slice(start until end).flatMap { l -> FLAG.findAll(l).map { it.value }.toList() }.toSet()
    }

    @Test
    fun `every command flag and lint check the page names is real`() {
        val usage = usageText()
        val invocations = INVOCATION.findAll(page).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertTrue(invocations.any { (cmd, args) -> cmd == "lint" && "--orphans" in args }, "$PAGE uses no svod-engine lint --orphans")
        val badFlags = invocations.flatMap { (cmd, args) ->
            val known = helpFlagsOf(usage, cmd)
            FLAG.findAll(args).map { it.value }.filter { it !in known }.map { "$cmd $it" }.toList()
        }
        assertTrue(badFlags.isEmpty(), "$PAGE uses flags the CLI help does not list for that command: $badFlags")
        val allFlags = FLAG.findAll(usage).map { it.value }.toSet()
        val prose = Regex("""`(--[a-z][a-z-]*)`""").findAll(page).map { it.groupValues[1] }.toSet()
        assertTrue((prose - allFlags).isEmpty(), "$PAGE names flags missing from the CLI help: ${prose - allFlags}")

        val labels = VaultLint.Kind.entries.map { VaultLint.label(it) }.toSet()
        val metrics = section(page, "Success metrics", PAGE)
        val named = Regex("""`([a-z]+(?:-[a-z]+)*)`""").findAll(metrics).map { it.groupValues[1] }.toSet()
        for (n in listOf("pending-review", "stale", "orphan")) {
            assertTrue(n in named, "$PAGE Success metrics must name the `$n` lint check")
            assertTrue(n in labels, "`$n` is not a VaultLint check")
        }
    }

    @Test
    fun `every config key the page names exists`() {
        val source = read("engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodConfig.kt")
        for (key in listOf("requireReview", "writePaths", "tools", "expiresAt")) {
            assertTrue("`$key`" in page || "\"$key\"" in page, "$PAGE must name the config key $key")
            assertTrue(Regex("""val\s+$key\b""").containsMatchIn(source), "SvodConfig.kt has no `val $key`")
        }
    }

    @Test
    fun `the page is honest about acceptance rate`() {
        val metrics = section(page, "Success metrics", PAGE).lowercase()
        assertTrue("acceptance rate" in metrics, "Success metrics must name the acceptance rate")
        assertTrue("memory review" in metrics, "Success metrics must say the acceptance rate is counted in Memory review")
        assertTrue("no command" in metrics || "not reported" in metrics, "Success metrics must say no command reports the acceptance rate")
    }

    @Test
    fun `every relative link resolves and the page links its neighbours`() {
        val targets = LINK.findAll(page).map { it.groupValues[1] }.toList()
        val broken = targets
            .filter { !it.startsWith("http") && !it.startsWith("mailto:") }
            .filter { target ->
                val file = if (target.startsWith("#")) pagePath else docsDir.resolve(target.substringBefore('#')).normalize()
                val anchor = target.substringAfter('#', "")
                !Files.exists(file) || (anchor.isNotEmpty() && anchor !in anchorsOf(Files.readString(file)))
            }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        for (n in listOf("evaluate-svod.md", "memory-hygiene.md", "vault-ci.md", "layered-memory.md", "quickstart-reviewed-memory.md", "connect-clients.md", "offboarding-agents.md", "sizing.md", "cost-of-ownership.md", "security-overview.md")) {
            assertTrue(targets.any { it.startsWith(n) }, "$PAGE must link $n")
        }
    }

    @Test
    fun `the page is linked from README, llms txt, the docs map and evaluate-svod`() {
        assertTrue("](docs/adoption-playbook.md)" in read("README.md"), "README must link the adoption playbook")
        assertTrue("](docs/adoption-playbook.md)" in section(read("llms.txt"), "Docs", "llms.txt"),
            "llms.txt ## Docs must link the adoption playbook")
        assertTrue("](adoption-playbook.md)" in read("docs/README.md"), "docs/README.md must link the adoption playbook")
        assertTrue("](adoption-playbook.md)" in section(read("docs/evaluate-svod.md"), "Next steps", "evaluate-svod.md"),
            "evaluate-svod.md ## Next steps must link the adoption playbook")
    }
}
