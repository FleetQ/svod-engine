package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.parseCommand
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Keeps examples/docker-compose honest: the sample config loads, uses file refs and container paths, and the README is linked. */
class DockerComposeExampleDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val dir: Path = repoRoot.resolve("examples/docker-compose")
    private val configPath: Path = dir.resolve("config.example.json")
    private val readmePath: Path = dir.resolve("README.md")

    private val readme: String by lazy {
        assertTrue(Files.exists(readmePath), "examples/docker-compose/README.md does not exist")
        Files.readString(readmePath)
    }

    private fun splitFences(text: String): Pair<List<String>, String> {
        val out = mutableListOf<String>()
        val prose = StringBuilder()
        var inFence = false
        val fence = StringBuilder()
        text.lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) out += fence.toString().also { fence.clear() }
                inFence = !inFence
            } else if (inFence) fence.append(line).append('\n') else prose.append(line).append('\n')
        }
        if (inFence) out += fence.toString()
        return out to prose.toString()
    }

    private fun codeOf(text: String): List<String> {
        val (blocks, prose) = splitFences(text)
        return blocks + Regex("`([^`\n]+)`").findAll(prose).map { it.groupValues[1] }
    }

    @Test
    fun `the sample config exists and passes validated loading`() {
        assertTrue(Files.exists(configPath), "config.example.json does not exist")
        SvodConfig.loadOrThrowValidated(configPath)
    }

    @Test
    fun `the sample config uses file refs, container paths and no local admin`() {
        val cfg = SvodConfig.loadOrThrowValidated(configPath)
        val secrets = "file:/srv/svod/config/secrets/"
        val refs = cfg.users.map { it.keyRef } + cfg.agents.map { it.token } +
            listOfNotNull(cfg.mcpTls?.keystorePassword, cfg.mcpTls?.keyPassword, cfg.appApiTls?.keystorePassword, cfg.appApiTls?.keyPassword)
        assertTrue(refs.isNotEmpty())
        assertTrue(refs.all { it.startsWith(secrets) }, "every secret must be a file: ref under /srv/svod/config/secrets: $refs")
        assertEquals("0.0.0.0", cfg.host)
        assertTrue(!cfg.localAdmin, "localAdmin must be false")
        assertTrue(cfg.resolvedVaults().all { it.path.startsWith("/srv/svod/vaults/") }, "vault paths must be under /srv/svod/vaults")
        val backup = assertNotNull(cfg.backup, "the sample must set backup")
        assertTrue(backup.remote.startsWith("https://") && "@" !in backup.remote, "backup remote must be https without credentials")
        assertTrue(backup.backupOnStartup)
        assertEquals(60, backup.backupIntervalMinutes)
    }

    @Test
    fun `the README commands parse and its links resolve`() {
        val words = codeOf(readme).flatMap { Regex("""svod-engine\s+([a-z][a-z-]*)""").findAll(it).map { m -> m.groupValues[1] } }.distinct()
        assertTrue("doctor" in words, "README must name `svod-engine doctor`")
        val bad = words.filter { parseCommand(arrayOf(it)).let { c -> c is Command.Unknown || c is Command.Run } }
        assertTrue(bad.isEmpty(), "README names unknown subcommands: $bad")
        val targets = Regex("""\]\(([^)\s]+)\)""").findAll(readme).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("#") }.map { it.substringBefore('#') }.toList()
        val broken = targets.filter { !Files.exists(dir.resolve(it).normalize()) }
        assertTrue(broken.isEmpty(), "README has broken links: $broken")
        listOf("docs/sizing.md", "docs/upgrade.md", "docs/restore-from-backup.md", "docs/runbook-central-instance.md").forEach {
            assertTrue(targets.any { t -> dir.resolve(t).normalize() == repoRoot.resolve(it) }, "README must link $it")
        }
    }

    @Test
    fun `the README embeds the same config and names the healthchecks`() {
        val block = assertNotNull(splitFences(readme).first.firstOrNull { "\"vaults\"" in it }, "README has no config block")
        assertEquals(Json.parseToJsonElement(Files.readString(configPath)), Json.parseToJsonElement(block))
        assertTrue("/health" in readme, "README must name /health")
        assertTrue("svod-engine doctor" in readme, "README must name the doctor healthcheck")
    }

    @Test
    fun `the example is linked from README, docs README, llms txt and examples README`() {
        val link = "examples/docker-compose/README.md"
        assertTrue(link in Files.readString(repoRoot.resolve("README.md")), "README.md must link $link")
        assertTrue("../$link" in Files.readString(repoRoot.resolve("docs/README.md")), "docs/README.md must link ../$link")
        assertTrue("]($link)" in Files.readString(repoRoot.resolve("llms.txt")), "llms.txt must link $link")
        assertTrue("](docker-compose/README.md)" in Files.readString(repoRoot.resolve("examples/README.md")), "examples/README.md must link it")
    }
}
