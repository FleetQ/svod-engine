package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Keeps docs/faq.md honest: its links resolve and its claims match the code and the linked docs. */
class FaqDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val defaults = SvodConfig(vaultPath = "x")

    /** The page text from the first `## ` heading containing the word(s) [heading] up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        // Match on a word start, so "Where" does not also match "## ... anywhere?".
        val word = Regex("""\b""" + Regex.escape(heading), RegexOption.IGNORE_CASE)
        val start = lines.indexOfFirst { it.startsWith("## ") && word.containsMatchIn(it.removePrefix("## ")) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /** GitHub-style heading anchors of a markdown file (fenced blocks skipped, duplicates suffixed). */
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
        const val PAGE = "docs/faq.md"
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
    }

    @Test
    fun pageHasH1AndQuestionSections() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        assertTrue(page.lines().count { it.startsWith("## ") } >= 6, "$PAGE needs one '## ' section per topic")
    }

    @Test
    fun pageIsLinkedFromReadmeAndLlmsTxt() {
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("README.md")), "README.md does not link $PAGE")
        assertTrue("](docs/faq.md)" in Files.readString(repoRoot.resolve("llms.txt")), "llms.txt does not link $PAGE")
    }

    @Test
    fun everyRelativeLinkAndAnchorResolves() {
        val docs = pagePath.parent
        val links = LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http://") && !it.startsWith("https://") && !it.startsWith("mailto:") }.toList()
        assertTrue(links.isNotEmpty(), "$PAGE has no links")
        val anchorCache = mutableMapOf<Path, Set<String>>()
        for (link in links) {
            val file = link.substringBefore('#')
            val anchor = link.substringAfter('#', "")
            val target = if (file.isEmpty()) pagePath else docs.resolve(file).normalize()
            assertTrue(Files.exists(target), "$PAGE links missing file $link")
            if (anchor.isNotEmpty()) {
                assertTrue(anchor in anchorCache.getOrPut(target) { anchorsOf(target) }, "$PAGE links missing anchor $link")
            }
        }
    }

    @Test
    fun answersLinkTheirSourceDocs() {
        val expected = mapOf(
            "Where" to "security-overview.md#data-location",
            "Telemetry" to "security-overview.md#outbound-connections",
            "Embeddings" to "adr/0015-native-image-and-cross-platform-releases.md",
            "Licen" to "../LICENSE",
            "Backups" to "runbook-central-instance.md#11-per-vault-backup-adr-0014",
            "What if I leave" to "obsidian.md",
        )
        for ((heading, link) in expected) {
            assertTrue(link in section(heading), "$PAGE '$heading' answer does not link $link")
        }
        assertTrue(
            "security-overview.md#encryption-at-rest" in section("Backups"),
            "$PAGE 'Backups' answer does not link security-overview.md#encryption-at-rest",
        )
        assertTrue(
            "security-overview.md#deletion-and-retention" in section("What if I leave"),
            "$PAGE 'What if I leave' answer does not link security-overview.md#deletion-and-retention",
        )
    }

    @Test
    fun claimsMatchTheCode() {
        assertEquals("onnx-local", defaults.embedder.provider, "default embedder changed; update $PAGE 'Embeddings'")
        val embeddings = section("Embeddings")
        assertTrue("`onnx-local`" in embeddings, "$PAGE 'Embeddings' must name the default `onnx-local` embedder")
        assertTrue(
            "`${dev.svod.engine.index.OpenAiEmbedder.DEFAULT_ENDPOINT}`" in embeddings,
            "$PAGE 'Embeddings' must name where an OpenAI-compatible embedder sends text when no endpoint is set",
        )
        val adr15 = Files.readString(repoRoot.resolve("docs/adr/0015-native-image-and-cross-platform-releases.md"))
        assertTrue("onnx-local stays JVM" in adr15, "ADR-0015 no longer says native images do not serve onnx-local; update $PAGE")

        assertNull(defaults.backup, "backup must be off by default for the FAQ to say so")
        assertNull(SvodConfig.VaultSettings(id = "a", path = "x").backup, "per-vault backup must be off by default for the FAQ to say so")

        assertTrue("`SENTRY_DSN`" in section("Telemetry"), "$PAGE 'Telemetry' must name `SENTRY_DSN`")

        // Logs: the variable and its default come from logback.xml, as in SecurityOverviewDocsTest.
        val logback = Files.readString(engineDir.resolve("src/main/resources/logback.xml"))
        val logDir = assertNotNull(Regex("""\$\{(\w+):-\$\{user\.home\}/([^}]+)\}""").find(logback), "logback.xml log dir pattern changed")
        val where = section("Where")
        assertTrue("`$" + logDir.groupValues[1] + "`" in where, "$PAGE 'Where' must name the log dir variable ${logDir.groupValues[1]}")
        assertTrue("`~/" + logDir.groupValues[2] + "`" in where, "$PAGE 'Where' must name the default log dir ~/${logDir.groupValues[2]}")

        assertTrue("Apache-2.0" in section("Licen"), "$PAGE 'Licence' answer must say Apache-2.0")
        val license = Files.readString(repoRoot.resolve("LICENSE"))
        assertTrue("Apache License" in license && "Version 2.0" in license, "LICENSE is no longer Apache-2.0; update $PAGE")
    }

    @Test
    fun everyEncryptionLineMentionsHostOrDiskOrLinksSecurityOverview() {
        for (line in page.lines().filter { "encrypt" in it.lowercase() }) {
            val lower = line.lowercase()
            assertTrue(
                "host" in lower || "disk" in lower || "security-overview.md" in lower,
                "FAQ line talks about encryption without host/disk wording: $line",
            )
        }
    }

    @Test
    fun pageStatesNoVersionOrToolCount() {
        assertTrue(!Regex("""\b\d+\.\d+\.\d+\b""").containsMatchIn(page), "$PAGE must not state a version")
        assertTrue(!Regex("""\b\d+ (MCP )?tools\b""").containsMatchIn(page), "$PAGE must not state a tool count")
    }
}
