package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/security-questionnaire.md honest: its links and anchors must resolve, its encryption
 * wording must match the security overview, and the few defaults it restates must match the code.
 */
class SecurityQuestionnaireDocsTest {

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

    /**
     * GitHub-style heading anchors, as in QuickstartReviewedMemoryDocsConsistencyTest: `# ` lines inside
     * fenced code blocks are not headings, and a repeated heading gets a `-1`, `-2`, ... suffix.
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

    private companion object {
        const val PAGE = "docs/security-questionnaire.md"
        val TOPICS = listOf(
            "Access control", "Audit trail", "Encryption", "Secret handling", "Data location",
            "Sub-processors", "Incident response", "Certifications",
        )
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val ENCRYPTION_BASIS = Regex("""host|disk|security-overview\.md""", RegexOption.IGNORE_CASE)
        /** A sentence that says Svod or the engine itself encrypts data. */
        val ENCRYPTION_OVERCLAIM = Regex("""\b(?:svod|the engine)\s+(?:encrypts|is encrypted|provides encryption)""", RegexOption.IGNORE_CASE)
    }

    @Test
    fun `page exists with title and topic sections`() {
        assertTrue(page.startsWith("# Security questionnaire"), "$PAGE must start with '# Security questionnaire'")
        TOPICS.forEach { section(it) }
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
                assertTrue(anchor in anchorCache.getOrPut(target) { anchorsOf(target) },"$PAGE links $link, but ${target.fileName} has no such heading")
            }
        }
    }

    @Test
    fun `every topic section links its evidence`() {
        val evidence = Regex("""security-overview\.md|SECURITY\.md|runbook-central-instance\.md|adr/|engine/src/main/""")
        TOPICS.forEach { t ->
            val links = LINK.findAll(section(t)).map { it.groupValues[1] }.toList()
            assertTrue(links.any { evidence.containsMatchIn(it) }, "$PAGE '## $t' links no evidence")
        }
    }

    @Test
    fun `every encryption statement matches the security overview`() {
        val lines = page.lines().filter { it.contains("encrypt", ignoreCase = true) }
        assertTrue(lines.isNotEmpty(), "$PAGE says nothing about encryption")
        lines.forEach { assertTrue(ENCRYPTION_BASIS.containsMatchIn(it), "encryption line lacks host/disk or a security-overview.md link: $it") }
        page.lines().filter { ENCRYPTION_OVERCLAIM.containsMatchIn(it) }.forEach {
            assertTrue(Regex("""\bnot\b|\bno\b""", RegexOption.IGNORE_CASE).containsMatchIn(it), "line claims Svod encrypts data itself: $it")
        }
        val enc = section("Encryption")
        assertTrue("not by the engine" in enc.lowercase(), "$PAGE '## Encryption' must say data at rest is not encrypted by the engine")
        assertTrue("(security-overview.md#encryption-at-rest)" in enc, "$PAGE '## Encryption' must link #encryption-at-rest")
    }

    @Test
    fun `restated defaults match the code`() {
        val access = section("Access control")
        val loc = section("Data location")
        val both = access + loc
        assertTrue("`${defaults.host}`" in both, "$PAGE must mention `${defaults.host}`")
        assertTrue("`${defaults.appApiPort}`" in both, "$PAGE must mention `${defaults.appApiPort}`")
        assertTrue("`${defaults.mcpPort}`" in both, "$PAGE must mention `${defaults.mcpPort}`")
        assertTrue(!defaults.secretScanning, "secretScanning default changed; update $PAGE")
        val secrets = section("Secret handling")
        assertTrue("`secretScanning`" in secrets && "opt-in" in secrets.lowercase(), "$PAGE '## Secret handling' must call `secretScanning` opt-in")
        SvodConfig.SECRET_REF_PREFIXES.forEach { assertTrue("`$it" in secrets, "$PAGE '## Secret handling' does not mention `$it") }
        assertTrue(defaults.localAdmin, "localAdmin default changed; update $PAGE")
        assertTrue("`localAdmin`" in access, "$PAGE '## Access control' must mention `localAdmin`")
        SvodConfig.USER_ROLES.forEach { assertTrue("`$it`" in access, "$PAGE '## Access control' must mention `$it`") }
    }

    @Test
    fun `known gaps are stated, not overclaimed`() {
        val lower = page.lowercase()
        assertTrue("oidc is supported" in lower && "no saml" in lower && "no scim" in lower, "$PAGE must name OIDC as supported for people and say there is no SAML and no SCIM")
        assertTrue("(security-overview.md#known-gaps)" in page, "$PAGE must link security-overview.md#known-gaps")
        page.lines().filter { Regex("""SOC 2|ISO 27001|HIPAA""", RegexOption.IGNORE_CASE).containsMatchIn(it) }.forEach {
            assertTrue(Regex("""\bno\b|\bnot\b|\bnone\b""", RegexOption.IGNORE_CASE).containsMatchIn(it), "line may claim a certification: $it")
        }
        val audit = section("Audit trail").lowercase()
        assertTrue("rewrite" in audit && "end" in audit && "at the start" in audit, "$PAGE '## Audit trail' must state the hash chain's limits (full rewrite, lines cut off the end, hash-less lines at the start)")
        assertTrue("audit-rotate" in audit && "nothing is deleted" in audit, "$PAGE '## Audit trail' must name audit-rotate and say nothing is deleted")
        val certs = section("Certifications")
        assertTrue("SOC 2" in certs && "ISO 27001" in certs && "HIPAA" in certs, "$PAGE '## Certifications' must name SOC 2, ISO 27001 and HIPAA as absent")
    }

    @Test
    fun `incident response points at real mechanisms`() {
        val ir = section("Incident response")
        assertTrue("(../SECURITY.md)" in ir, "$PAGE '## Incident response' must link ../SECURITY.md")
        assertTrue(Files.exists(repoRoot.resolve("SECURITY.md")), "SECURITY.md is missing")
        val security = Files.readString(repoRoot.resolve("SECURITY.md"))
        assertTrue("Reporting a Vulnerability" in security && "Supported Versions" in security, "SECURITY.md lost the sections the page points at")
        listOf("undo-agent", "audit-verify").forEach { assertTrue("`$it`" in ir, "$PAGE '## Incident response' must name `$it`") }
        assertTrue("revok" in ir.lowercase(), "$PAGE '## Incident response' must cover key or token revocation")
    }

    @Test
    fun `page is linked from README, llms txt and the security overview`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue("](docs/security-questionnaire.md)" in readme, "README.md does not link $PAGE")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue("\n## Docs\n" in llms, "llms.txt has no '## Docs' section")
        val docs = llms.substringAfter("## Docs").substringBefore("\n## ")
        assertTrue("](docs/security-questionnaire.md)" in docs, "llms.txt '## Docs' does not link $PAGE")
        val overview = Files.readString(repoRoot.resolve("docs/security-overview.md"))
        assertTrue("](security-questionnaire.md)" in overview, "security-overview.md does not link the questionnaire")
    }
}
