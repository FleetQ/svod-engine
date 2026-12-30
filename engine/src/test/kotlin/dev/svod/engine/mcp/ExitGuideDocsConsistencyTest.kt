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
 * Keeps docs/exit-guide.md honest: sections exist, every `svod-engine` subcommand it names is real and in the CLI
 * help, the audit log location and review history claims match the code, it claims no export feature, links
 * resolve, and the entry pages link to it.
 */
class ExitGuideDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(path: String): String = Files.readString(repoRoot.resolve(path))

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
        const val PAGE = "docs/exit-guide.md"
        const val LINK_FROM_ROOT = "](docs/exit-guide.md)"
        const val LINK_FROM_DOCS = "](exit-guide.md)"

        val SECTIONS = listOf(
            "What you take with you", "Before you leave", "Copy the vault", "Copy the audit log",
            "Open it in another tool", "What does not come with you",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
        val EXPORT_COMMAND = Regex("""svod-engine\s+export(?![a-z0-9-])""")
        val EXPORT_PATH = Regex("""/api/v1/\S*export""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        val first = page.lines().first()
        assertTrue(first.startsWith("# ") && "Leaving Svod" in first, "$PAGE must start with an H1 containing 'Leaving Svod'")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { it !in headings }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every svod-engine subcommand the page names exists and is in the CLI help`() {
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("audit-verify", "evidence-pack", "export-rules").forEach {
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
    fun `the audit log location matches the code`() {
        val main = "engine/src/main/kotlin/dev/svod/engine"
        assertTrue(
            "resolve(\".svod\").resolve(\"audit\").resolve(\"audit.log\")" in read("$main/mcp/AuditLog.kt"),
            "the audit log moved; update $PAGE",
        )
        assertTrue("`.svod/audit/audit.log`" in page, "$PAGE must name `.svod/audit/audit.log`")
        assertTrue("`.svod/audit/archive/`" in page, "$PAGE must name `.svod/audit/archive/`")
        val gitignore = read("$main/core/SvodEngine.kt").substringAfter("val GITIGNORE").substringBefore("trimIndent")
        assertTrue(".svod/" in gitignore, "GITIGNORE no longer lists .svod/; update $PAGE")
        assertTrue("`.svod/` is gitignored" in page, "$PAGE must say `.svod/` is gitignored")
        assertTrue("resolve(\"audit-api.log\")" in read("$main/lifecycle/SvodNode.kt"), "the App API audit log moved; update $PAGE")
        assertTrue("`audit-api.log`" in page, "$PAGE must name `audit-api.log`")
    }

    @Test
    fun `the review history claim matches the code`() {
        val review = read("engine/src/main/kotlin/dev/svod/engine/memory/MemoryReview.kt")
        listOf("reviewed_at", "reviewed_by", "superseded_by").forEach {
            assertTrue("\"$it\"" in review, "MemoryReview.kt no longer writes $it; update $PAGE")
        }
        listOf("status", "reviewed_at", "reviewed_by", "superseded_by").forEach {
            assertTrue("`$it`" in page, "$PAGE must name `$it`")
        }
    }

    @Test
    fun `the page does not claim that all data stays on the machine`() {
        assertTrue(!page.contains("everything stays on", ignoreCase = true), "$PAGE must not claim everything stays on the machine")
        val intro = page.substringBefore("\n## ")
        listOf("default settings", "sync or backup remote", "](security-overview.md#outbound-connections)").forEach {
            assertTrue(it in intro, "the $PAGE intro must qualify where data goes: missing '$it'")
        }
    }

    @Test
    fun `the page tells readers to copy the suggestions inbox a clone leaves behind`() {
        val store = read("engine/src/main/kotlin/dev/svod/engine/memory/RecallMemory.kt")
        assertTrue("resolve(\"recall-proposals.json\")" in store, "the suggestions inbox moved; update $PAGE")
        listOf("What you take with you", "Copy the audit log", "What does not come with you").forEach {
            assertTrue("`.svod/recall-proposals.json`" in section(page, it, PAGE), "$PAGE '$it' must name `.svod/recall-proposals.json`")
        }
    }

    @Test
    fun `the page does not overclaim exports`() {
        val lines = page.lines().filter { "svod-engine evidence-pack" in it }
        assertTrue(lines.isNotEmpty() && lines.all { "no note text" in it }, "$PAGE must say evidence-pack holds no note text")
        assertTrue(lines.all { "reviews.json" in it }, "$PAGE must name reviews.json on the evidence-pack line")
        assertTrue(!EXPORT_COMMAND.containsMatchIn(page), "$PAGE names a 'svod-engine export' command that does not exist")
        assertTrue(!EXPORT_PATH.containsMatchIn(page), "$PAGE names an export API path that does not exist")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("obsidian.md", "restore-from-backup.md", "erasure-guide.md", "security-overview.md").forEach { f ->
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
    fun `the page is linked from the entry pages`() {
        assertTrue(LINK_FROM_ROOT in section(read("README.md"), "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        assertTrue(LINK_FROM_ROOT in section(read("llms.txt"), "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val map = read("docs/README.md")
        listOf("Buyer", "Security reviewer").forEach {
            assertTrue(LINK_FROM_DOCS in section(map, it, "docs/README.md", "### "), "docs/README.md '### $it' must link $LINK_FROM_DOCS")
        }
        assertTrue(LINK_FROM_DOCS in section(read("docs/overview-for-buyers.md"), "Which page do I read", "overview"), "the decision table must link $LINK_FROM_DOCS")
        assertTrue(LINK_FROM_DOCS in section(read("docs/security-questionnaire.md"), "Data location", "questionnaire"), "'## Data location' must link $LINK_FROM_DOCS")
    }
}
