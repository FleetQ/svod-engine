package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Keeps docs/faq.md honest: its defaults are read from the code and every link and anchor must resolve. */
class FaqDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val defaults = SvodConfig(vaultPath = "x")

    private companion object {
        const val PAGE = "docs/faq.md"
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val ENCRYPTION_BASIS = Regex("""host|disk|security-overview\.md""", RegexOption.IGNORE_CASE)
        /** A sentence that says Svod or the engine itself encrypts data. */
        val ENCRYPTION_OVERCLAIM = Regex("""\b(?:svod|the engine)\s+(?:encrypts|is encrypted|provides encryption)""", RegexOption.IGNORE_CASE)
    }

    /** The text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /**
     * GitHub-style heading anchors, as in SecurityQuestionnaireDocsTest: `# ` lines inside fenced code
     * blocks are not headings, and a repeated heading gets a `-1`, `-2`, ... suffix.
     */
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

    @Test
    fun pageHasH1AndSections() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        assertTrue(page.lines().count { it.startsWith("## ") } >= 5, "$PAGE needs a '## ' section per question")
        listOf("Where is my data", "telemetry", "embeddings", "licence", "backups", "encrypted", "I leave").forEach { word ->
            assertTrue(
                page.lines().any { it.startsWith("## ") && word in it },
                "$PAGE has no '## ' question mentioning '$word'",
            )
        }
    }

    @Test
    fun linksAndAnchorsResolve() {
        val links = LINK.findAll(page).map { it.groupValues[1] }.filter { !it.startsWith("http") }.toList()
        assertTrue(links.isNotEmpty(), "$PAGE has no links")
        links.forEach { link ->
            val file = link.substringBefore('#')
            val target = if (file.isEmpty()) pagePath else pagePath.parent.resolve(file).normalize()
            assertTrue(Files.exists(target), "$PAGE links $link, which does not exist")
            if ('#' in link) {
                val anchor = link.substringAfter('#')
                assertTrue(anchor in anchorsOf(target), "$PAGE links $link, but $file has no such heading")
            }
        }
        listOf(
            "security-overview.md", "runbook-central-instance.md", "obsidian.md", "../LICENSE",
            "adr/0002-repo-split-and-license.md", "adr/0014-per-vault-backup-and-mcp-vault-selection.md",
            "adr/0015-native-image-and-cross-platform-releases.md", "adr/0021-encryption-at-rest.md",
        ).forEach { assertTrue(links.any { l -> l.substringBefore('#') == it }, "$PAGE does not link $it") }
    }

    @Test
    fun claimsMatchCode() {
        // Embeddings: the default provider is local.
        assertEquals("onnx-local", defaults.embedder.provider, "default embedder changed; update $PAGE")
        assertTrue("`onnx-local`" in section("What about embeddings"), "$PAGE must name the default `onnx-local` embedder")
        // Backups are off until a per-vault remote is configured.
        assertNull(defaults.backup, "backup is no longer off by default; update $PAGE")
        assertNull(SvodConfig.VaultSettings(id = "x", path = "x").backup, "per-vault backup is no longer off by default; update $PAGE")
        val backups = section("How do backups")
        assertTrue("off by default" in backups.lowercase(), "$PAGE backups answer must say it is off by default")
        assertTrue("`backup`" in backups, "$PAGE backups answer must name the `backup` setting")
        // Telemetry: opt-in Sentry only.
        val telemetry = section("Is there telemetry")
        assertTrue("`SENTRY_DSN`" in telemetry, "$PAGE telemetry answer must name `SENTRY_DSN`")
        val logback = Files.readString(engineDir.resolve("src/main/resources/logback.xml"))
        assertTrue("SENTRY_DSN" in logback, "logback.xml no longer reads SENTRY_DSN; update $PAGE")
        // Logs: SVOD_LOG_DIR, default ~/.svod/logs.
        val data = section("Where is my data")
        assertTrue("SVOD_LOG_DIR" in logback && "SVOD_LOG_DIR" in data, "$PAGE data answer must name the SVOD_LOG_DIR log directory")
        assertTrue("/.svod/logs" in logback && "~/.svod/logs" in data, "default log directory changed or missing; update $PAGE")
        // Licence.
        assertTrue("Apache-2.0" in section("What licence"), "$PAGE licence answer must say Apache-2.0")
        assertTrue("Apache License" in Files.readString(repoRoot.resolve("LICENSE")), "LICENSE is no longer Apache")
        // The page does not pin a version or a tool count.
        assertTrue(!Regex("""\b\d+\.\d+\.\d+\b""").containsMatchIn(page), "$PAGE must not state a version")
        assertTrue(!Regex("""(?i)\b\d+\s+(mcp\s+)?tools\b""").containsMatchIn(page), "$PAGE must not state a tool count")
    }

    @Test
    fun encryptionStatementsStayOnTheHostVolume() {
        val lines = page.lines().filter { !it.startsWith("#") && it.contains("encrypt", ignoreCase = true) }
        assertTrue(lines.isNotEmpty(), "$PAGE says nothing about encryption")
        lines.forEach { line ->
            assertTrue(
                ENCRYPTION_BASIS.containsMatchIn(line),
                "$PAGE line says 'encrypt' without 'host', 'disk' or a security-overview link: $line",
            )
        }
        page.lines().filter { ENCRYPTION_OVERCLAIM.containsMatchIn(it) }.forEach {
            assertTrue(Regex("""\bnot\b|\bno\b""", RegexOption.IGNORE_CASE).containsMatchIn(it), "$PAGE line claims Svod encrypts data itself: $it")
        }
    }

    @Test
    fun readmeAndLlmsLinkThePage() {
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("README.md")), "README.md does not link $PAGE")
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("llms.txt")), "llms.txt does not link $PAGE")
    }
}
