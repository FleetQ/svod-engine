package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.parseCommand
import dev.svod.engine.lintReport
import dev.svod.engine.usageText
import kotlinx.coroutines.cancel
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
    fun `the page explains the opt-in approval check`() {
        assertTrue("--require-approved" in page, "$PAGE must name --require-approved")
        assertTrue("`unapproved`" in page, "$PAGE must name the unapproved check")
        assertTrue("unapproved" in VaultLint.Kind.entries.map { VaultLint.label(it) }, "unapproved is not a VaultLint label")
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
        Files.writeString(cfgFile, block.replace("‹path›", vault.toString()))
        val config = SvodConfig.loadOrThrowValidated(cfgFile)
        // the engine creates the git repo on first open; lint itself needs one
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            dev.svod.engine.core.SvodEngine.open(vault, scope, dev.svod.engine.security.SecretScanner(config.secretScanning)).close()
        } finally {
            scope.cancel()
        }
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
        assertTrue(Regex("""(?m)^FAIL_CHECKS=""").containsMatchIn(hook), "the hook must keep its fail list in FAIL_CHECKS")
        assertTrue(Regex("""(?m)^\s*FAIL_CHECKS:""").containsMatchIn(workflow), "the workflow must keep its fail list in FAIL_CHECKS")
    }

    private fun run(dir: Path, env: Map<String, String>, stdin: String, vararg cmd: String): Pair<Int, String> {
        val pb = ProcessBuilder(*cmd).directory(dir.toFile()).redirectErrorStream(true)
        pb.environment().putAll(GIT_ENV + env)
        val p = pb.start()
        p.outputStream.use { it.write(stdin.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS), "${cmd.toList()} timed out")
        return p.exitValue() to out
    }

    private fun git(repo: Path, vararg args: String): String {
        val (code, out) = run(repo, emptyMap(), "", "git", *args)
        assertEquals(0, code, "git ${args.toList()}: $out")
        return out.trim()
    }

    private val GIT_ENV = mapOf(
        "GIT_AUTHOR_NAME" to "t", "GIT_AUTHOR_EMAIL" to "t@example.com",
        "GIT_COMMITTER_NAME" to "t", "GIT_COMMITTER_EMAIL" to "t@example.com",
        // a developer's commit.gpgsign, hooks or templates must not change what the test runs
        "GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_SYSTEM" to "/dev/null",
    )

    // Stands in for svod-engine: reports by what the cloned vault holds, or prints FAKE_OUT and exits FAKE_RC.
    private val FAKE_ENGINE = """
        #!/bin/sh
        vault="${'$'}(dirname "${'$'}2")/vault"
        if [ -n "${'$'}FAKE_RC" ]; then printf '%s' "${'$'}FAKE_OUT"; exit "${'$'}FAKE_RC"; fi
        if [ -e "${'$'}vault/bad.md" ]; then
          echo '{"command":"lint","exitCode":1,"summary":{"total":1},"findings":[{"check":"secret","level":"fail","path":"bad.md","message":"aws-key (line 1)","fix":"rotate"}]}'
          exit 1
        fi
        if [ -e "${'$'}vault/old.md" ]; then
          echo '{"command":"lint","exitCode":1,"summary":{"total":1},"findings":[{"check":"stale","level":"fail","path":"old.md","message":"old","fix":"review"}]}'
          exit 1
        fi
        echo '{"command":"lint","exitCode":0,"summary":{"total":0},"findings":[]}'
        exit 0
    """.trimIndent() + "\n"

    @Test
    fun `the hook lints each pushed commit and fails closed`() {
        val hasTools = try {
            ProcessBuilder("git", "--version").start().waitFor() == 0 && ProcessBuilder("sh", "-c", "true").start().waitFor() == 0
        } catch (e: java.io.IOException) { false }
        org.junit.jupiter.api.Assumptions.assumeTrue(hasTools, "git and sh are needed to run the hook")

        val tmp = Files.createTempDirectory("vault-ci-hook")
        val fake = tmp.resolve("fake-engine")
        Files.writeString(fake, FAKE_ENGINE)
        fake.toFile().setExecutable(true)
        val repo = tmp.resolve("repo")
        Files.createDirectories(repo)
        git(repo, "init", "-q")
        Files.writeString(repo.resolve("good.md"), "# Good\n")
        git(repo, "add", "-A"); git(repo, "commit", "-q", "-m", "base")
        git(repo, "checkout", "-q", "-b", "feature")
        Files.writeString(repo.resolve("bad.md"), "# Bad\n")
        git(repo, "add", "-A"); git(repo, "commit", "-q", "-m", "bad")
        git(repo, "checkout", "-q", "@{-1}")
        git(repo, "checkout", "-q", "-b", "stale")
        Files.writeString(repo.resolve("old.md"), "# Old\n")
        git(repo, "add", "-A"); git(repo, "commit", "-q", "-m", "old")
        git(repo, "checkout", "-q", "@{-1}")
        val head = git(repo, "rev-parse", "HEAD")
        val feature = git(repo, "rev-parse", "feature")
        val stale = git(repo, "rev-parse", "stale")
        val zero = "0".repeat(40)
        val hookPath = repoRoot.resolve("examples/vault-ci/pre-push").toString()
        fun line(ref: String, sha: String) = "refs/heads/$ref $sha refs/heads/$ref $zero\n"
        fun push(stdin: String, env: Map<String, String> = emptyMap()) =
            run(repo, mapOf("SVOD_ENGINE" to fake.toString()) + env, stdin, "sh", hookPath)

        assertEquals(0, push(line("main", head)).first, "a clean commit passes")
        val (badCode, badOut) = push(line("feature", feature))
        assertEquals(1, badCode, "pushing another branch with a secret must fail, even when it is not checked out: $badOut")
        assertTrue("secret" in badOut, badOut)
        assertEquals(1, push(line("main", head) + line("feature", feature)).first, "one bad ref blocks the push")
        val (staleCode, staleOut) = push(line("stale", stale))
        assertEquals(0, staleCode, staleOut)
        assertTrue("warning" in staleOut && "stale" in staleOut, "other findings are printed as warnings: $staleOut")
        assertEquals(0, push("(delete) $zero refs/heads/x $head\n").first, "deleting a remote ref is not linted")

        listOf("2" to "", "3" to "", "137" to "", "1" to "", "0" to "garbage", "1" to "garbage").forEach { (rc, out) ->
            val (code, text) = push(line("main", head), mapOf("FAKE_RC" to rc, "FAKE_OUT" to out))
            assertEquals(1, code, "lint exit $rc with output '$out' must fail the push: $text")
        }

        Files.createDirectories(repo.resolve(".svod"))
        Files.writeString(repo.resolve(".svod/lock"), "")
        assertEquals(0, push(line("feature", feature)).first, "a folder an engine has opened is skipped")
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
