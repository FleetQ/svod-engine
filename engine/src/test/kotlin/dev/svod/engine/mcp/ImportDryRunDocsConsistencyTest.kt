package dev.svod.engine.mcp

import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The migration pages and the README import rows mention `--dry-run`, only for commands that take it. */
class ImportDryRunDocsConsistencyTest {

    private val repoRoot: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
        .toAbsolutePath().parent

    private fun read(rel: String) = Files.readString(repoRoot.resolve(rel))

    private val command = Regex("""svod-engine\s+(import(?:-[a-z0-9]+)*)""")

    /** The import commands whose usage line lists `[--dry-run]`. */
    private val withDryRun: Set<String> by lazy {
        usageText().lines().map { it.trim() }
            .filter { command.containsMatchIn(it) && it.startsWith("svod-engine import") && "[--dry-run]" in it }
            .map { command.find(it)!!.groupValues[1] }
            .toSet()
    }

    private fun checkCommands(where: String, text: String) {
        text.lines().filter { "--dry-run" in it }.forEach { line ->
            command.findAll(line).forEach {
                assertTrue(it.groupValues[1] in withDryRun, "$where shows --dry-run for `${it.groupValues[1]}`: $line")
            }
        }
    }

    @Test
    fun `every migration page and the Obsidian page mention --dry-run`() {
        val pages = Files.list(repoRoot.resolve("docs")).use { s ->
            s.map { it.fileName.toString() }.filter { it.startsWith("migrate-from-") && it.endsWith(".md") }.toList()
        }.sorted() + "obsidian.md"
        assertTrue(pages.size >= 10, pages.toString())
        for (page in pages) {
            val text = read("docs/$page")
            assertTrue("--dry-run" in text, "docs/$page does not mention --dry-run")
            val shown = text.lines().filter { "--dry-run" in it && command.containsMatchIn(it) }
            assertTrue(shown.isNotEmpty(), "docs/$page shows no import command with --dry-run")
            checkCommands("docs/$page", text)
        }
    }

    @Test
    fun `the README import rows mention --dry-run`() {
        val rows = read("README.md").lines().filter { Regex("""^\| \*\*[^|*]*import[^|*]*\*\*""").containsMatchIn(it) }
        assertEquals(7, rows.size, rows.joinToString("\n"))
        rows.forEach { assertTrue("--dry-run" in it, "README row does not mention --dry-run: $it") }
        checkCommands("README.md", rows.joinToString("\n"))
    }
}
