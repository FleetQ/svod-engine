package dev.svod.engine.teamsharing

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.mcp.GrantRole
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/** Keeps the README's "Run one shared engine for a team" path in line with the code and the runbook. */
class SharedEngineDocsTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

    private fun read(rel: String): String {
        val p = repoRoot.resolve(rel)
        assertTrue(Files.exists(p), "$rel does not exist")
        return Files.readString(p)
    }

    /** Text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(text: String, heading: String, where: String, exact: Boolean = true): String {
        val lines = text.lines()
        val start = lines.indexOfFirst {
            it.startsWith("## ") && it.removePrefix("## ").trim().let { h -> if (exact) h == heading else h.lowercase().contains(heading) }
        }
        assertTrue(start >= 0, "$where has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private val teamSection: String by lazy { section(read("README.md"), "Run one shared engine for a team", "README.md") }

    @Test
    fun `README has a Run one shared engine for a team section`() {
        assertTrue(teamSection.isNotBlank())
    }

    @Test
    fun `the team section links the runbook and the Debian deploy doc`() {
        assertTrue("](docs/runbook-central-instance.md" in teamSection, "section must link the runbook")
        assertTrue("](docs/deploy-central-engine-debian.md" in teamSection, "section must link the Debian deploy doc")
        assertTrue(Files.exists(repoRoot.resolve("docs/runbook-central-instance.md")))
        assertTrue(Files.exists(repoRoot.resolve("docs/deploy-central-engine-debian.md")))
    }

    @Test
    fun `the team section checklist names the real config keys and roles`() {
        val checklist = teamSection.lines().filter { it.trimStart().startsWith("- [ ]") }.joinToString("\n")
        assertTrue(checklist.isNotBlank(), "section has no '- [ ]' checklist")
        listOf("localAdmin", "users", "grants", "agents[].user", "requireReview", "/api/v1/memory/review").forEach {
            assertTrue("`$it`" in checklist, "checklist does not name `$it`")
        }
        GrantRole.LABELS.forEach { assertTrue("`$it`" in checklist, "checklist does not name the `$it` agent role") }
    }

    @Test
    fun `the team section states the non-loopback requirements from validate`() {
        val errors = SvodConfig(vaultPath = "x", host = "0.0.0.0").validate()
        val keys = listOf("appApiTls", "mcpTls").filter { k -> errors.any { k in it } }
        assertTrue(keys.isNotEmpty(), "validate() no longer mentions appApiTls/mcpTls off loopback: $errors")
        keys.forEach { assertTrue("`$it`" in teamSection, "section does not mention `$it`") }
        listOf("users", "localAdmin").filter { k -> errors.any { k in it } }
            .forEach { assertTrue("`$it`" in teamSection, "section does not mention `$it`") }
    }

    @Test
    fun `the runbook documents the review queue`() {
        val sec = section(read("docs/runbook-central-instance.md"), "review", "runbook", exact = false)
        assertTrue("`requireReview`" in sec || "requireReview" in sec, "review section must mention requireReview")
        assertTrue("/api/v1/memory/review" in sec, "review section must mention /api/v1/memory/review")
    }

    @Test
    fun `llms txt Docs links the central-instance runbook`() {
        val docs = section(read("llms.txt").lines().joinToString("\n"), "Docs", "llms.txt")
        assertTrue("](docs/runbook-central-instance.md)" in docs)
    }

    @Test
    fun `the Debian deploy doc points to the runbook`() {
        val head = read("docs/deploy-central-engine-debian.md").lines().take(15).joinToString("\n")
        assertTrue("](runbook-central-instance.md" in head, "Debian doc must point to the newer runbook")
    }
}
