package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every `svod-engine <word>` quoted in code in README, llms.txt and the top-level docs pages must be a real
 * CLI subcommand that the CLI help lists. docs/adr is not scanned: ADRs are historical records.
 */
class CliCommandsDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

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

    private val files: List<Path> by lazy {
        val docs = Files.list(repoRoot.resolve("docs")).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".md") }.sorted().toList()
        }
        listOf(repoRoot.resolve("README.md"), repoRoot.resolve("llms.txt")) + docs
    }

    private val wordsByFile: Map<String, Set<String>> by lazy {
        files.associate { f ->
            val name = repoRoot.relativize(f).toString()
            val text = Files.readString(f)
            name to codeOf(text).flatMap { c -> SUBCOMMAND.findAll(c).map { it.groupValues[1] }.toList() }.toSet()
        }
    }

    private fun pairs() = wordsByFile.flatMap { (file, words) -> words.map { file to it } }

    private companion object {
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
    }

    @Test
    fun `every svod-engine subcommand quoted in README, llms_txt and docs exists in the CLI`() {
        val bad = pairs().filter { (_, w) ->
            val cmd = parseCommand(arrayOf(w))
            cmd is Command.Unknown || cmd is Command.Run
        }.map { "${it.first}:${it.second}" }
        assertTrue(bad.isEmpty(), "quoted svod-engine words that are not CLI subcommands: $bad")
    }

    @Test
    fun `every quoted subcommand is listed in the CLI help`() {
        val usage = usageText()
        val bad = pairs().filter { (_, w) -> "svod-engine $w" !in usage }.map { "${it.first}:${it.second}" }
        assertTrue(bad.isEmpty(), "quoted subcommands missing from usageText(): $bad")
    }

    @Test
    fun `the scan is not vacuous`() {
        val names = wordsByFile.keys
        assertTrue("README.md" in names && "llms.txt" in names, "README.md and llms.txt must be scanned")
        assertTrue(names.count { it.startsWith("docs") } >= 20, "expected at least 20 docs pages, got $names")
        val all = wordsByFile.values.flatten().toSet()
        for (w in listOf("init", "doctor", "lint", "import-mem0", "import-jsonl", "undo-agent", "audit-verify", "review-digest")) {
            assertTrue(w in all, "expected the docs to quote 'svod-engine $w'")
        }
    }
}
