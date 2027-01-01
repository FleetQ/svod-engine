package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/memory-hygiene.md honest: its sections exist, its lint table matches VaultLint, every `svod-engine`
 * subcommand and lint flag it names is real, every App API path is in the contract, its links resolve, and README
 * and llms.txt link to it.
 */
class MemoryHygieneDocsConsistencyTest {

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
        const val PAGE = "docs/memory-hygiene.md"
        val SECTIONS = listOf("Note lifecycle", "Lint findings", "Weekly routine", "Automate", "What lint does not do")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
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
    fun `the lint table names every check and its fix`() {
        val rows = section(page, "Lint findings", PAGE).lines().filter { it.startsWith("|") }
            .mapNotNull { row ->
                val cells = row.trim().trim('|').split('|').map { it.trim() }
                val name = Regex("""^`([a-z-]+)`$""").matchEntire(cells.first())?.groupValues?.get(1)
                name?.let { it to row }
            }.toMap()
        val labels = VaultLint.Kind.entries.associateBy { VaultLint.label(it) }
        val invented = rows.keys.filter { it !in labels }
        assertTrue(invented.isEmpty(), "$PAGE names lint checks that do not exist: $invented")
        assertEquals(labels.keys, rows.keys, "$PAGE must have one table row per lint check")
        for ((name, row) in rows) {
            val kind = labels.getValue(name)
            assertTrue("| ${VaultLint.level(kind)} |" in row, "row '$name' must carry level ${VaultLint.level(kind)}")
            assertTrue(VaultLint.fix(kind) in row, "row '$name' must carry the fix '${VaultLint.fix(kind)}'")
        }
    }

