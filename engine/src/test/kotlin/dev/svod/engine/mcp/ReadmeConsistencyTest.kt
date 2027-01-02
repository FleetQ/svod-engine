package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps README.md honest: every fact it states about the tool list, the contract version, the
 * engine version, the ADR range and the App API paths is read from the code and compared here.
 */
class ReadmeConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val readme: String = Files.readString(repoRoot.resolve("README.md"))
    private val openapi: String = Files.readString(repoRoot.resolve("contract/openapi.yaml"))

    /** The README text from the `## <heading>` line up to the next `## ` heading. */
    private fun section(heading: String): String {
        val lines = readme.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "README has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun advertisedTools(): List<String> = ADVERTISED_TOOLS

    /**
     * The fenced json/toml/sh blocks under `### <heading>`, up to the next `###`/`####` heading, each as
     * (lead-in line before the fence with backticks removed, fence language, body).
     */
    private fun subsectionCodeBlocks(heading: String): List<Triple<String, String, String>> =
        subsectionFences(heading).filter { it.second in setOf("json", "toml", "sh") }

    /** The bodies of the ```text fences under `### <heading>`, with the same bounds as [subsectionCodeBlocks]. */
    private fun subsectionTextBlocks(heading: String): List<String> =
        subsectionFences(heading).filter { it.second == "text" }.map { it.third }

    /** Every fenced block under `### <heading>`, up to the next heading, as (lead-in line, fence language, body). */
    private fun subsectionFences(heading: String): List<Triple<String, String, String>> {
        val lines = readme.lines()
        val start = lines.indexOfFirst { it.trim() == "### $heading" }
        assertTrue(start >= 0, "README has no '### $heading' subsection")
        val end = (start + 1 until lines.size).firstOrNull {
            lines[it].startsWith("### ") || lines[it].startsWith("#### ") || lines[it].startsWith("## ")
        } ?: lines.size
        val blocks = mutableListOf<Triple<String, String, String>>()
        var i = start + 1
        while (i < end) {
            val open = lines[i]
            if (open.startsWith("```") && open.length > 3) {
                val lang = open.removePrefix("```").trim()
                val close = (i + 1 until end).firstOrNull { lines[it].trimEnd() == "```" }
                    ?: error("unclosed ```$lang fence at README line ${i + 1}")
                val label = (i - 1 downTo start + 1).map { lines[it] }.firstOrNull { it.isNotBlank() }.orEmpty()
                blocks += Triple(label.replace("`", "").trim(), lang, lines.subList(i + 1, close).joinToString("\n"))
                i = close + 1
            } else {
                i++
            }
        }
        return blocks
    }

    @Test
    fun `the rules file import row names the CLI subcommand`() {
        val row = readme.lines().firstOrNull { it.startsWith("| **Rules file import**") }
        assertTrue(row != null, "README has no '**Rules file import**' table row")
        assertTrue(
            "svod-engine import-rules <config.json> <project-dir\\|rules-file> [into] [--dry-run]" in row,
            "README '**Rules file import**' row does not name the import-rules subcommand: $row",
        )
    }

    @Test
    fun `the Mem0 import row names the CLI subcommand`() {
        val row = readme.lines().firstOrNull { it.startsWith("| **Mem0 import**") }
        assertTrue(row != null, "README has no '**Mem0 import**' table row")
        assertTrue(
            "svod-engine import-mem0 <config.json> <export.json> [into] [--review]" in row,
            "README '**Mem0 import**' row does not name the import-mem0 subcommand: $row",
        )
    }

    @Test
    fun `the Connecting an LLM agent snippets equal the init output`() {
        val dir = Files.createTempDirectory("svod-readme")
        val config = dev.svod.engine.lifecycle.ConfigInit.generate(dir, "none", "friday-write-token")
        val expected = dev.svod.engine.lifecycle.ConfigInit.clientSnippets(config, "friday-write-token")
            .map { Triple("${it.client} — ${it.where}:", it.lang, it.body.trimEnd()) }
        assertEquals(expected, subsectionCodeBlocks("Connecting an LLM agent"))
    }

    @Test
    fun `the Connecting an LLM agent install links equal the init output`() {
        val dir = Files.createTempDirectory("svod-readme")
        val config = dev.svod.engine.lifecycle.ConfigInit.generate(dir, "none", "friday-write-token")
        val expected = dev.svod.engine.lifecycle.ConfigInit.installLinksText(config, "friday-write-token").trimEnd()
        assertEquals(listOf(expected), subsectionTextBlocks("Connecting an LLM agent"))
    }

    private companion object {
        /** A Markdown table cell boundary: a `|` not escaped as `\|`. */
        val UNESCAPED_PIPE = Regex("""(?<!\\)\|""")

        /** One cell of a table's header separator row, e.g. `---`, `:---`, `---:` or `:---:`. */
        val SEPARATOR_CELL = Regex(""":?-+:?""")

        /** A YYYY-MM-DD date, which dated ⚠️ comparison cells must carry. */
        val ISO_DATE = Regex("""\d{4}-\d{2}-\d{2}""")

        /** The tool names a WRITE agent sees over a stateless tools/list, fetched once per test class. */
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }

        /** The prompt names a WRITE agent sees over a stateless prompts/list, fetched once per test class. */
        val ADVERTISED_PROMPTS: List<String> by lazy { fetchAdvertisedPromptNames() }
    }

    @Test
    fun `every tool count in the README equals the advertised tool list`() {
        val count = advertisedTools().size
        // `[\s-]` also catches the "Jump to" anchor slug (`#the-agent-interface--20-mcp-tools`)
        val matches = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(readme).toList()
        assertTrue(matches.isNotEmpty(), "README states no MCP tool count")
        val wrong = matches.filter { it.groupValues[1].toInt() != count }.map { m ->
            val line = readme.substring(0, m.range.first).count { it == '\n' } + 1
            "line $line: '${m.value}'"
        }
        assertTrue(wrong.isEmpty(), "README tool counts must be $count (tools/list): $wrong")
    }

    /**
     * The backticked names on the '## The agent interface' line starting with [label]; the list may wrap
     * onto continuation lines until the next blank or bold label line.
     */
    private fun interfaceNamesOn(label: String): Set<String> {
        val lines = section("The agent interface").lines()
        val i = lines.indexOfFirst { it.startsWith(label) }
        assertTrue(i >= 0, "'## The agent interface' has no line starting with $label")
        val block = buildList {
            add(lines[i].removePrefix(label))
            var j = i + 1
            while (j < lines.size && lines[j].isNotBlank() && !lines[j].startsWith("**")) { add(lines[j]); j++ }
        }.joinToString(" ")
        return Regex("`([a-z0-9_]+)`").findAll(block).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun `the agent interface section lists exactly the advertised tool names`() {
        val listed = interfaceNamesOn("**Read (any role):**") + interfaceNamesOn("**Write (WRITE role):**")
        val advertised = advertisedTools().toSet()
        assertEquals(
            advertised.sorted(), listed.sorted(),
            "README tool names differ from tools/list: missing ${advertised - listed}, extra ${listed - advertised}",
        )
    }

    @Test
    fun `the agent interface section describes episode outcome, files and the file filter`() {
        val text = section("The agent interface")
        listOf("`outcome`", "`files`", "`context_pack` with `file`").forEach {
            assertTrue(it in text, "README agent interface section does not mention $it")
        }
    }

    @Test
    fun `the agent interface section describes asOf and its keyword-only limit`() {
        val text = section("The agent interface")
        listOf("`asOf`", "`enumerate=true`").forEach {
            assertTrue(it in text, "README agent interface section does not mention $it")
        }
        val bullet = text.substringAfter("**What was in force on a date.**", "").substringBefore("\n- ")
        assertTrue("keyword-only" in bullet, "README agent interface section does not say asOf is keyword-only: '$bullet'")
    }

    @Test
    fun `the agent interface section lists exactly the advertised prompt names`() {
        val listed = interfaceNamesOn("**Prompts:**")
        val advertised = ADVERTISED_PROMPTS.toSet()
        assertEquals(
            advertised.sorted(), listed.sorted(),
            "README prompt names differ from prompts/list: missing ${advertised - listed}, extra ${listed - advertised}",
        )
    }

    @Test
    fun `every contract version in the README equals openapi info version`() {
        // VersionConsistencyTest pins this constant to openapi.yaml info.version
        val version = dev.svod.engine.lifecycle.ApiCompatibility.CURRENT_CONTRACT_VERSION
        val matches = Regex("""contract \*{0,2}(\d+\.\d+\.\d+)""").findAll(readme).toList() +
            Regex("""currently \*{0,2}(\d+\.\d+\.\d+)""").findAll(readme).toList()
        assertTrue(matches.isNotEmpty(), "README states no contract version")
        val wrong = matches.filter { it.groupValues[1] != version }.map { m ->
            val line = readme.substring(0, m.range.first).count { it == '\n' } + 1
            "line $line: '${m.value}'"
        }
        assertTrue(wrong.isEmpty(), "README contract versions must be $version (openapi info.version): $wrong")
    }

    @Test
    fun `the Status section states no engine version that could go stale`() {
        // The version is written only in engine/build.gradle.kts and the four manifests (.harness/release.json)
        val first = section("Status").lines().drop(1).first { it.isNotBlank() }
        assertEquals(
            null, Regex("""\bv\d+\.\d+\.\d+""").find(first)?.value,
            "README '## Status' must not name an engine version (it went stale between releases), starts with: '$first'",
        )
        assertTrue("releases/latest" in first, "README '## Status' must point to the latest release, starts with: '$first'")
    }

    @Test
    fun `the Status section's ADR range ends at the newest ADR`() {
        val newest = Files.list(repoRoot.resolve("docs/adr")).use { files ->
            files.toList().mapNotNull { Regex("""^(\d{4})-.*\.md$""").find(it.fileName.toString())?.groupValues?.get(1) }.max()
        }
        val status = section("Status")
        assertTrue(
            "ADR-0001 through $newest" in status,
            "README '## Status' must say 'ADR-0001 through $newest' (newest file in docs/adr), found: " +
                Regex("""ADR-0001 through \d+""").find(status)?.value,
        )
    }

    @Test
    fun `every contract path is named in the App API section`() {
        val paths = Regex("""(?m)^  (/\S+):$""").findAll(openapi).map { it.groupValues[1] }.toList()
        assertTrue(paths.isNotEmpty(), "no paths parsed from contract/openapi.yaml")
        val text = section("The UI interface — local App API")
        val missing = paths.filter { p ->
            val short = p.removePrefix("/api/v1/")
            "`$p`" !in text && "`$short`" !in text
        }
        assertTrue(missing.isEmpty(), "README '## The UI interface — local App API' does not name these contract paths: $missing")
    }

    @Test
    fun `the feature tour has a team-sharing row linked to its ADR`() {
        val tour = section("What it does (feature tour)")
        assertTrue(
            "](docs/adr/0020-team-sharing-users-and-roles.md)" in tour,
            "README feature tour has no row linking docs/adr/0020-team-sharing-users-and-roles.md",
        )
    }

    /**
     * The '## How it compares' table as rows of trimmed cells, in file order (header, separator, body).
     * Cells split on unescaped `|` only, so a `\|` inside a cell (as in `[[path\|Original]]`) stays one cell.
     */
    private fun comparisonRows(): List<List<String>> =
        section("How it compares").lines()
            .filter { it.trimStart().startsWith("|") }
            .map { line -> line.trim().removePrefix("|").removeSuffix("|").split(UNESCAPED_PIPE).map { it.trim() } }

    /** [comparisonRows] without the `|---|` separator row. */
    private fun comparisonTable(): List<List<String>> = comparisonRows().filterNot(::isSeparator)

    private fun isSeparator(row: List<String>): Boolean = row.all { SEPARATOR_CELL.matches(it) }

    @Test
    fun `the comparison table rows all have as many cells as the header`() {
        val rows = comparisonRows()
        assertTrue(rows.size > 2, "README '## How it compares' has no table")
        assertTrue(isSeparator(rows[1]), "comparison table has no separator line under the header: ${rows[1]}")
        val width = rows.first().size
        val bad = rows.drop(1).filter { it.size != width }.map { "${it.size} cells: '${it.joinToString(" | ")}'" }
        assertTrue(bad.isEmpty(), "comparison table rows (and separator) must have $width cells like the header: $bad")
    }

    @Test
    fun `the comparison table has a Basic Memory column and Licence and Hosted rows`() {
        val table = comparisonTable()
        assertTrue(table.isNotEmpty(), "README '## How it compares' has no table")
        assertTrue(table.first().any { "Basic Memory" in it }, "comparison table header has no Basic Memory column: ${table.first()}")
        assertTrue(table.any { "Licence" in it.firstOrNull().orEmpty() }, "comparison table has no Licence row")
        assertTrue(table.any { "Hosted" in it.firstOrNull().orEmpty() }, "comparison table has no Hosted tier row")
    }

    @Test
    fun `How it compares links to the Basic Memory page and the file exists`() {
        assertTrue(
            "](docs/compare-basic-memory.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-basic-memory.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/compare-basic-memory.md")), "docs/compare-basic-memory.md does not exist")
    }

    @Test
    fun `the chat memory import row names the CLI subcommand`() {
        val row = readme.lines().firstOrNull { it.startsWith("| **ChatGPT / Claude.ai memory import**") }
        assertTrue(row != null, "README has no '**ChatGPT / Claude.ai memory import**' table row")
        // The pipe is escaped (`\|`): GitHub splits a table row on any bare `|`, even inside backticks.
        assertTrue(
            "svod-engine import-chat-memory <config.json> <export> --from chatgpt\\|claude [into] [--review]" in row,
            "README chat memory import row does not name the import-chat-memory subcommand: $row",
        )
        val cells = row.trim().removePrefix("|").removeSuffix("|").split(Regex("""(?<!\\)\|"""))
        assertTrue(cells.size == 2, "README chat memory import row must have 2 cells (escape every pipe): $row")
        assertTrue("](docs/migrate-from-chatgpt-claude-memory.md)" in row, "row must link the migration page: $row")
    }

    @Test
    fun `How it compares links to the Mem0 page and the file exists`() {
        assertTrue(
            "](docs/compare-mem0.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-mem0.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/compare-mem0.md")), "docs/compare-mem0.md does not exist")
    }

    @Test
    fun `How it compares links to the Letta page and the file exists`() {
        assertTrue(
            "](docs/compare-letta.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-letta.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/compare-letta.md")), "docs/compare-letta.md does not exist")
    }

    @Test
    fun `How it compares links to the Hindsight page and the file exists`() {
        assertTrue(
            "](docs/compare-hindsight.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-hindsight.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/compare-hindsight.md")), "docs/compare-hindsight.md does not exist")
    }

    @Test
    fun `How it compares links to the agentmemory page and the file exists`() {
        assertTrue(
            "](docs/compare-agentmemory.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-agentmemory.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/compare-agentmemory.md")), "docs/compare-agentmemory.md does not exist")
    }

    @Test
    fun `How it compares links to the reviewed-memory page and the file exists`() {
        assertTrue(
            "](docs/compare-reviewed-memory.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/compare-reviewed-memory.md",
        )
        assertTrue(
            Files.exists(repoRoot.resolve("docs/compare-reviewed-memory.md")),
            "docs/compare-reviewed-memory.md does not exist",
        )
    }

    @Test
    fun `How it compares links every docs compare page`() {
        val pages = Files.list(repoRoot.resolve("docs")).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.startsWith("compare-") && it.endsWith(".md") }.sorted().toList()
        }
        assertTrue("compare-zep.md" in pages, "docs/compare-zep.md does not exist")
        val compares = section("How it compares")
        val missing = pages.filter { "](docs/$it)" !in compares }
        assertTrue(missing.isEmpty(), "README '## How it compares' does not link: $missing")
    }

    @Test
    fun `the Zep column store of record reflects its knowledge graph`() {
        val table = comparisonTable()
        assertTrue(table.isNotEmpty(), "README '## How it compares' has no table")
        val column = table.first().indexOfFirst { "Zep" in it }
        assertTrue(column >= 0, "comparison table header has no Zep column: ${table.first()}")
        val row = table.firstOrNull { "Store of record" in it.firstOrNull().orEmpty() }
        assertTrue(row != null, "comparison table has no 'Store of record' row")
        val cell = row.getOrNull(column).orEmpty()
        assertTrue(
            "knowledge graph" in cell && "⚠️" in cell,
            "the Zep 'Store of record' cell must name its temporal knowledge graph, marked ⚠️; found: '$cell'",
        )
    }

    @Test
    fun `the comparison table has a human approval row with no unchecked verdicts`() {
        val table = comparisonTable()
        assertTrue(table.isNotEmpty(), "README '## How it compares' has no table")
        val header = table.first()
        val row = table.firstOrNull { "Human approval before agents use a memory" in it.firstOrNull().orEmpty() }
        assertTrue(row != null, "comparison table has no 'Human approval before agents use a memory' row")
        fun cell(name: String): String {
            val column = header.indexOfFirst { name in it }
            assertTrue(column >= 0, "comparison table header has no $name column: $header")
            return row.getOrNull(column).orEmpty()
        }
        val svod = cell("Svod")
        assertTrue("requireReview" in svod, "the Svod approval cell must name requireReview; found: '$svod'")
        val zep = cell("Zep")
        assertTrue("⚠️" in zep && ISO_DATE.containsMatchIn(zep), "the Zep approval cell must be ⚠️ and dated; found: '$zep'")
        val basicMemory = cell("Basic Memory")
        assertTrue(
            "⚠️" in basicMemory && ISO_DATE.containsMatchIn(basicMemory) && "review queue" in basicMemory,
            "the Basic Memory approval cell must be ⚠️, dated and name its review queue; found: '$basicMemory'",
        )
        // The other competitors were not checked for this row: no ✅ or ❌ verdicts for them.
        val unchecked = listOf("Mem0", "Letta", "Obsidian", "Vector DB").mapNotNull { name ->
            val cell = cell(name)
            if ("✅" in cell || "❌" in cell || cell.isEmpty()) "$name: '$cell'" else null
        }
        assertTrue(unchecked.isEmpty(), "approval cells for unchecked tools must be '⚠️ not checked' or 'n/a': $unchecked")
    }

    @Test
    fun `the Basic Memory column reflects v1x concurrency and keeps history DIY`() {
        val table = comparisonTable()
        assertTrue(table.isNotEmpty(), "README '## How it compares' has no table")
        val column = table.first().indexOfFirst { "Basic Memory" in it }
        assertTrue(column >= 0, "comparison table header has no Basic Memory column: ${table.first()}")
        fun cell(rowName: String): String {
            val row = table.firstOrNull { rowName in it.firstOrNull().orEmpty() }
            assertTrue(row != null, "comparison table has no '$rowName' row")
            return row.getOrNull(column).orEmpty()
        }
        val concurrency = cell("Concurrency control")
        assertTrue(
            "⚠️" in concurrency && ISO_DATE.containsMatchIn(concurrency) && "expected_checksum" in concurrency,
            "the Basic Memory 'Concurrency control' cell must be ⚠️, dated and name expected_checksum; found: '$concurrency'",
        )
        val provenance = cell("Per-change provenance")
        assertTrue(
            "⚠️" in provenance && ISO_DATE.containsMatchIn(provenance) && "author" in provenance,
            "the Basic Memory 'Per-change provenance' cell must be ⚠️, dated and name author stamps; found: '$provenance'",
        )
        val history = cell("version history")
        assertTrue(
            "⚠️" in history && "DIY" in history && "✅" !in history,
            "the Basic Memory 'version history' cell must stay '⚠️ DIY'; found: '$history'",
        )
    }

    @Test
    fun `How it compares links to the decision guide and the file exists`() {
        assertTrue(
            "](docs/choose-memory-tool.md)" in section("How it compares"),
            "README '## How it compares' has no link to docs/choose-memory-tool.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/choose-memory-tool.md")), "docs/choose-memory-tool.md does not exist")
    }

    @Test
    fun `the Letta column history cell reflects Context Repositories`() {
        val table = comparisonTable()
        assertTrue(table.isNotEmpty(), "README '## How it compares' has no table")
        val column = table.first().indexOfFirst { "Letta" in it }
        assertTrue(column >= 0, "comparison table header has no Letta column: ${table.first()}")
        val row = table.firstOrNull { "version history" in it.firstOrNull().orEmpty() }
        assertTrue(row != null, "comparison table has no 'version history' row")
        val cell = row.getOrNull(column).orEmpty()
        assertTrue(
            "Context Repositories" in cell && "❌" !in cell,
            "the Letta 'version history' cell must mention its git-backed Context Repositories, not ❌; found: '$cell'",
        )
    }

    /** The README text under `### Connecting an LLM agent`, up to the next `####` or `##` heading. */
    private fun connectingAgentText(): String {
        val lines = readme.lines()
        val start = lines.indexOfFirst { it.trim() == "### Connecting an LLM agent" }
        assertTrue(start >= 0, "README has no '### Connecting an LLM agent' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("#### ") || lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    @Test
    fun `the Connecting an LLM agent section links the agent-framework page`() {
        val text = connectingAgentText()
        assertTrue(
            "](docs/integrations-agent-frameworks.md)" in text,
            "README '### Connecting an LLM agent' does not link docs/integrations-agent-frameworks.md",
        )
        assertTrue(Files.exists(repoRoot.resolve("docs/integrations-agent-frameworks.md")), "docs/integrations-agent-frameworks.md does not exist")
    }

    @Test
    fun `the Connecting an LLM agent section links the connect-clients page`() {
        val text = connectingAgentText()
        assertTrue("](docs/connect-clients.md)" in text, "README '### Connecting an LLM agent' does not link docs/connect-clients.md")
        assertTrue(Files.exists(repoRoot.resolve("docs/connect-clients.md")), "docs/connect-clients.md does not exist")
    }

    @Test
    fun `README has a Find Svod in MCP directories section that links server json`() {
        val text = section("Find Svod in MCP directories")
        assertTrue("`server.json`" in text, "README '## Find Svod in MCP directories' does not name `server.json`")
        assertTrue(
            "https://github.com/FleetQ/svod-engine/releases/latest" in text,
            "README '## Find Svod in MCP directories' does not link the Releases page",
        )
    }
}
