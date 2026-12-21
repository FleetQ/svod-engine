package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/sizing.md honest: its sections exist, every figure it cites is in docs/perf-report.md, every alert and
 * metric it names is in the example alert rules, it states what was not measured and quotes no prices, its links
 * resolve, and README, llms.txt, evaluate-svod and cost-of-ownership link to it.
 */
class SizingDocsConsistencyTest {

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
        const val PAGE = "docs/sizing.md"
        val SECTIONS = listOf(
            "What was measured", "Tiers", "Signals to scale on", "When a vault outgrows one engine", "What this page does not cover",
        )
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val CURRENCY = Regex("""[$€£¥₹]\s*\d|\d\s*(?:USD|EUR|GBP|CHF|dollars?|euros?)\b|\b(?:USD|EUR|GBP|CHF)\s*\d""", RegexOption.IGNORE_CASE)
        val FIGURE = Regex("""\d[\d,.]*\s?(?:notes/sec|KB/note|chunks|ms|MB|s)\b""")
        val ALERT = Regex("""\bSvod[A-Z][A-Za-z]+\b""")
        val METRIC = Regex("""\bsvod_[a-z_]+\b""")
    }

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every figure the page cites is in the perf report`() {
        // Compare whole figures, not substrings: "2 ms" must not pass because the report has "0.62 ms".
        val report = FIGURE.findAll(read("docs/perf-report.md")).map { it.value }.toSet()
        val figures = FIGURE.findAll(page).map { it.value }.toSet()
        for (f in listOf("15.9 notes/sec", "6.1 notes/sec", "0.62 ms", "3.89 ms", "10.09 ms", "12.8 MB", "2.6 KB/note")) {
            assertTrue(f in figures, "$PAGE must cite $f")
        }
        val missing = figures.filter { it !in report }
        assertTrue(missing.isEmpty(), "$PAGE cites figures that docs/perf-report.md lacks: $missing")
    }

    @Test
    fun `every alert the page names exists`() {
        val rules = read("examples/monitoring/svod-alerts.yml")
        val alerts = ALERT.findAll(page).map { it.value }.toSet()
        val metrics = METRIC.findAll(page).map { it.value }.toSet()
        for (a in listOf("SvodWriteQueueBacklog", "SvodWriteLatencyHigh", "SvodIndexNotSynced", "SvodEmbeddingError")) {
            assertTrue(a in alerts, "$PAGE must name $a")
        }
        // Compare whole names, not substrings: "svod_queue" must not pass because the rules have "svod_queue_depth".
        val ruleAlerts = Regex("""alert:\s*(\w+)""").findAll(rules).map { it.groupValues[1] }.toSet()
        val ruleMetrics = METRIC.findAll(rules).map { it.value }.toSet()
        val badAlerts = alerts.filter { it !in ruleAlerts }
        assertTrue(badAlerts.isEmpty(), "$PAGE names alerts that svod-alerts.yml lacks: $badAlerts")
        val badMetrics = metrics.filter { it !in ruleMetrics }
        assertTrue(badMetrics.isEmpty(), "$PAGE names metrics that svod-alerts.yml lacks: $badMetrics")
    }

    @Test
    fun `the page states what was not measured and quotes no prices`() {
        val lower = section(page, "What this page does not cover", PAGE).lowercase()
        assertTrue("not measured" in lower, "the not-covered section must say 'not measured'")
        assertTrue("agents" in lower && "embedding" in lower, "the not-covered section must mention agents and embeddings")
        page.lines().forEach { assertTrue(!CURRENCY.containsMatchIn(it), "line quotes a price: $it") }
    }

    @Test
    fun `every relative link resolves and the page links its neighbours`() {
        val targets = LINK.findAll(page).map { it.groupValues[1] }.toList()
        val broken = targets
            .filter { !it.startsWith("http") && !it.startsWith("mailto:") }
            .filter { target ->
                val file = if (target.startsWith("#")) pagePath else docsDir.resolve(target.substringBefore('#')).normalize()
                val anchor = target.substringAfter('#', "")
                !Files.exists(file) || (anchor.isNotEmpty() && anchor !in anchorsOf(Files.readString(file)))
            }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        for (n in listOf("perf-report.md", "cost-of-ownership.md", "layered-memory.md", "runbook-central-instance.md", "memory-hygiene.md", "upgrade.md", "../examples/monitoring/README.md")) {
            assertTrue(targets.any { it.startsWith(n) }, "$PAGE must link $n")
        }
    }

    @Test
    fun `the page is linked from README, llms txt, evaluate-svod and cost-of-ownership`() {
        assertTrue("](docs/sizing.md)" in read("README.md"), "README must link the sizing page")
        assertTrue("](docs/sizing.md)" in section(read("llms.txt"), "Docs", "llms.txt"), "llms.txt ## Docs must link the sizing page")
        assertTrue("](sizing.md)" in section(read("docs/evaluate-svod.md"), "Next steps", "evaluate-svod.md"),
            "evaluate-svod.md ## Next steps must link the sizing page")
        assertTrue("](sizing.md)" in section(read("docs/cost-of-ownership.md"), "Compute", "cost-of-ownership.md"),
            "cost-of-ownership.md ## Compute must link the sizing page")
    }
}
