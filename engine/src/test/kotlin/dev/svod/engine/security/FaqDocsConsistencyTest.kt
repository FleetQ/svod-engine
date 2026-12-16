package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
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
    }

    /** The text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /** GitHub-style anchors of every heading in [text]. */
    private fun anchorsOf(text: String): Set<String> = text.lines()
        .filter { Regex("""^#{1,6} """).containsMatchIn(it) }
        .map { it.trimStart('#').trim().lowercase().replace(Regex("""[^\p{L}\p{N} _-]"""), "").replace(' ', '-') }
        .toSet()

    @Test
    fun pageHasH1AndSections() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        assertTrue(page.lines().count { it.startsWith("## ") } >= 5, "$PAGE needs a '## ' section per question")
        listOf("Where is my data", "telemetry", "embeddings", "licence", "backups", "I leave").forEach { word ->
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
                assertTrue(anchor in anchorsOf(Files.readString(target)), "$PAGE links $link, but $file has no such heading")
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
        assertEquals(null, defaults.backup, "backup is no longer off by default; update $PAGE")
        val backups = section("How do backups")
        assertTrue("off by default" in backups.lowercase(), "$PAGE backups answer must say it is off by default")
        assertTrue("`backup`" in backups, "$PAGE backups answer must name the `backup` setting")
        // Telemetry: opt-in Sentry only.
        val telemetry = section("Is there telemetry")
        assertTrue("`SENTRY_DSN`" in telemetry, "$PAGE telemetry answer must name `SENTRY_DSN`")
        val logback = Files.readString(engineDir.resolve("src/main/resources/logback.xml"))
        assertTrue("SENTRY_DSN" in logback, "logback.xml no longer reads SENTRY_DSN; update $PAGE")
        // Licence.
        assertTrue("Apache-2.0" in section("What licence"), "$PAGE licence answer must say Apache-2.0")
        assertTrue("Apache License" in Files.readString(repoRoot.resolve("LICENSE")), "LICENSE is no longer Apache")
        // The page does not pin a version or a tool count.
        assertTrue(!Regex("""\b\d+\.\d+\.\d+\b""").containsMatchIn(page), "$PAGE must not state a version")
        assertTrue(!Regex("""(?i)\b\d+\s+(mcp\s+)?tools\b""").containsMatchIn(page), "$PAGE must not state a tool count")
    }

    @Test
    fun encryptionStatementsStayOnTheHostVolume() {
        page.lines().filter { "encrypt" in it.lowercase() }.forEach { line ->
            assertTrue(
                "host" in line || "disk" in line || "security-overview.md" in line,
                "$PAGE line says 'encrypt' without 'host', 'disk' or a security-overview link: $line",
            )
        }
    }

    @Test
    fun readmeAndLlmsLinkThePage() {
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("README.md")), "README.md does not link $PAGE")
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("llms.txt")), "llms.txt does not link $PAGE")
    }
}
