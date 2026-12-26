package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import dev.svod.engine.usageText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/** Keeps docs/project-notes-for-agents.md honest: parameter names, API paths, subcommands and links. */
class ProjectNotesDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

    private val page: String by lazy {
        val path = repoRoot.resolve(PAGE)
        assertTrue(Files.exists(path), "$PAGE does not exist")
        Files.readString(path)
    }

    private fun read(rel: String): String = Files.readString(repoRoot.resolve(rel))

    private companion object {
        const val PAGE = "docs/project-notes-for-agents.md"
    }

    @Test
    fun `the page names the parameters and the limits`() {
        for (name in listOf("`folder`", "`indexRest`", "`mayReplace`", "`files`", "`into`", "`writePaths`", "`requireReview`", "`extract_memories`")) {
            assertTrue(name in page, "$PAGE must name $name")
        }
    }

    @Test
    fun `every App API path on the page is in the contract`() {
        val spec = read("contract/openapi.yaml")
        val paths = Regex("""/api/v1/[a-z0-9/_-]*[a-z0-9_-]""").findAll(page).map { it.value }.toSet()
        assertTrue("/api/v1/memory/clusters" in paths, "$PAGE must name /api/v1/memory/clusters")
        val unknown = paths.filter { "\n  $it:" !in spec }
        assertTrue(unknown.isEmpty(), "$PAGE names App API paths that the contract lacks: $unknown")
    }

    @Test
    fun `every svod-engine subcommand on the page is real`() {
        val words = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""").findAll(page).map { it.groupValues[1] }.toSet()
        assertTrue("lint" in words && "import-jsonl" in words, "$PAGE must name lint and import-jsonl: $words")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run || "svod-engine $it" !in usageText()
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        assertTrue("--code-root" in page && "--review" in page)
    }

    @Test
    fun `relative links resolve and the page is linked from the docs map and llms txt`() {
        val broken = Regex("""\]\(([^)\s]+)\)""").findAll(page).map { it.groupValues[1] }
            .filter { !it.startsWith("http") && !it.startsWith("#") }
            .filter { !Files.exists(repoRoot.resolve("docs").resolve(it.substringBefore('#')).normalize()) }
            .toList()
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        assertTrue("](project-notes-for-agents.md)" in read("docs/README.md"), "docs/README.md must link the page")
        assertTrue("](docs/project-notes-for-agents.md)" in read("llms.txt"), "llms.txt must link the page")
    }
}
