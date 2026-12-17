package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/migrate-from-mem0.md honest: its sections exist, every `svod-engine` subcommand and
 * MCP tool it names is real, it documents --review and the review queue, every frontmatter key it lists is
 * written by Mem0Import, its size, title and batch limits match Mem0Import, it names no import format the engine lacks, its relative links resolve, it is linked
 * from README, llms.txt, the decision guide and the Mem0 comparison, and any tool count matches tools/list.
 */
class MigrateFromMem0DocsConsistencyTest {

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
        const val PAGE = "docs/migrate-from-mem0.md"
        const val LINK_FROM_ROOT = "](docs/migrate-from-mem0.md)"
        const val LINK_FROM_DOCS = "](migrate-from-mem0.md)"

        val SECTIONS = listOf(
            "Why move", "What both", "Where Svod differs", "Where Mem0 is ahead",
            "Getting your memories out", "Importing into Svod", "What carries over",
            "What does not carry over", "Checking the import", "Cutting over", "Sources and date",
        )

        /** Every frontmatter key the page must list. */
        val KEYS = listOf(
            "source", "mem0_id", "created", "updated", "mem0_user_id", "mem0_agent_id", "mem0_app_id",
            "mem0_run_id", "tags", "mem0_metadata",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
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
        assertTrue("import-mem0" in words, "$PAGE must name svod-engine import-mem0")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `the page documents --review and the review queue`() {
        for (needle in listOf("--review", "status: provisional", "/api/v1/memory/review")) {
            assertTrue(needle in page, "$PAGE must mention `$needle`")
        }
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        assertTrue("\n  /api/v1/memory/review:" in spec, "contract/openapi.yaml must define /api/v1/memory/review")
    }

    @Test
    fun `every frontmatter key the page lists is written by Mem0Import`() {
        val source = Files.readString(
            repoRoot.resolve("engine/src/main/kotlin/dev/svod/engine/migrate/Mem0Import.kt"),
        )
        val listed = INLINE_CODE.findAll(page).map { it.groupValues[1] }.toSet()
        val missingOnPage = KEYS.filter { it !in listed }
        assertTrue(missingOnPage.isEmpty(), "$PAGE must list these frontmatter keys in backticks: $missingOnPage")
        val unwritten = KEYS.filter { key ->
            val literal = "\"" + key + "\"" in source
            // mem0_user_id and friends are built as "mem0_" + k from the list of Mem0 field names.
            val derived = key.startsWith("mem0_") && "\"" + key.removePrefix("mem0_") + "\"" in source
            !literal && !derived
        }
        assertTrue(unwritten.isEmpty(), "$PAGE lists keys that Mem0Import does not write: $unwritten")
    }

    @Test
    fun `the limits and commit message on the page match Mem0Import`() {
        val source = Files.readString(
            repoRoot.resolve("engine/src/main/kotlin/dev/svod/engine/migrate/Mem0Import.kt"),
        )
        val facts = listOf(
            "64 MiB" to "MAX_BYTES = 64L * 1024 * 1024",
            "80 characters" to "take(80)",
            "up to 512 memories" to "CHUNK = 512",
            "import: mem0, N memories" to "\"import: mem0, ",
        )
        // Prose wraps across lines, so compare against the page with whitespace runs collapsed.
        val flat = page.replace(Regex("""\s+"""), " ")
        val wrong = facts.filter { (onPage, inSource) -> onPage !in flat || inSource !in source }
        assertTrue(wrong.isEmpty(), "$PAGE and Mem0Import disagree on: ${wrong.map { it.first }}")
    }

    @Test
    fun `every MCP tool the page names is advertised`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
    }

    @Test
    fun `the page names no import format the engine lacks`() {
        val formats = importFormats()
        assertTrue("mem0" in formats, "ImportRequest.format enum not read correctly: $formats")
        val used = Regex(""""format"\s*:\s*"([^"]+)"""").findAll(page).map { it.groupValues[1] }.toSet()
        assertTrue("mem0" in used, "$PAGE must show \"format\": \"mem0\"")
        val unknown = used - formats
        assertTrue(unknown.isEmpty(), "$PAGE names import formats the App API does not accept: $unknown")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        assertTrue("compare-mem0.md#importing-an-existing-mem0-export" in targets, "$PAGE must link the Mem0 comparison's import section")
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
    fun `the page is linked from README, llms txt, the decision guide and the Mem0 comparison`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "How it compares", "README"), "README '## How it compares' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Comparisons", "llms.txt"), "llms.txt '## Comparisons' must link $LINK_FROM_ROOT")
        val guide = Files.readString(docsDir.resolve("choose-memory-tool.md"))
        assertTrue(LINK_FROM_DOCS in section(guide, "Find your situation", "docs/choose-memory-tool.md"), "the decision guide's situations must link $LINK_FROM_DOCS")
        assertTrue(LINK_FROM_DOCS in section(guide, "All comparison pages", "docs/choose-memory-tool.md"), "the decision guide's 'All comparison pages' must link $LINK_FROM_DOCS")
        val compare = Files.readString(docsDir.resolve("compare-mem0.md"))
        assertTrue(LINK_FROM_DOCS in compare, "docs/compare-mem0.md must link $LINK_FROM_DOCS")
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
}
