package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/** Keeps docs/cost-of-ownership.md tied to the code defaults and free of quoted vendor prices. */
class CostOfOwnershipDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val defaults = SvodConfig(vaultPath = "x")

    /** The page text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$PAGE has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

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
        const val PAGE = "docs/cost-of-ownership.md"
        val SECTIONS = listOf("Compute", "Embeddings", "Storage", "Backups", "Upgrades", "Operator time", "Comparing with hosted memory")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val CURRENCY = Regex("""[$€£¥₹]\s*\d|\d\s*(?:USD|EUR|GBP|CHF|dollars?|euros?)\b|\b(?:USD|EUR|GBP|CHF)\s*\d""", RegexOption.IGNORE_CASE)
    }

    @Test
    fun `page exists with title and cost-driver sections`() {
        assertTrue(page.startsWith("# Cost of ownership"), "$PAGE must start with '# Cost of ownership'")
        SECTIONS.forEach { section(it) }
    }

    @Test
    fun `embedding section matches EmbedderSettings`() {
        val emb = section("Embeddings")
        listOf("onnx-local", "local-ollama", "remote-openai", "none").forEach {
            assertTrue(it in SvodConfig.PROVIDERS, "`$it` is no longer an embedder provider in SvodConfig.PROVIDERS")
            assertTrue("`$it`" in emb, "$PAGE '## Embeddings' must name `$it`")
        }
        assertTrue("`${defaults.embedder.provider}` is the default" in emb, "$PAGE '## Embeddings' must say `${defaults.embedder.provider}` is the default")
        assertTrue(defaults.embedder.onnxModelId in emb, "$PAGE '## Embeddings' must mention ${defaults.embedder.onnxModelId}")
        listOf(SvodConfig.EmbedderSettings::apiKeyRef.name, SvodConfig.EmbedderSettings::skipTypes.name).forEach {
            assertTrue("`$it`" in emb, "$PAGE '## Embeddings' must mention `$it`")
        }
        defaults.embedder.skipTypes.forEach { assertTrue("`$it`" in emb, "$PAGE '## Embeddings' must name skipped type `$it`") }
    }

    @Test
    fun `backup section matches BackupSettings`() {
        val b = section("Backups")
        listOf(
            SvodConfig.BackupSettings::backupOnStartup.name,
            SvodConfig.BackupSettings::backupIntervalMinutes.name,
            SvodConfig.BackupSettings::backupOnChange.name,
        ).forEach {
            assertTrue("`$it`" in b, "$PAGE '## Backups' must name `$it`")
        }
        assertTrue("](runbook-central-instance.md#11-per-vault-backup-adr-0014)" in b, "$PAGE '## Backups' must link the runbook backup section")
    }

    @Test
    fun `no competitor prices are quoted`() {
        page.lines().forEach { assertTrue(!CURRENCY.containsMatchIn(it), "line quotes a price: $it") }
        val cmp = section("Comparing with hosted memory").lowercase()
        assertTrue("current pricing page" in cmp, "$PAGE comparison must say to check the vendor's current pricing page")
    }

    @Test
    fun `every relative link resolves and every anchor names a real heading`() {
        val dir = pagePath.parent
        val links = LINK.findAll(page).map { it.groupValues[1] }.filter { !it.startsWith("http") && !it.startsWith("mailto:") }.toList()
        assertTrue(links.isNotEmpty(), "$PAGE has no relative links")
        val anchorCache = mutableMapOf<Path, Set<String>>()
        links.forEach { link ->
            val file = link.substringBefore('#')
            val anchor = link.substringAfter('#', "")
            val target = if (file.isEmpty()) pagePath else dir.resolve(file).normalize()
            assertTrue(Files.exists(target), "$PAGE links $link, which does not exist")
            if (anchor.isNotEmpty() && target.toString().endsWith(".md")) {
                assertTrue(anchor in anchorCache.getOrPut(target) { anchorsOf(target) }, "$PAGE links $link, but ${target.fileName} has no such heading")
            }
        }
    }

    @Test
    fun `page is linked from README and llms txt`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue("](docs/cost-of-ownership.md)" in readme, "README.md does not link $PAGE")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue("\n## Docs\n" in llms, "llms.txt has no '## Docs' section")
        val docs = llms.substringAfter("\n## Docs\n").substringBefore("\n## ")
        assertTrue("](docs/cost-of-ownership.md)" in docs, "llms.txt '## Docs' does not link $PAGE")
    }
}
