package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/README.md (the docs map) honest: sections, one subsection per role with links, its own relative links
 * and anchors, glossary terms against the code, and the entry links. Covers only this page.
 */
class DocsMapDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    /** The [heading] section up to the next '## ' or, unless [whole], the next '### ' heading. */
    private fun section(text: String, heading: String, name: String, level: String = "## ", whole: Boolean = false): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith(level) && it.removePrefix(level).trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '$level$heading' section")
        val end = (start + 1 until lines.size).firstOrNull {
            lines[it].startsWith("## ") || (!whole && lines[it].startsWith("### "))
        } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** Whole '## ' section of the page, including its '### ' subsections. */
    private fun wholeSection(text: String, heading: String): String = section(text, heading, PAGE, whole = true)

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
        const val PAGE = "docs/README.md"
        const val LINK_FROM_ROOT = "](docs/README.md)"

        val ROLES = listOf("Buyer", "Evaluator", "Operator", "Agent author", "Security reviewer")
        val TERMS = listOf(
            "vault", "grant", "review queue", "supersede", "revoke", "agent token", "writePaths", "requireReview",
            "layered memory", "audit trail", "context pack",
        )
        val CODE_IDENTIFIERS = listOf("requireReview", "writePaths", "superseded_by", "context_pack")
        /** Internal working notes the topic list deliberately leaves out. */
        val INTERNAL_PREFIXES = listOf("architecture-", "design-", "requirements-", "test-plan-", "audit-fence-")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        listOf("Start here by role", "Glossary", "All docs by topic").forEach { s ->
            assertTrue(headings.any { it.startsWith(s) }, "$PAGE is missing '## $s'")
        }
    }

    @Test
    fun `every role has a section with links`() {
        val roles = wholeSection(page, "Start here by role")
        ROLES.forEach { role ->
            val sub = section(roles, role, "$PAGE role section", "### ")
            val links = LINK.findAll(sub).map { it.groupValues[1] }.filter(::isRelative).toList()
            assertTrue(links.size >= 2, "$PAGE '### $role' needs at least two relative links, has ${links.size}")
        }
        assertTrue(
            LINK.findAll(section(roles, "Agent author", PAGE, "### ")).any { it.groupValues[1].startsWith("../README.md#the-agent-interface") },
            "Agent author must link the README agent interface anchor",
        )
        // The Debian guide predates any install and is superseded by the runbook; no role should start there.
        assertTrue("](deploy-central-engine-debian.md)" !in roles, "$PAGE role paths must point at the runbook, not the superseded Debian guide")
    }

    @Test
    fun `the topic list links every user-facing docs page`() {
        val topics = wholeSection(page, "All docs by topic")
        val pages = Files.list(docsDir).use { s ->
            s.map { it.fileName.toString() }
                .filter { it.endsWith(".md") && it != "README.md" && INTERNAL_PREFIXES.none { p -> it.startsWith(p) } }
                .sorted().toList()
        }
        assertTrue("compare-zep.md" in pages && "migrate-from-zep.md" in pages, "docs/ listing looks wrong: $pages")
        val missing = pages.filter { "]($it)" !in topics }
        assertTrue(missing.isEmpty(), "$PAGE '## All docs by topic' does not link: $missing")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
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
    }

    @Test
    fun `the glossary defines the core terms and they match the code`() {
        val glossary = wholeSection(page, "Glossary")
        TERMS.forEach { t ->
            assertTrue(Regex("""\*\*`?${Regex.escape(t)}`?\*\*""").containsMatchIn(glossary), "$PAGE Glossary needs a bold entry for '$t'")
        }
        val mainDir = repoRoot.resolve("engine/src/main/kotlin")
        CODE_IDENTIFIERS.forEach { id -> assertTrue("`$id`" in glossary, "$PAGE Glossary must name `$id` in backticks") }
        // One pass over the sources, each file read once, stopping as soon as every identifier is found.
        val unseen = CODE_IDENTIFIERS.toMutableSet()
        Files.walk(mainDir).use { s ->
            val files = s.filter { it.toString().endsWith(".kt") }.iterator()
            while (unseen.isNotEmpty() && files.hasNext()) {
                val text = Files.readString(files.next())
                unseen.removeAll { it in text }
            }
        }
        assertTrue(unseen.isEmpty(), "no engine source mentions $unseen; update $PAGE")
        val config = Files.readString(mainDir.resolve("dev/svod/engine/lifecycle/SvodConfig.kt"))
        assertTrue("data class VaultGrant" in config, "SvodConfig no longer has VaultGrant; update $PAGE")
        // grants/VaultGrant belong to people (UserSettings); agents get per-vault roles through their vaults list.
        val userSettings = config.substringAfter("data class UserSettings(").substringBefore(")\n")
        assertTrue("val grants: List<VaultGrant>" in userSettings, "UserSettings no longer holds grants; update $PAGE")
        assertTrue("reader` | `writer` | `maintainer" in config, "agent vault roles changed; update $PAGE")
        val grantLine = glossaryEntry(glossary, "grant")
        listOf("`users[].grants`", "`READER`", "`EDITOR`", "`vaults`", "`reader`", "`writer`", "`maintainer`").forEach {
            assertTrue(it in grantLine, "$PAGE Glossary 'grant' must mention $it")
        }
        assertTrue("an agent gets it through `grants`" !in grantLine && "agent gets through `grants`" !in grantLine,
            "$PAGE Glossary 'grant' must not say agents get access through `grants`")
        // In the code "revoke" is mainly a memory status: a declined review becomes status revoked and is withheld from recall.
        val review = Files.readString(mainDir.resolve("dev/svod/engine/memory/MemoryReview.kt"))
        assertTrue("DECLINE(\"decline\", \"revoked\")" in review, "decline no longer maps to revoked; update $PAGE")
        val search = Files.readString(mainDir.resolve("dev/svod/engine/index/SearchModels.kt"))
        assertTrue("WITHHELD_REVOKED = \"revoked\"" in search, "revoked memories are no longer withheld; update $PAGE")
        val revokeLine = glossaryEntry(glossary, "revoke")
        listOf("`status: revoked`", "](memory-hygiene.md)", "](offboarding-agents.md)").forEach {
            assertTrue(it in revokeLine, "$PAGE Glossary 'revoke' must mention $it")
        }
    }

    @Test
    fun `each glossary code term links a page that mentions it`() {
        val glossary = wholeSection(page, "Glossary")
        val terms = mapOf("grant" to "grants", "writePaths" to "writePaths", "requireReview" to "requireReview",
            "supersede" to "superseded_by", "context pack" to "context_pack")
        terms.forEach { (term, id) ->
            val entry = glossaryEntry(glossary, term)
            val links = LINK.findAll(entry).map { it.groupValues[1].substringBefore('#') }.filter(::isRelative).toList()
            assertTrue(links.isNotEmpty(), "$PAGE Glossary '$term' must link a page")
            links.forEach { target ->
                val file = docsDir.resolve(target).normalize()
                assertTrue(Files.isRegularFile(file), "$PAGE Glossary '$term' links $target, which is not a file")
                assertTrue(id in Files.readString(file),
                    "$PAGE Glossary '$term' links $target, which never mentions '$id'")
            }
        }
    }

    private fun glossaryEntry(glossary: String, term: String): String {
        return glossary.lines().firstOrNull { Regex("""^- \*\*`?${Regex.escape(term)}`?\*\*""").containsMatchIn(it) }
            ?: throw AssertionError("$PAGE Glossary has no entry for '$term'")
    }

    @Test
    fun `the page is linked from README and llms txt`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in section(readme, "Layout", "README"), "README '## Layout' must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
    }
}
