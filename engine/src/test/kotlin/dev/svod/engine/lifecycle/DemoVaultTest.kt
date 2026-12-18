package dev.svod.engine.lifecycle

import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.lintReport
import dev.svod.engine.memory.VaultLint
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DemoVaultTest {

    private fun configFor(vault: Path) = SvodConfig(
        vaultPath = vault.toAbsolutePath().toString(),
        agents = listOf(SvodConfig.AgentSettings(token = "sva_demo-test-token", agentId = "agent", role = "WRITE", name = "A")),
    )

    private fun seeded(): Path {
        val vault = Files.createTempDirectory("svod-demo").resolve("vault")
        DemoVault.seed(vault, secretScanning = true)
        return vault
    }

    @Test
    fun `seed writes every demo note in one commit and the vault is a git repo`() {
        val vault = Files.createTempDirectory("svod-demo").resolve("vault")
        val r = DemoVault.seed(vault, secretScanning = true)
        assertEquals(DemoVault.NOTES.keys.toSet(), r.written.toSet())
        assertTrue(r.skipped.isEmpty(), r.skipped.toString())
        assertTrue(Files.exists(vault.resolve(".git")))
    }

    @Test
    fun `the seeded vault passes the doctor vault and config checks`() {
        val config = configFor(seeded())
        val checks = Doctor.vaults(config) + Doctor.validation(config)
        assertTrue(checks.isNotEmpty())
        assertTrue(checks.all { it.status == Doctor.Status.OK }, checks.toString())
    }

    @Test
    fun `lint on a fresh demo vault reports exactly the planted duplicate`() {
        val config = configFor(seeded())
        val (lines, code) = lintReport(config, 180, System.currentTimeMillis() / 1000)
        assertEquals(1, code, lines.toString())
        val text = lines.joinToString("\n")
        assertEquals(1, lines.count { it.trimStart().startsWith("duplicate ") }, text)
        DemoVault.DUPLICATE_PATHS.forEach { assertTrue(it in text, text) }
        assertTrue(
            "1 findings (0 expired, 0 contradictions, 0 stale, 0 pending review, 0 broken links, 1 duplicates, 0 secrets)" in text,
            text,
        )
    }

    @Test
    fun `the provisional demo note awaits review and lint reports it after the review window`() {
        val now = System.currentTimeMillis() / 1000
        val awaiting = DemoVault.NOTES.filter { (_, text) -> VaultLint.awaitsReview(MarkdownChunker.parse(text), now) }.keys
        assertEquals(setOf(DemoVault.PROVISIONAL_PATH), awaiting)

        val config = configFor(seeded())
        val later = now + (VaultLint.DEFAULT_REVIEW_DAYS + 1) * 86_400L
        val text = lintReport(config, 180, later).first.joinToString("\n")
        assertTrue("pending-review" in text && DemoVault.PROVISIONAL_PATH in text, text)
    }

    @Test
    fun `seed refuses a non-empty existing vault folder and leaves it untouched`() {
        val vault = Files.createTempDirectory("svod-demo")
        val file = vault.resolve("mine.md")
        Files.writeString(file, "keep me")
        assertFailsWith<IllegalArgumentException> { DemoVault.seed(vault, secretScanning = true) }
        assertEquals("keep me", Files.readString(file))
        assertFalse(Files.exists(vault.resolve(".git")))
    }
}
