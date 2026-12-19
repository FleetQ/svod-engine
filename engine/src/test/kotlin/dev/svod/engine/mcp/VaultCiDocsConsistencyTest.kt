package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.parseCommand
import dev.svod.engine.lintReport
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps the vault CI recipe (docs/vault-ci.md and examples/vault-ci/) honest: the files exist, every subcommand and
 * lint check they name is real, the config they write loads, the hook never lints a live working tree, and the
 * page is linked from README and llms.txt.
 */
class VaultCiDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private fun read(rel: String): String {
        val p = repoRoot.resolve(rel)
        assertTrue(Files.exists(p), "$rel does not exist")
        return Files.readString(p)
    }

    private val page: String by lazy { read(PAGE) }
    private val workflow: String by lazy { read("examples/vault-ci/svod-vault-lint.yml") }
    private val hook: String by lazy { read("examples/vault-ci/pre-push") }

    private fun section(text: String, heading: String, name: String, level: String = "## "): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith(level) && it.removePrefix(level).trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '$level$heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") || lines[it].startsWith("### ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    private fun codeOf(text: String): List<String> {
        val out = mutableListOf<String>()
        val prose = StringBuilder()
        var inFence = false
        val fence = StringBuilder()
        text.lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) out += fence.toString().also { fence.clear() }
                inFence = !inFence
            } else if (inFence) {
                fence.append(line).append('\n')
            } else {
                prose.append(line).append('\n')
            }
        }
        if (inFence) out += fence.toString()
        out += INLINE_CODE.findAll(prose).map { it.groupValues[1] }
        return out
    }

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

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
        const val PAGE = "docs/vault-ci.md"
        const val LINK_FROM_ROOT = "](docs/vault-ci.md)"
        val FAIL_CHECKS = listOf("secret", "broken-link", "dangling-contradicts")

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+(--?[a-z][a-z-]*|[a-z][a-z-]*)""")
        val CONFIG_BLOCK = Regex("""```json\n(\{[^`]*?"vaultPath"[^`]*?\})\n```""")
    }

    @Test
    fun `the example files exist`() {
        listOf("examples/vault-ci/svod-vault-lint.yml", "examples/vault-ci/pre-push", "examples/vault-ci/README.md").forEach {
            assertTrue(Files.exists(repoRoot.resolve(it)), "$it does not exist")
        }
        val first = hook.lines().first()
        assertTrue(first == "#!/bin/sh" || first == "#!/usr/bin/env bash", "pre-push needs a shebang, got: $first")
    }

    @Test
    fun `every svod-engine subcommand named in the recipe exists and is in the CLI help`() {
        val words = (codeOf(page) + workflow + hook).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        listOf("lint", "audit-verify").forEach { assertTrue(it in words, "the recipe must name `svod-engine $it`") }
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            if (it == "--version") cmd !is Command.Version else cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "the recipe names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "the recipe names subcommands missing from the CLI help: $notInHelp")
    }

    @Test
    fun `every lint check the recipe filters on is a real VaultLint label`() {
        val labels = VaultLint.Kind.entries.map { VaultLint.label(it) }.toSet()
        FAIL_CHECKS.forEach { assertTrue(it in labels, "$it is not a VaultLint label") }
        FAIL_CHECKS.forEach {
            assertTrue(it in workflow, "the workflow must fail on $it")
            assertTrue(it in hook, "the hook must fail on $it")
            assertTrue(it in page, "$PAGE must name $it")
        }
    }

    @Test
    fun `the CI config in the recipe is a valid engine config and lint --json reports through it`() {
        val block = CONFIG_BLOCK.find(page)?.groupValues?.get(1)
        assertTrue(block != null, "$PAGE needs a json block with vaultPath")
        val tmp = Files.createTempDirectory("vault-ci")
        val vault = tmp.resolve("vault")
        Files.createDirectories(vault)
        Files.writeString(vault.resolve("a.md"), "# A\n\nsee [[missing-note]]\n")
        val cfgFile = tmp.resolve("config.json")
        Files.writeString(cfgFile, block!!.replace("‹path›", vault.toString()))
        val config = SvodConfig.loadOrThrowValidated(cfgFile)
        // the engine creates the git repo on first open; lint itself needs one
        dev.svod.engine.core.SvodEngine.open(
            vault, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
            dev.svod.engine.security.SecretScanner(config.secretScanning),
        ).close()
        val (lines, code) = lintReport(config, 180, json = true)
        assertEquals(1, code, lines.toString())
        assertTrue("\"check\":\"broken-link\"" in lines.single(), lines.toString())
        assertTrue(workflow.contains("\"embedder\"") && workflow.contains("none"), "the workflow writes the same minimal config")
        assertTrue(hook.contains("\"embedder\"") && hook.contains("none"), "the hook writes the same minimal config")
    }

    @Test
    fun `the hook is safe to run on the engine's own vault and never lints the working tree`() {
        assertTrue(".svod/lock" in hook, "the hook must test for .svod/lock")
        assertTrue(Regex("""\.svod/lock[^\n]*\n[^\n]*exit 0""").containsMatchIn(hook) ||
            Regex("""\.svod/lock[^\n]*\n[^\n]*\n[^\n]*exit 0""").containsMatchIn(hook), "the hook must exit 0 when .svod/lock exists")
        assertTrue("git clone" in hook && "--no-hardlinks" in hook, "the hook must lint a temporary git clone")
        assertTrue("mktemp -d" in hook && "trap" in hook, "the hook must clean its temporary clone up")
        assertTrue("--no-verify" in hook, "the hook must document the --no-verify bypass")
        assertTrue("exit 2" in hook || "-eq 2" in hook || "= 2" in hook, "the hook must treat exit 2 as failure")
    }

    @Test
    fun `the page explains where audit-verify runs`() {
        listOf("GitHub Actions", "Pre-push hook", "Audit chain on the engine host", "What fails the check").forEach {
            section(page, it, PAGE)
        }
        val audit = section(page, "Audit chain on the engine host", PAGE)
        assertTrue(".svod/" in audit && "gitignore" in audit.lowercase(), "the audit section must explain that .svod/ is gitignored")
        assertTrue("audit-verify" in audit && "cron" in audit.lowercase(), "the audit section must show a scheduled audit-verify")
    }

    @Test
    fun `the workflow downloads a release asset the README lists`() {
        val asset = "svod-engine-linux-x64"
        assertTrue(asset in workflow, "the workflow must download $asset")
        val readme = read("README.md")
        assertTrue(asset in section(readme, "Native binary", "README", level = "### "), "README '### Native binary' must list $asset")
    }

    @Test
    fun `relative links resolve and the page is linked`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("../README.md#troubleshooting", "compliance-controls.md", "use-case-coding-agent-team.md").forEach { f ->
            assertTrue(f in targets, "$PAGE must link $f")
        }
        val broken = mutableListOf<String>()
        val anchorCache = mutableMapOf<Path, Set<String>>()
        targets.forEach { target ->
            val file = target.substringBefore('#')
            val anchor = target.substringAfter('#', "")
            val resolved = docsDir.resolve(file).normalize()
            if (!Files.exists(resolved)) {
                broken += "$target (no file)"
            } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorCache.getOrPut(resolved) { anchorsOf(resolved) }) {
                broken += "$target (no heading '#$anchor')"
            }
        }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")

        assertTrue(LINK_FROM_ROOT in section(read("README.md"), "Troubleshooting", "README", level = "### "), "README '### Troubleshooting' must link $LINK_FROM_ROOT")
        assertTrue(LINK_FROM_ROOT in section(read("llms.txt"), "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val examples = read("examples/README.md")
        assertTrue("](vault-ci/README.md)" in examples && "](../docs/vault-ci.md)" in examples, "examples/README.md must link the recipe")
        assertTrue("](../../docs/vault-ci.md)" in read("examples/vault-ci/README.md"), "examples/vault-ci/README.md must link the page")
    }
}
