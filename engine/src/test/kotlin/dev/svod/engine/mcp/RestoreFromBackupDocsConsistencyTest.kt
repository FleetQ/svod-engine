package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keeps docs/restore-from-backup.md honest: its sections exist, every `svod-engine` subcommand it names is
 * real, its relative links resolve, it names the tested round trip, and the README, llms.txt, FAQ, security
 * questionnaire, runbook and Debian deploy doc link to it.
 */
class RestoreFromBackupDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private companion object {
        const val PAGE = "docs/restore-from-backup.md"

        val SECTIONS = listOf(
            "What a backup holds", "Before you need it", "Restore the vault", "Restore config, keys and agent tokens",
            "Restore the audit log", "Check the result", "Turn backup back on", "What was tested",
        )
        val LINK = Regex("""\]\(([^)\s]+)\)""")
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
    fun `the page names its commands and the round-trip test`() {
        for (needle in listOf(
            "refs/svod/backup/", "svod-engine doctor", "svod-engine audit-verify", "/api/v1/settings/backup",
            "/api/v1/backup/now", ".svod/audit/audit.log", "BackupRestoreRoundTripTest",
        )) assertTrue(needle in page, "$PAGE must mention $needle")
    }

    @Test
    fun `the page and README name the restore-check command`() {
        for (needle in listOf("svod-engine restore-check", "RestoreCheckTest")) {
            assertTrue(needle in page, "$PAGE must mention $needle")
        }
        assertTrue("svod-engine restore-check" in read("README.md"), "README must name svod-engine restore-check")
    }

    @Test
    fun `turning backup back on restores syncBranch so main is not force-mirrored`() {
        val lines = page.lines()
        val start = lines.indexOfFirst { it.startsWith("## Turn backup back on") }
        assertTrue(start >= 0, "$PAGE has no '## Turn backup back on' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        val section = lines.slice(start until end).joinToString("\n")
        val put = section.lines().filter { "-d '{" in it }
        assertTrue(put.isNotEmpty(), "'Turn backup back on' must show the PUT body")
        assertTrue(put.all { "\"syncBranch\"" in it }, "the PUT body must carry syncBranch: $put")
        val before = lines.indexOfFirst { it.startsWith("## Before you need it") }
        val beforeEnd = (before + 1 until lines.size).first { lines[it].startsWith("## ") }
        assertTrue(lines.slice(before until beforeEnd).any { "syncBranch" in it }, "'Before you need it' must say to save syncBranch")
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
        assertTrue("/api/v1/file/history" in paths, "$PAGE must name GET /api/v1/file/history")
        val unknown = paths.filter { "\n  $it:" !in spec }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths that contract/openapi.yaml lacks: $unknown")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val broken = LINK.findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("#") && !it.startsWith("mailto:") }
            .filter { !Files.exists(docsDir.resolve(it.substringBefore('#')).normalize()) }.toList()
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
    }

    @Test
    fun `the page is linked from README, llms txt, FAQ, questionnaire, runbook and Debian deploy doc`() {
        assertTrue("](docs/restore-from-backup.md)" in read("README.md"), "README must link the restore guide")
        assertTrue("](docs/restore-from-backup.md)" in read("llms.txt"), "llms.txt must link the restore guide")
        for (f in listOf("faq.md", "security-questionnaire.md", "runbook-central-instance.md", "deploy-central-engine-debian.md")) {
            assertTrue("](restore-from-backup.md" in Files.readString(docsDir.resolve(f)), "docs/$f must link the restore guide")
        }
    }

    @Test
    fun `the unverified notes about starting a vault from a backup clone are gone`() {
        val runbook = read("docs/runbook-central-instance.md")
        assertFalse("was \"[unverified]\" and is not repeated here" in runbook, "runbook §13 item 6 must state the verified procedure")
        assertTrue("BackupRestoreRoundTripTest" in runbook, "runbook must name BackupRestoreRoundTripTest")
        val debian = read("docs/deploy-central-engine-debian.md")
        assertFalse("**[непроверено]**: engine-ът отваря готов git clone" in debian, "Debian deploy doc §4 must drop the unverified note")
    }
}
