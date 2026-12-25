package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Keeps the user-facing pages from denying the OIDC sign-in the engine has (ADR-0022). */
class SsoClaimsDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

    private companion object {
        /** Internal design records are not scanned: they describe what was planned at the time. */
        val INTERNAL_PREFIXES = listOf("design-", "requirements-", "architecture", "plan-", "test-plan-")
        const val INTERNAL_PAGE = "security-shared-vault.md"

        val DENIALS = listOf(
            Regex("""(?iu)\bno\s+(?:SSO|OIDC|single sign-on)\b"""),
            Regex("""(?iu)\b(?:SSO|OIDC)\b[^.|]{0,40}?:\s*(?:no\b|none\b|there is none|Svod has none|няма)"""),
            Regex("""(?iu)няма\s+(?:SSO|OIDC)"""),
        )
        val SIGN_IN_TERMS = listOf("OIDC", "App API", "SAML", "SCIM", "bearer")
    }

    /** Paragraphs and '- ' bullets as single lines without '*' and backticks, so wrapped sentences match. */
    private fun blocks(text: String): List<String> =
        text.replace("*", "").replace("`", "")
            .split(Regex("""\n\s*\n|\n(?=\s*- )"""))
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }

    private fun denialsIn(text: String): List<String> =
        blocks(text).flatMap { block -> DENIALS.flatMap { p -> p.findAll(block).map { it.value } } }

    private fun read(page: String): String = Files.readString(repoRoot.resolve(page))

    private fun userFacingPages(): List<String> {
        val docs = Files.list(repoRoot.resolve("docs")).use { files ->
            files.filter { it.extension == "md" }
                .map { it.name }
                .filter { n -> n != INTERNAL_PAGE && INTERNAL_PREFIXES.none { n.startsWith(it) } }
                .map { "docs/$it" }
                .toList()
        }
        return listOf("README.md", "llms.txt") + docs.sorted()
    }

    @Test
    fun `no user-facing page denies SSO or OIDC`() {
        // The pages are only wrong while the feature exists; if it goes, review them.
        val oidc = SvodConfig.OidcSettings(issuer = "https://idp.example.com", clientId = "svod")
        assertNotNull(SvodConfig(vaultPath = "x", oidc = oidc).oidc)
        val pages = userFacingPages()
        assertTrue("docs/faq.md" in pages, "the scan does not see docs/faq.md")
        val found = pages.flatMap { page -> denialsIn(read(page)).map { "$page: '$it'" } }
        assertEquals(emptyList(), found, "pages deny SSO or OIDC, see docs/security-overview.md")
    }

    @Test
    fun `the FAQ answers the SSO question with OIDC and its limits`() {
        val lines = read("docs/faq.md").lines()
        val start = lines.indexOfFirst { it.trim() == "## Does it support SSO?" }
        assertTrue(start >= 0, "docs/faq.md has no SSO question")
        val body = lines.drop(start + 1).takeWhile { !it.startsWith("## ") }
        val first = body.firstOrNull { it.isNotBlank() }.orEmpty()
        assertTrue(first.isNotEmpty() && !first.startsWith("No"), "the SSO answer must not start with 'No': $first")
        val answer = body.joinToString("\n")
        (SIGN_IN_TERMS + "bearer tokens" + "security-overview.md#at-a-glance" + "security-overview.md#known-gaps")
            .forEach { assertTrue(it in answer, "the SSO answer must mention '$it'") }
    }

    @Test
    fun `the corrected pages state the same limits`() {
        mapOf(
            "docs/compare-engram.md" to "Google sign-in",
            "docs/compare-small-git-memory.md" to "SCIM",
            "docs/deploy-central-engine-debian.md" to "- SSO",
        ).forEach { (page, marker) ->
            val bullet = blocks(read(page)).firstOrNull { it.startsWith("- ") && marker in it }
            assertNotNull(bullet, "$page has no sign-in bullet")
            SIGN_IN_TERMS.forEach { assertTrue(it in bullet, "$page sign-in bullet must name '$it': $bullet") }
        }
    }

    @Test
    fun `the denial patterns catch the old wording and allow the correct wording`() {
        listOf(
            "Svod has no SSO: people use personal\n  API keys and agents use bearer tokens.",
            "- **No SSO** (SAML, OIDC) and no SCIM provisioning.",
            "- **SSO**: няма; само лични ключове.",
            "- SSO or SCIM deprovisioning: Svod has none, so remove the person yourself.",
            "- SSO and SCIM deprovisioning: there is none.",
            "There is no\nsingle sign-on.",
            "There is no `OIDC`.",
            "Засега няма SSO.",
        ).forEach { assertTrue(denialsIn(it).isNotEmpty(), "not caught: $it") }
        listOf(
            "- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only.",
            "| SSO / SAML / OIDC? | OIDC (App API, people only); no SAML. |",
            "**Q: Is there SSO?**",
            "- **SSO**: само OIDC за хора през App API; без SAML и без SCIM.",
        ).forEach { assertEquals(emptyList(), denialsIn(it), "wrongly caught: $it") }
    }
}
