package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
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

    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").contains(heading, ignoreCase = true) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun anchorsOf(file: Path): Set<String> =
        Files.readAllLines(file).filter { it.startsWith("#") }.map { line ->
            line.trimStart('#').trim().lowercase()
                .replace(Regex("[^a-z0-9 _-]"), "")
                .replace(' ', '-')
        }.toSet()

    private companion object {
        const val PAGE = "docs/faq.md"
        val LINK = Regex("""\]\(([^)\s]+)\)""")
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
        val links = LINK.findAll(page).map { it.groupValues[1] }.filter { !it.startsWith("http") }.toList()
        assertTrue(links.isNotEmpty(), "$PAGE has no links")
        for (link in links) {
            val file = link.substringBefore('#')
            val anchor = link.substringAfter('#', "")
            val target = if (file.isEmpty()) pagePath else docs.resolve(file).normalize()
            assertTrue(Files.exists(target), "$PAGE links missing file $link")
            if (anchor.isNotEmpty()) {
                assertTrue(anchor in anchorsOf(target), "$PAGE links missing anchor $link")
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
        assertTrue("security-overview.md#encryption-at-rest" in section("Backups"))
        assertTrue("security-overview.md#deletion-and-retention" in section("What if I leave"))
    }

    @Test
    fun claimsMatchTheCode() {
        assertEquals("onnx-local", defaults.embedder.provider)
        assertTrue("`onnx-local`" in section("Embeddings"))
        assertNull(defaults.backup, "backup must be off by default for the FAQ to say so")
        assertTrue("SENTRY_DSN" in section("Telemetry"))
        assertTrue("Apache-2.0" in section("Licen"))
        assertTrue("Apache License" in Files.readString(repoRoot.resolve("LICENSE")))
    }

    @Test
    fun everyEncryptionLineMentionsHostOrDiskOrLinksSecurityOverview() {
        for (line in page.lines().filter { "encrypt" in it.lowercase() }) {
            assertTrue(
                "host" in line || "disk" in line || "security-overview.md" in line,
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
