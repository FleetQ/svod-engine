package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/erasure-guide.md honest: its sections exist, every `svod-engine` subcommand it names is real, every
 * App API path is in the contract, its relative links resolve, and the other docs link to it.
 */
class ErasureGuideDocsConsistencyTest {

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
        const val PAGE = "docs/erasure-guide.md"
        val SECTIONS = listOf(
            "Before you start", "Find the data", "Delete and purge", "Rewrite git history",
            "Rebuild the index", "Check the result", "What Svod does not do",
        )
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `the page names its key commands and files`() {
        // Commit messages name note paths, and .svod/graph, the memory inbox and external sources keep or bring back note text.
        for (needle in listOf(
            "git filter-repo", "refs/svod/backup/", ".svod/index", ".svod/audit/audit.log", ".trash/", "refs/svod/sync/",
            "svod-engine doctor", "svod-engine audit-verify", "--replace-message", "--grep", ".svod/graph",
            ".svod/recall-proposals.json", ".svod/audit/archive/", "/api/v1/sources",
        )) {
            assertTrue(needle in page, "$PAGE must mention $needle")
        }
        assertTrue("hash chain" in section(page, "What Svod does not do", PAGE).lowercase(), "'What Svod does not do' must mention the hash chain")
        // SyncEngine.mirror() also pushes a browsable main to the sync remote when syncBranch is unset.
        assertTrue("‹sync-remote› ‹branch›:refs/heads/main" in page, "$PAGE must force-push the sync remote's main mirror")
        // VaultLint runs only the secret rules, so the guide must not send readers to lint to find a person's data.
        assertTrue("`svod-engine lint` does not help" in section(page, "Find the data", PAGE), "$PAGE must say lint does not find personal data")
    }

    @Test
    fun `every svod-engine subcommand the page names exists`() {
        val words = SUBCOMMAND.findAll(page).map { it.groupValues[1] }.distinct().toList()
        assertTrue(words.isNotEmpty(), "$PAGE names no svod-engine subcommand")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `every App API path the page names is in the contract`() {
        val spec = read("contract/openapi.yaml")
        val paths = Regex("""/api/v1/[a-z0-9/_-]*[a-z0-9_-]""").findAll(page).map { it.value }.toSet()
        assertTrue("/api/v1/trash" in paths && "/api/v1/file" in paths, "$PAGE must name /api/v1/trash and /api/v1/file")
        val unknown = paths.filter { "\n  $it:" !in spec }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths that contract/openapi.yaml lacks: $unknown")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val broken = LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("mailto:") }
            .filter { target ->
                val file = if (target.startsWith("#")) pagePath else docsDir.resolve(target.substringBefore('#')).normalize()
                val anchor = target.substringAfter('#', "")
                !Files.exists(file) || (anchor.isNotEmpty() && anchor !in anchorsOf(Files.readString(file)))
            }.toList()
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page is linked from README, llms txt, FAQ, questionnaire and security overview`() {
        assertTrue("](docs/erasure-guide.md)" in read("README.md"), "README must link the erasure guide")
        assertTrue("](docs/erasure-guide.md)" in read("llms.txt"), "llms.txt must link the erasure guide")
        for (f in listOf("faq.md", "security-questionnaire.md", "security-overview.md", "compliance-controls.md")) {
            assertTrue("](erasure-guide.md" in Files.readString(docsDir.resolve(f)), "docs/$f must link the erasure guide")
        }
    }
}
