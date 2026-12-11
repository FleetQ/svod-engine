package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/migrate-from-basic-memory.md honest: its sections exist, every `svod-engine` subcommand and
 * MCP tool it names is real (Basic Memory's own `bm_*` tools aside), it names no import format the engine
 * lacks, its relative links resolve, it is linked from README, llms.txt and the decision guide, and any
 * tool count matches the live tools/list.
 */
class MigrateFromBasicMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun lineOf(text: String, offset: Int): Int = text.substring(0, offset).count { it == '\n' } + 1

    /** The text of [text] from the `## <heading>` line up to the next `## ` heading. */
    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** The `- ` bullets of a [section] text (heading line dropped), each joined with its indented continuation lines. */
    private fun bulletsOf(section: String): List<String> {
        val bullets = mutableListOf<StringBuilder>()
        section.lines().drop(1).forEach { line ->
            when {
                line.startsWith("- ") -> bullets += StringBuilder(line)
                line.startsWith("  ") && bullets.isNotEmpty() -> bullets.last().append(' ').append(line.trim())
            }
        }
        return bullets.map { it.toString() }
    }

    /** The page's code: the bodies of fenced blocks plus every inline `code` span outside them. */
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

    private fun linkTargets(text: String): List<String> = LINK.findAll(text).map { it.groupValues[1].trim() }.toList()

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

    /** GitHub-style heading anchors, as in ChooseMemoryToolDocsConsistencyTest. */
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

    /** The `format` enum of ImportRequest in contract/openapi.yaml. */
    private fun importFormats(): Set<String> {
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        val start = spec.indexOf("\n    ImportRequest:")
        assertTrue(start >= 0, "contract/openapi.yaml has no ImportRequest schema")
        val end = Regex("""\n {4}\S""").find(spec, start + 1)?.range?.first ?: spec.length
        val schema = spec.substring(start, end)
        val format = schema.indexOf("\n        format:")
        assertTrue(format >= 0, "ImportRequest has no format property")
        val enum = requireNotNull(Regex("""enum:\s*\[([^\]]*)]""").find(schema, format)) { "ImportRequest.format has no enum" }
        return enum.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    private companion object {
        const val PAGE = "docs/migrate-from-basic-memory.md"
        const val LINK_FROM_ROOT = "](docs/migrate-from-basic-memory.md)"
        const val LINK_FROM_DOCS = "](migrate-from-basic-memory.md)"
        const val NO_API_FORMAT = "There is no App API import format for Basic Memory"

        val SECTIONS = listOf(
            "Why move", "What carries over", "What changes", "Before you start",
            "Importing into Svod", "After the import", "Sources and date",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")

        /** A backticked name, or a list of them joined by commas / and / or, followed by "tool(s)". */
        val TOOL_MENTION = Regex("""(`[a-z_]+`(?:\s*(?:,\s*(?:and|or)?|and|or|/)\s*`[a-z_]+`)*)\s+(?:MCP\s+)?tools?\b""")

        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        assertTrue("import-basic-memory" in words, "$PAGE must name `svod-engine import-basic-memory`")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .filterNot { it.startsWith("bm_") }
            .toSet()
        assertTrue("search" in named, "$PAGE must name the `search` MCP tool")
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
    }

    @Test
    fun `the page names no import format the engine lacks`() {
        val formats = importFormats()
        assertTrue("mem0" in formats, "ImportRequest.format enum not read correctly: $formats")
        val used = Regex(""""format"\s*:\s*"([^"]+)"""").findAll(page).map { it.groupValues[1] }.toSet()
        val unknown = used - formats
        assertTrue(unknown.isEmpty(), "$PAGE names import formats the App API does not accept: $unknown")
        if ("basic-memory" in formats) {
            // The page's "command line is the only route" claim goes stale once the App API gains the format.
            assertTrue(NO_API_FORMAT !in page, "$PAGE says '$NO_API_FORMAT' but ImportRequest.format now has basic-memory")
        } else {
            assertTrue(
                "format=basic-memory" !in page && "format: basic-memory" !in page,
                "$PAGE names a basic-memory App API format the engine lacks",
            )
        }
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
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
        val own = anchorsOf(pagePath)
        val inPage = Regex("""\]\(#([^)\s]+)\)""").findAll(page).map { it.groupValues[1] }
            .filter { it !in own }.toList()
        assertTrue(inPage.isEmpty(), "$PAGE has broken in-page anchors: $inPage")
    }

    @Test
    fun `the page is linked from README, llms txt and the decision guide`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "How it compares", "README"), "README '## How it compares' must link $LINK_FROM_ROOT")
        val featureRow = requireNotNull(readme.lines().firstOrNull { it.startsWith("| **Basic Memory import**") }) {
            "README has no '| **Basic Memory import**' feature row"
        }
        assertTrue(LINK_FROM_ROOT in featureRow, "README's Basic Memory import row must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Comparisons", "llms.txt"), "llms.txt '## Comparisons' must link $LINK_FROM_ROOT")
        val guide = Files.readString(docsDir.resolve("choose-memory-tool.md"))
        assertTrue(LINK_FROM_DOCS in section(guide, "Find your situation", "docs/choose-memory-tool.md"), "the decision guide's situations must link $LINK_FROM_DOCS")
        assertTrue(LINK_FROM_DOCS in section(guide, "All comparison pages", "docs/choose-memory-tool.md"), "the decision guide's 'All comparison pages' must link $LINK_FROM_DOCS")
    }

    @Test
    fun `any tool count on the page equals the advertised tool list`() {
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        if (matches.isEmpty()) return
        val count = ADVERTISED_TOOLS.size
        val wrong = matches.filter { it.groupValues[1].toInt() != count }
            .map { "line ${lineOf(page, it.range.first)}: '${it.value}'" }
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `Why move reports both breaking releases`() {
        val why = section(page, "Why move", PAGE)
        listOf("2026-10-29", "2026-12-06", "alias", "patch").forEach {
            assertTrue(it in why, "$PAGE '## Why move' must mention '$it'")
        }
        assertTrue("2026-12-04" !in page, "$PAGE must date Basic Memory v1.1.0 2026-12-06, not 2026-12-04")
        val breaking = bulletsOf(why).filter { "2026-12-06" in it }
        assertTrue(breaking.isNotEmpty(), "$PAGE '## Why move' must have a bullet dating v1.1.0 2026-12-06")
        breaking.forEach { bullet ->
            listOf("2026-10-29", "alias", "patch", "⚠️").forEach {
                assertTrue(it in bullet, "$PAGE '## Why move' v1.1.0 bullet must contain '$it': $bullet")
            }
        }
        val sources = section(page, "Sources and date", PAGE)
        val release = sources.lines().filter {
            it.startsWith("- ") && "https://github.com/basicmachines-co/basic-memory/releases" in it
        }
        assertTrue(release.isNotEmpty(), "$PAGE '## Sources and date' must link Basic Memory's releases page")
        listOf("2026-10-29", "2026-12-06", "2026-12-09").forEach { date ->
            assertTrue(release.any { date in it }, "$PAGE release source bullet must name $date: $release")
        }
        assertTrue("v1.1.0" in sources && "patch" in sources, "$PAGE '## Sources and date' must list v1.1.0 and patch-only auto-update as reported facts")
    }
}
