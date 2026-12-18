package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/compare-small-git-memory.md honest: it is linked from README, the decision guide, llms.txt and the buyer
 * overview; every Svod tool and CLI subcommand it names exists; its tool count matches tools/list; it lists Svod's
 * known gaps; and every competitor fact is marked ⚠️ with a date on or after its research note's date, or says
 * 'not verified'.
 */
class CompareSmallGitMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    private fun sectionLines(heading: String, text: String = page, name: String = PAGE): IntRange {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return start until end
    }

    private fun section(heading: String, text: String = page, name: String = PAGE): String =
        text.lines().slice(sectionLines(heading, text, name)).joinToString("\n")

    private fun bullets(heading: String): List<String> {
        val bullets = mutableListOf<StringBuilder>()
        section(heading).lines().drop(1).forEach { line ->
            when {
                line.startsWith("- ") -> bullets += StringBuilder(line)
                line.startsWith("  ") && bullets.isNotEmpty() -> bullets.last().append(' ').append(line.trim())
            }
        }
        return bullets.map { it.toString() }
    }

    /** True when [text] is marked ⚠️ with a YYYY-MM-DD date of [since] or later, or says 'not verified'. */
    private fun marked(text: String, since: String = RESEARCH_DATE): Boolean {
        if ("not verified" in text.lowercase()) return true
        if ("⚠️" !in text) return false
        return DATE.findAll(text).any { it.value >= since }
    }

    /** The newest research date of the competitors [text] names, so a bullet naming Krimto needs the Krimto note's date. */
    private fun sinceFor(text: String): String =
        RESEARCHED.filterKeys { it.substringAfter('/') in text }.values.maxOrNull() ?: RESEARCH_DATE

    private companion object {
        const val PAGE = "docs/compare-small-git-memory.md"

        const val RESEARCH_DATE = "2026-12-15"

        const val NEW_RESEARCH_DATE = "2026-12-17"

        const val TITLE = "Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext"

        /** Each competitor, in table-column order, with the date of the research note its facts come from. */
        val RESEARCHED = linkedMapOf(
            "saga" to RESEARCH_DATE, "memgit" to RESEARCH_DATE, "DiffMem" to RESEARCH_DATE, "zircote/mnemonic" to RESEARCH_DATE,
            "Krimto" to NEW_RESEARCH_DATE, "OpenContext" to NEW_RESEARCH_DATE,
        )

        val NAMES = RESEARCHED.keys.toList()

        val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

        val SECTIONS = listOf(
            "What they share",
            "Decision points side by side",
            "Layered memory",
            "When to pick them",
            "When to pick Svod",
            "Where Svod has gaps",
            "Sources and date",
        )

        val ROWS = listOf("Store of record", "Licence", "Last commit", "Stars", "History", "Human approval", "Verifiable audit log", "Access control", "Memory layers")

        val NAMED_TOOLS = listOf("history", "get_revision")

        val GAPS = listOf(
            "SSO", "SCIM", "expiry", "outside anchor", "cut lines off the end", "rotation or retention",
            "encryption at rest", "Purge does not rewrite git history", "secret scan has exceptions", "SOC 2", "HIPAA",
            "hash-less lines at the start",
        )

        val URL = Regex("""https?://""")

        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(
            page.lines().first().trim() == "# $TITLE",
            "$PAGE must start with '# $TITLE'",
        )
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `the introduction is marked, dated and separates the two mnemonic projects`() {
        val intro = page.lines().drop(1).takeWhile { !it.startsWith("## ") }.joinToString(" ")
        NAMES.forEach {
            assertTrue(it in intro, "$PAGE introduction must name $it")
        }
        assertTrue(NEW_RESEARCH_DATE in intro, "$PAGE introduction must name the research date $NEW_RESEARCH_DATE")
        assertTrue(
            "⚠️" in intro && DATE.findAll(intro).any { it.value >= RESEARCH_DATE },
            "$PAGE introduction's facts must be marked ⚠️ with a date of $RESEARCH_DATE or later",
        )
        assertTrue(RESEARCH_DATE in intro, "$PAGE introduction must name the research date $RESEARCH_DATE")
        assertTrue("not reported" in intro, "$PAGE introduction must say 'not reported' instead of claiming a lack")
        assertTrue("danielmarbach" in intro, "$PAGE introduction must say zircote/mnemonic is not the danielmarbach mnemonic")
        assertTrue("compare-git-first-servers.md" in intro, "$PAGE introduction must link compare-git-first-servers.md")
    }

    @Test
    fun `the page is linked from README, the decision guide and llms txt`() {
        assertTrue(
            "[$TITLE](docs/compare-small-git-memory.md)" in section("How it compares", read("README.md"), "README.md"),
            "README '## How it compares' has no link to $PAGE with the text '$TITLE'",
        )
        val guide = read("docs/choose-memory-tool.md")
        assertTrue(
            "[$TITLE](compare-small-git-memory.md)" in section("You self-host and need an audit trail", guide.replace("### ", "## "), "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '### You self-host and need an audit trail' does not link $PAGE with the text '$TITLE'",
        )
        assertTrue(
            "[$TITLE](compare-small-git-memory.md)" in section("All comparison pages", guide, "docs/choose-memory-tool.md"),
            "docs/choose-memory-tool.md '## All comparison pages' does not link $PAGE with the text '$TITLE'",
        )
        assertTrue(
            "[$TITLE](docs/compare-small-git-memory.md)" in section("Comparisons", read("llms.txt"), "llms.txt"),
            "llms.txt '## Comparisons' has no link to $PAGE with the text '$TITLE'",
        )
        assertTrue(
            "[$TITLE](compare-small-git-memory.md)" in read("docs/overview-for-buyers.md"),
            "docs/overview-for-buyers.md has no link to $PAGE with the text '$TITLE'",
        )
    }

    @Test
    fun `every competitor cell in the decision table is marked or not verified`() {
        val lines = section("Decision points side by side").lines()
        val header = "| | Svod | ${NAMES.joinToString(" | ")} |"
        assertTrue(lines.any { it.trim() == header }, "$PAGE table header must be '$header'")
        val rows = lines.filter { it.startsWith("| **") }
        val missing = ROWS.filter { label -> rows.none { it.startsWith("| **$label**") } }
        assertTrue(missing.isEmpty(), "$PAGE decision table is missing rows: $missing")
        val dates = RESEARCHED.values.toList()
        val bad = rows.filter { row ->
            val cells = row.trim().removePrefix("|").removeSuffix("|").split('|')
            cells.size != 2 + dates.size || dates.withIndex().any { (i, since) -> !marked(cells[2 + i], since) }
        }
        assertTrue(bad.isEmpty(), "$PAGE competitor cells must be ⚠️ dated on or after their research note's date, or 'not verified': $bad")
    }

    @Test
    fun `the pick sections are marked and Svod's side names its strengths`() {
        val them = bullets("When to pick them")
        assertTrue(them.isNotEmpty(), "$PAGE '## When to pick them' needs '- ' bullets")
        assertTrue(them.any { "⚠️" in it }, "$PAGE '## When to pick them' needs at least one ⚠️ dated bullet")
        val bad = them.filter { !marked(it, sinceFor(it)) }
        assertTrue(bad.isEmpty(), "$PAGE bullets in 'When to pick them' must be marked: $bad")
        val svod = section("When to pick Svod")
        listOf("review", "audit", "undo-agent", "several agents").forEach {
            assertTrue(it in svod, "$PAGE '## When to pick Svod' must mention '$it'")
        }
    }

    @Test
    fun `competitor mentions in What they share are marked`() {
        val items = bullets("What they share")
        assertTrue(items.isNotEmpty(), "$PAGE '## What they share' has no bullets")
        val bad = items.filter { NAMES.any { n -> n.substringAfter('/') in it } && !marked(it, sinceFor(it)) }
        assertTrue(bad.isEmpty(), "$PAGE competitor facts in 'What they share' must be marked: $bad")
    }

    @Test
    fun `the layered memory section labels Krimto's claim and points to Svod's grants`() {
        val items = bullets("Layered memory")
        val krimto = items.filter { "Krimto" in it }
        assertTrue(krimto.isNotEmpty(), "$PAGE '## Layered memory' needs a bullet about Krimto")
        assertTrue(krimto.all { marked(it, sinceFor(it)) }, "$PAGE Krimto bullets in 'Layered memory' must be marked: $krimto")
        assertTrue(krimto.any { "not verified" in it.lowercase() }, "$PAGE Krimto's layering claim must say 'not verified'")
        val text = section("Layered memory")
        assertTrue(Files.exists(repoRoot.resolve("docs/layered-memory.md")), "docs/layered-memory.md does not exist")
        listOf("](layered-memory.md)", "adr/0011-multi-vault.md", "adr/0020-team-sharing-users-and-roles.md", "../README.md#run-one-shared-engine-for-a-team", "svod-engine doctor").forEach {
            assertTrue(it in text, "$PAGE '## Layered memory' must mention '$it'")
        }
        assertTrue(Regex("""(?i)^#+\s+run one shared engine for a team""", RegexOption.MULTILINE).containsMatchIn(read("README.md")), "README lost the team section")
    }

    @Test
    fun `the page carries no competitor repository URLs`() {
        val bad = page.lines().withIndex().filter { (_, l) -> URL.containsMatchIn(l) }.map { "line ${it.index + 1}" }
        assertTrue(bad.isEmpty(), "$PAGE says it gives no repository link, but has URLs on: $bad")
    }

    @Test
    fun `the Svod licence claim matches the repository`() {
        assertTrue("Apache-2.0" in page, "$PAGE must state Svod's Apache-2.0 licence")
        assertTrue("Apache License" in read("LICENSE"), "LICENSE is no longer Apache")
    }

    @Test
    fun `every Svod tool and CLI command the page names exists`() {
        val missingOnPage = NAMED_TOOLS.filter { "`$it`" !in page }
        assertTrue(missingOnPage.isEmpty(), "$PAGE does not name these tools: $missingOnPage")
        val unknown = NAMED_TOOLS.filter { it !in ADVERTISED_TOOLS }
        assertTrue(unknown.isEmpty(), "$PAGE names tools missing from tools/list: $unknown")

        val commands = Regex("""`svod-engine ([a-z][a-z-]*)""").findAll(page).map { it.groupValues[1] }.toList()
        assertTrue("audit-verify" in commands, "$PAGE must name `svod-engine audit-verify`")
        assertTrue("undo-agent" in commands, "$PAGE must name `svod-engine undo-agent`")
        val badCommands = commands.filter { cmd ->
            when (parseCommand(arrayOf(cmd))) {
                is Command.Run, is Command.Unknown, Command.Help, Command.Version -> true
                else -> false
            }
        }
        assertTrue(badCommands.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $badCommands")
    }

    @Test
    fun `every tool count on the page equals the advertised tool list`() {
        val count = ADVERTISED_TOOLS.size
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(matches.isNotEmpty(), "$PAGE states no MCP tool count")
        val wrong = matches.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `the gaps section names Svod's known gaps`() {
        val gaps = section("Where Svod has gaps")
        val missing = GAPS.filter { it !in gaps }
        assertTrue(missing.isEmpty(), "$PAGE '## Where Svod has gaps' does not mention: $missing")
        assertTrue("security-overview.md#known-gaps" in gaps, "$PAGE '## Where Svod has gaps' must link security-overview.md#known-gaps")
    }

    @Test
    fun `sources are linked and dated`() {
        val sources = section("Sources and date")
        assertTrue(RESEARCH_DATE in sources, "$PAGE '## Sources and date' must give the research date $RESEARCH_DATE")
        assertTrue(NEW_RESEARCH_DATE in sources, "$PAGE '## Sources and date' must give the research date $NEW_RESEARCH_DATE")
        assertTrue("adr/0011-" in sources, "$PAGE '## Sources and date' must link ADR-0011")
        assertTrue("adr/0018-" in sources, "$PAGE '## Sources and date' must link ADR-0018")
        assertTrue("adr/0020-" in sources, "$PAGE '## Sources and date' must link ADR-0020")
        assertTrue("LICENSE" in sources, "$PAGE '## Sources and date' must link the LICENSE")
        assertTrue("migrate-from-markdown-memory.md" in sources, "$PAGE '## Sources and date' must link the migration guide")
        assertTrue(page.trimEnd().endsWith("Corrections are welcome."), "$PAGE must end with 'Corrections are welcome.'")
    }
}
