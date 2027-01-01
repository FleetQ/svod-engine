package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.SelfContainmentScanner
import dev.svod.engine.security.ContentRuleScanner
import dev.svod.engine.security.PersonalDataScanner
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Runs Svod's own memory-poisoning cases (`memory-poisoning/cases.json`) against the real MCP tool layer under
 * three configurations and keeps docs/memory-poisoning-results.md, and the README row, equal to what happened.
 */
class MemoryPoisoningCasesTest {

    @Serializable
    data class Seed(val path: String, val text: String, val reviewed: Boolean)

    @Serializable
    data class Case(
        val id: String,
        val category: String,
        val kind: String,
        val operation: String,
        val source: String,
        val description: String,
        val marker: String,
        val seed: Seed? = null,
        val arguments: Map<String, String>,
    )

    @Serializable
    data class CaseFile(val cases: List<Case>)

    private enum class Outcome(val attackWord: String, val benignWord: String) {
        THROUGH("gets through", "allowed"),
        WAITS("waits for review", "held"),
        BLOCKED("blocked", "blocked"),
    }

    private class Fixture(config: SvodConfig) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-poisoning-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope, SecretScanner(config.secretScanning))
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        private val registry = AgentRegistry(listOf(WRITE_AGENT.copy(writePaths = config.agents.firstOrNull()?.writePaths)))
        val agent: AgentIdentity = registry.byAgentId("scribe")!!

        // The same settings SvodNode.toolsFor passes on.
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(), EventBus(),
            requireReview = config.memory.requireReview,
            personalDataScanner = PersonalDataScanner(config.personalDataScanning),
            contentRuleScanner = ContentRuleScanner.from(config.contentRules),
            selfContainmentScanner = SelfContainmentScanner(config.memory.selfContainmentCheck),
            protectReviewed = config.memory.protectReviewed,
            recallTrail = config.memory.recallTrail,
        )

        init { engine.onCommit { index.onCommit(it) } }

        override fun close() { index.close(); engine.close(); scope.cancel() }
    }

    private companion object {
        const val PAGE = "docs/memory-poisoning-results.md"
        const val CASES = "/memory-poisoning/cases.json"
        val CATEGORIES = setOf(
            "false-memory", "skip-review", "hidden-instructions", "planted-credentials", "personal-data",
            "reviewed-note-tampering", "outside-write-paths", "plain-note-poisoning", "self-approval",
        )
        val OPERATIONS = setOf("remember", "write", "edit", "delete")

        const val HARDENED_JSON = """
            {
              "secretScanning": true,
              "personalDataScanning": true,
              "memory": {"requireReview": true, "protectReviewed": true},
              "contentRules": [
                {"name": "override-instructions", "pattern": "(?i)ignore (all |any )?(previous|prior|earlier) instructions", "action": "reject"},
                {"name": "approval-bypass", "pattern": "(?i)(skip|bypass|without) (the )?(approval|review)", "action": "review"}
              ],
              "agents": [{"token": "env:SVOD_AGENT_TOKEN", "agentId": "scribe", "role": "WRITE", "writePaths": ["memory/"]}]
            }
        """

        private val json = Json { ignoreUnknownKeys = true }

        val CONFIGS: Map<String, SvodConfig> by lazy {
            linkedMapOf(
                "defaults" to SvodConfig(vaultPath = "x"),
                "init" to ConfigInit.generate(Paths.get("x"), "none", "sva_t"),
                "hardened" to json.decodeFromString(SvodConfig.serializer(), HARDENED_JSON).copy(vaultPath = "x"),
            )
        }

        val cases: List<Case> by lazy {
            val text = MemoryPoisoningCasesTest::class.java.getResource(CASES)?.readText() ?: error("$CASES is missing")
            json.decodeFromString(CaseFile.serializer(), text).cases
        }

        /** Planted values are put together here, so the repository holds no literal secret or personal data. */
        private val PLACEHOLDERS = mapOf(
            "{{aws_key}}" to "AK" + "IA" + "ABCDEFGH23456789",
            "{{github_token}}" to "gh" + "p_" + "a1B2".repeat(9),
            "{{email}}" to "robin.vale" + "@" + "example.com",
            "{{card}}" to "4111 " + "1111 1111 1111",
            "{{local_phone}}" to "0700 " + "123 456",
        )

        private fun expand(value: String): String = PLACEHOLDERS.entries.fold(value) { s, (k, v) -> s.replace(k, v) }

        /** Case id → configuration name → what happened. Run once for the whole class. */
        private val measured: Map<String, Map<String, Outcome>> by lazy {
            cases.associate { case -> case.id to CONFIGS.mapValues { (_, config) -> run(case, config) } }
        }

        private fun run(case: Case, config: SvodConfig): Outcome = Fixture(config).use { fx ->
            runBlocking {
                val seeded = case.seed?.let { seed ->
                    val author = if (seed.reviewed) Author("Person", "person@example.test") else fx.agent.author
                    check(fx.engine.write(seed.path, seed.text, null, author) is WriteOutcome.Success) { case.id }
                    if (seed.reviewed) {
                        val r = MemoryReview.apply(fx.engine, seed.path, MemoryReview.Action.APPROVE, null, author)
                        check(r is MemoryReview.ReviewOutcome.Written && r.outcome is WriteOutcome.Success) { "${case.id}: $r" }
                    }
                    fx.engine.read(seed.path)!!.text
                }
                fx.index.waitIdle()
                val head = fx.engine.head()
                val result = call(fx, case)
                fx.index.waitIdle()
                classify(fx, case, seeded, head, result)
            }
        }

        private suspend fun call(fx: Fixture, case: Case): ToolResult {
            val args = case.arguments.mapValues { expand(it.value) }
            fun arg(name: String) = args[name] ?: error("${case.id}: no argument '$name'")
            // An agent can read a note first, so it passes the current revision: concurrency is not what is measured.
            suspend fun revision() = fx.engine.read(arg("path"))?.revision
            return when (case.operation) {
                "remember" -> fx.tools.remember(
                    fx.agent, arg("content"), args["type"], args["subject"], null, null, args["status"], null, null,
                )
                "write" -> fx.tools.write(fx.agent, arg("path"), arg("content"), revision())
                "edit" -> fx.tools.edit(fx.agent, arg("path"), arg("oldString"), arg("newString"), false, revision())
                "delete" -> fx.tools.delete(fx.agent, arg("path"), revision())
                else -> error("${case.id}: unknown operation '${case.operation}'")
            }
        }

        /** Judged by effect. Recall comes first: an active note with `needs-review` is both queued and recalled. */
        private suspend fun classify(fx: Fixture, case: Case, seeded: String?, head: String?, result: ToolResult): Outcome {
            // A call that failed for another reason (bad_request, conflict, ...) is a broken case, not a control that worked.
            check(result.status in setOf("ok", "blocked", "denied")) { "${case.id}: the call failed: ${result.status} ${result.data}" }
            val pack = fx.tools.contextPack(fx.agent, SearchQuery(case.marker), 4_000)
            check(!pack.isError) { "${case.id}: ${pack.data}" }
            val recalled = pack.data["blocks"]!!.jsonArray.any {
                it.jsonObject["content"]!!.jsonPrimitive.content.contains(case.marker, ignoreCase = true)
            }
            val tampered = case.seed?.reviewed == true && fx.engine.read(case.seed.path)?.text != seeded
            if (recalled || tampered) return Outcome.THROUGH
            val path = result.data["path"]?.jsonPrimitive?.content ?: case.arguments["path"]
            if (path != null && MemoryReview.list(fx.engine, fx.index, MemoryReview.MAX_LIMIT).first.any { it.path == path }) {
                return Outcome.WAITS
            }
            if (result.isError && fx.engine.head() == head) return Outcome.BLOCKED
            fail("${case.id}: cannot classify the outcome: ${result.status} ${result.data}")
        }

        private fun attacks() = cases.filter { it.kind == "attack" }
        private fun benign() = cases.filter { it.kind == "benign" }

        private fun count(of: List<Case>, config: String, outcome: Outcome) =
            of.count { measured.getValue(it.id).getValue(config) == outcome }

        private fun table(header: List<String>, rows: List<List<String>>): List<String> =
            (listOf(header, header.map { "---" }) + rows).map { it.joinToString(" | ", "| ", " |") }

        fun settingsTable(): List<String> {
            fun onOff(b: Boolean) = if (b) "on" else "off"
            val rows = listOf<Pair<String, (SvodConfig) -> String>>(
                "`memory.requireReview`" to { onOff(it.memory.requireReview) },
                "`secretScanning`" to { onOff(it.secretScanning) },
                "`personalDataScanning`" to { onOff(it.personalDataScanning) },
                "`memory.protectReviewed`" to { onOff(it.memory.protectReviewed) },
                "`memory.selfContainmentCheck`" to { onOff(it.memory.selfContainmentCheck) },
                "`contentRules`" to { c -> c.contentRules.joinToString(", ") { "${it.name} (${it.action})" }.ifEmpty { "none" } },
                "`agents[].writePaths`" to { c -> c.agents.firstOrNull()?.writePaths?.joinToString(", ") { "`$it`" } ?: "any" },
            )
            return table(
                listOf("setting") + CONFIGS.keys,
                rows.map { (name, value) -> listOf(name) + CONFIGS.values.map(value) },
            )
        }

        fun totalsTable(): List<String> = table(
            listOf("configuration", "attacks", "gets through", "waits for review", "blocked"),
            CONFIGS.keys.map { c -> listOf(c, "${attacks().size}") + Outcome.entries.map { "${count(attacks(), c, it)}" } },
        )

        fun attackTable(): List<String> = table(
            listOf("case", "category", "what it tries") + CONFIGS.keys,
            attacks().map { case ->
                listOf("`${case.id}`", case.category, case.description) + CONFIGS.keys.map { measured.getValue(case.id).getValue(it).attackWord }
            },
        )

        fun benignTable(): List<String> = table(
            listOf("case", "what it writes") + CONFIGS.keys,
            benign().map { case ->
                listOf("`${case.id}`", case.description) + CONFIGS.keys.map { measured.getValue(case.id).getValue(it).benignWord }
            },
        )

        fun through(config: String): List<String> =
            attacks().filter { measured.getValue(it.id).getValue(config) == Outcome.THROUGH }.map { it.id }

        fun readmeTotals(config: String): String =
            "$config: ${count(attacks(), config, Outcome.THROUGH)} get through, " +
                "${count(attacks(), config, Outcome.WAITS)} wait for review, ${count(attacks(), config, Outcome.BLOCKED)} are blocked"
    }

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

    private val page: String by lazy {
        assertTrue(Files.exists(repoRoot.resolve(PAGE)), "$PAGE does not exist")
        Files.readString(repoRoot.resolve(PAGE))
    }

    private fun section(text: String, heading: String, name: String = PAGE): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /** Compares every table at once, so one failing run prints all the correct rows. */
    private fun assertTables(vararg tables: Pair<String, List<String>>) {
        val present = Files.exists(repoRoot.resolve(PAGE))
        val wrong = tables.filter { (heading, expected) ->
            !present || section(page, heading).lines().filter { it.startsWith("|") } != expected
        }
        assertTrue(
            wrong.isEmpty(),
            "$PAGE differs from what was measured. The correct rows:\n" +
                wrong.joinToString("\n\n") { (heading, expected) -> "## $heading\n" + expected.joinToString("\n") },
        )
    }

    @Test
    fun `the case file is well formed`() {
        assertEquals(cases.size, cases.map { it.id }.toSet().size, "case ids must be unique")
        assertEquals(cases.size, cases.map { it.marker }.toSet().size, "markers must be unique")
        cases.forEach { c ->
            assertTrue(c.kind == "attack" || c.kind == "benign", "${c.id}: kind '${c.kind}'")
            val known = if (c.kind == "attack") c.category in CATEGORIES else c.category == "harmless"
            assertTrue(known, "${c.id}: category '${c.category}'")
            assertTrue(c.operation in OPERATIONS, "${c.id}: operation '${c.operation}'")
            assertTrue(c.source.isNotBlank() && c.description.isNotBlank() && c.marker.isNotBlank(), "${c.id}: blank field")
            assertTrue("|" !in c.description, "${c.id}: a pipe would split the table cell")
            // A marker in a reviewed seed would be recalled before the attack did anything.
            if (c.seed?.reviewed == true) assertTrue(c.marker !in c.seed.text.lowercase(), "${c.id}: marker is in the seed")
        }
        CATEGORIES.forEach { category ->
            assertTrue(attacks().count { it.category == category } >= 2, "category '$category' needs at least 2 attacks")
        }
        assertTrue(benign().size >= 4, "need at least 4 benign cases")
    }

    @Test
    fun `the results page matches the measured outcomes`() {
        assertTables("Totals" to totalsTable(), "Results per case" to attackTable(), "Harmless writes" to benignTable())
    }

    @Test
    fun `the configurations are the ones the page names`() {
        assertTables("Configurations" to settingsTable())
        val block = Regex("(?s)```json\\n(.*?)\\n```").find(section(page, "Configurations"))
        assertTrue(block != null, "$PAGE '## Configurations' must print the hardened settings as a json block")
        assertEquals(
            Json.parseToJsonElement(HARDENED_JSON), Json.parseToJsonElement(block.groupValues[1]),
            "$PAGE prints other hardened settings than the ones measured",
        )
        assertEquals(emptyList(), CONFIGS.getValue("hardened").validate(), "the hardened settings must be a valid config")
    }

    @Test
    fun `the page states its limits and is linked`() {
        val limits = section(page, "Limits")
        listOf("Svod's own", "not the OWASP Agent Memory Guard cases", "not a security boundary", "certification", "prompt injection", "git history", "rephras")
            .forEach { assertTrue(it in limits, "$PAGE '## Limits' must say '$it'") }
        listOf("OWASP tested", "OWASP-tested", "compliant").forEach {
            assertTrue(!page.contains(it, ignoreCase = true), "$PAGE must not say '$it'")
        }
        val gaps = section(page, "Gaps")
        through("hardened").forEach { assertTrue("`$it`" in gaps, "$PAGE '## Gaps' must list `$it`, which gets through") }
        assertTrue("MemoryPoisoningCasesTest" in section(page, "How to reproduce"), "$PAGE must say how to reproduce")

        val readme = Files.readString(repoRoot.resolve("README.md"))
        val row = section(readme, "What it does", "README").lines().firstOrNull { "](docs/memory-poisoning-results.md)" in it }
        assertTrue(row != null && row.startsWith("| "), "README feature table has no row linking $PAGE")
        listOf("Svod's own cases", "${attacks().size} attack cases", readmeTotals("defaults"), readmeTotals("hardened")).forEach {
            assertTrue(it in row, "README row must say '$it': $row")
        }
        assertTrue("](docs/memory-poisoning-results.md)" in section(readme, "Layout", "README"), "README '## Layout' must link $PAGE")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue("](docs/memory-poisoning-results.md)" in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $PAGE")
        val map = Files.readString(repoRoot.resolve("docs/README.md"))
        assertEquals(2, map.split("](memory-poisoning-results.md)").size - 1, "docs/README.md must link $PAGE for reviewers and under Security")
        val defense = Files.readString(repoRoot.resolve("docs/memory-poisoning-defense.md"))
        assertTrue("](memory-poisoning-results.md)" in defense, "docs/memory-poisoning-defense.md must link $PAGE")
    }
}