    @Test
    fun `every svod-engine subcommand the page names exists`() {
        val words = SUBCOMMAND.findAll(page).map { it.groupValues[1] }.distinct().toList()
        assertTrue("lint" in words && "audit-verify" in words, "$PAGE must name svod-engine lint and audit-verify")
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
    fun `every lint flag the page uses is real`() {
        // The lint usage line in the CLI help is the source of truth, so a renamed or dropped flag fails here.
        val usageLine = usageText().lines().firstOrNull { "svod-engine lint " in it }
        assertTrue(usageLine != null, "the CLI help has no svod-engine lint line")
        val lintFlags = FLAG.findAll(usageLine).map { it.value }.toSet()
        val commandFlags = page.lines().filter { "svod-engine lint" in it }
            .flatMap { FLAG.findAll(it.substringAfter("svod-engine lint")).map { m -> m.value }.toList() }
        assertTrue(commandFlags.isNotEmpty(), "$PAGE uses no svod-engine lint flag")
        // Flags named in prose or the lint table (`--stale-days`, ...) are lint flags too.
        val prose = Regex("""`(--[a-z][a-z-]*)`""").findAll(page).map { it.groupValues[1] }
        val bad = (commandFlags + prose).toSet() - lintFlags
        assertTrue(bad.isEmpty(), "$PAGE uses lint flags that do not exist: $bad")
    }

    @Test
    fun `every App API path the page names is in the contract`() {
        val spec = read("contract/openapi.yaml")
        val paths = Regex("""/api/v1/[a-z0-9/_-]*[a-z0-9_-]""").findAll(page).map { it.value }.toSet()
        assertTrue("/api/v1/lint" in paths && "/api/v1/memory/review" in paths, "$PAGE must name /api/v1/lint and /api/v1/memory/review")
        val unknown = paths.filter { "\n  $it:" !in spec }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths that contract/openapi.yaml lacks: $unknown")
    }

    @Test
    fun `the page states the engine-stopped and secret caveats`() {
        val lower = page.lowercase()
        assertTrue("engine stopped" in lower, "$PAGE must say CLI lint runs with the engine stopped")
        // GET /api/v1/lint runs VaultLint without scanSecrets, codeRoot or orphans.
        assertTrue(page.lines().any { line ->
            listOf("`secret`", "`missing-code-ref`", "`changed-code-ref`", "`orphan`", "`unapproved`", "`unrecalled`").all { it in line } &&
                "CLI-only" in line && "GET /api/v1/lint" in line
        }, "$PAGE must say the `secret`, `missing-code-ref`, `changed-code-ref`, `orphan`, `unapproved` and `unrecalled` checks are CLI-only and not in GET /api/v1/lint")
    }

    @Test
    fun `the page states what unrecalled covers and when it is skipped`() {
        val text = section(page, "Lint findings", PAGE)
        assertTrue("covers `context_pack` deliveries only" in text, "$PAGE must say unrecalled covers context_pack only")
        for (condition in listOf("`memory.recallTrail` is off", "no audit log", "chain is broken", "no delivery is recorded", "less than DAYS")) {
            assertTrue(condition in text, "$PAGE must name the skip condition '$condition'")
        }
    }

    @Test
    fun `every relative link on the page resolves and it links its neighbours`() {
        val targets = LINK.findAll(page).map { it.groupValues[1] }.toList()
        val broken = targets
            .filter { !it.startsWith("http") && !it.startsWith("mailto:") }
            .filter { target ->
                val file = if (target.startsWith("#")) pagePath else docsDir.resolve(target.substringBefore('#')).normalize()
                val anchor = target.substringAfter('#', "")
                !Files.exists(file) || (anchor.isNotEmpty() && anchor !in anchorsOf(Files.readString(file)))
            }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        for (n in listOf("evaluate-svod.md", "vault-ci.md", "layered-memory.md", "quickstart-reviewed-memory.md")) {
            assertTrue(targets.any { it.startsWith(n) }, "$PAGE must link $n")
        }
    }

    @Test
    fun `the review digest is documented with its flags and as working beside a running engine`() {
        val digest = section(page, "Review digest", PAGE)
        assertTrue("svod-engine review-digest" in digest, "$PAGE must quote svod-engine review-digest")
        assertTrue("--since" in digest && "--json" in digest, "the review digest section must name --since and --json")
        val lower = digest.lowercase()
        assertTrue("works with the engine running" in lower, "the review digest section must say it works with the engine running")
        assertTrue("runs with the engine stopped" !in lower, "the review digest section must not say it needs the engine stopped")
        val runbook = section(read("docs/runbook-central-instance.md"), "7a", "docs/runbook-central-instance.md")
        assertTrue("review-digest" in runbook, "runbook section 7a must name review-digest")
        assertTrue("memory-hygiene.md#review-digest" in runbook, "runbook section 7a must link memory-hygiene.md#review-digest")
        assertTrue("clone" !in runbook && "holds the vault lock" !in runbook,
            "runbook section 7a must no longer send readers to a clone because of the vault lock")
        assertTrue("review-digest" in anchorsOf(page), "the page must have a #review-digest anchor")
    }

    @Test
    fun `the review digest reminder flags and cron lines are documented`() {
        val digest = section(page, "Review digest", PAGE)
        val commands = Regex("""svod-engine review-digest [^`\n]*""").findAll(digest).map { it.value }.toList()
        for (flag in listOf("--links", "--url", "--format chat", "--quiet-if-empty")) {
            assertTrue(commands.any { flag in it }, "the review digest section must name $flag in a full review-digest command")
        }
        val cron = digest.lines().filter { it.startsWith("0 ") && "svod-engine review-digest " in it }
        assertTrue(cron.any { "--format chat" in it && "curl " in it }, "a chat cron line is needed: $cron")
        assertTrue(cron.any { "| mail " in it }, "a mail cron line is needed: $cron")
        for (line in cron) {
            assertTrue("--quiet-if-empty" in line && "[ -n \"\$msg\" ] && " in line, "must send only non-empty output: $line")
            assertTrue("%" !in line, "an unescaped % is special in crontab: $line")
            assertTrue("&& echo " !in line, "the echo built into sh may interpret backslashes: $line")
        }
    }

    @Test
    fun `review stats are documented with their flags and limits`() {
        val stats = section(page, "Review stats", PAGE)
        assertTrue("svod-engine review-stats" in stats, "$PAGE must quote svod-engine review-stats")
        for (flag in listOf("--since", "--vault", "--json")) assertTrue(flag in stats, "the review stats section must name $flag")
        val lower = stats.lowercase()
        assertTrue("works with the engine running" in lower, "the review stats section must say it works with the engine running")
        assertTrue("latest decision" in lower, "the review stats section must name the latest decision limit")
        assertTrue("revoked by hand" in lower, "the review stats section must name the revoked by hand limit")
    }

    @Test
    fun `the page is linked from README and llms txt`() {
        assertTrue("](docs/memory-hygiene.md)" in read("README.md"), "README must link the memory hygiene page")
        assertTrue("](docs/memory-hygiene.md)" in section(read("llms.txt"), "Docs", "llms.txt"),
            "llms.txt ## Docs must link the memory hygiene page")
    }
}
