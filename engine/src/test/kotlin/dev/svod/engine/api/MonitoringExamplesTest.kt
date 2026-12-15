package dev.svod.engine.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.yaml.snakeyaml.Yaml
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps examples/monitoring (alert rules, scrape config, Grafana dashboard) and the runbook's
 * Monitoring section in step with what /metrics really emits.
 */
class MonitoringExamplesTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent

    private fun read(rel: String): String {
        val p = repoRoot.resolve(rel)
        assertTrue(Files.exists(p), "$rel does not exist")
        return Files.readString(p)
    }

    private val metricToken = Regex("""\bsvod_[a-z0-9_]+""")

    companion object {
        /** One /metrics scrape (with sync and MCP wired so the optional series appear), shared by all tests. */
        private val exposition: String by lazy {
            runBlocking {
                ApiFixture.create().use { fx ->
                    val sync = dev.svod.engine.sync.SyncEngine(
                        fx.engine, dev.svod.engine.sync.SyncGit(fx.root), fx.conflicts, fx.eventBus, "default", "machineA",
                    )
                    val api = AppApiServer(
                        SingleVaultRouter(fx.engine, fx.index, fx.conflicts, { null }), fx.eventBus,
                        syncEngineOf = { sync }, mcpLiveSessions = { 7 },
                    ).start(0)
                    try {
                        java.net.http.HttpClient.newHttpClient().send(
                            java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${api.port}/metrics")).GET().build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString(),
                        ).body()
                    } finally { api.stop() }
                }
            }
        }

        private val emittedNames: Set<String> by lazy {
            exposition.lines().filter { it.startsWith("# TYPE ") }.map { it.split(" ")[2] }.toSet()
        }
    }

    private fun assertAllEmitted(exprs: List<String>, where: String) {
        val emitted = emittedNames
        assertTrue(emitted.contains("svod_sync_held_seconds") && emitted.contains("svod_mcp_live_sessions"), "$emitted")
        val used = exprs.flatMap { metricToken.findAll(it).map { m -> m.value }.toList() }.toSet()
        assertTrue(used.isNotEmpty(), "$where uses no svod_ metric")
        val unknown = used - emitted
        assertTrue(unknown.isEmpty(), "$where uses metrics /metrics does not emit: $unknown (emitted: $emitted)")
    }

    @Suppress("UNCHECKED_CAST")
    private fun rules(): List<Map<String, Any?>> {
        val doc = Yaml().load<Map<String, Any?>>(read("examples/monitoring/svod-alerts.yml"))
        val groups = doc["groups"] as List<Map<String, Any?>>
        return groups.flatMap { it["rules"] as List<Map<String, Any?>> }
    }

    @Test
    fun `every svod metric in the alert rules is emitted by metrics`() {
        assertAllEmitted(rules().map { it["expr"].toString() }, "svod-alerts.yml")
    }

    @Test
    fun `every svod metric in the Grafana dashboard is emitted by metrics`() {
        val root = Json.parseToJsonElement(read("examples/monitoring/svod-grafana-dashboard.json")).jsonObject
        val found = mutableListOf<String>()
        fun walk(panels: JsonArray) {
            for (p in panels) {
                val o = p.jsonObject
                o["targets"]?.jsonArray?.forEach { t -> t.jsonObject["expr"]?.jsonPrimitive?.content?.let { found += it } }
                o["panels"]?.jsonArray?.let { walk(it) }
            }
        }
        walk(root["panels"]!!.jsonArray)
        assertTrue(found.isNotEmpty(), "dashboard has no target expressions")
        assertAllEmitted(found, "svod-grafana-dashboard.json")
        // templating query too
        val vq = root["templating"]!!.jsonObject["list"]!!.jsonArray
            .map { it.jsonObject["query"]?.toString() ?: "" }
        assertAllEmitted(vq.filter { metricToken.containsMatchIn(it) }, "dashboard variables")
    }

    @Test
    fun `labels and label values used by the examples are emitted`() {
        // Metric names alone are not enough: SvodEmbeddingError matches state="error" and every
        // per-vault rule and panel keys on the vault label.
        assertTrue(Regex("""\nsvod_embedding_state\{vault="[^"]+",state="error"} [01]""").containsMatchIn(exposition), exposition)
        assertTrue(Regex("""\nsvod_index_doc_count\{vault="[^"]+"} """).containsMatchIn(exposition), exposition)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `alert rules are well formed`() {
        val rs = rules()
        val names = rs.map { it["alert"].toString() }
        assertEquals(names.size, names.toSet().size, "alert names must be unique: $names")
        for (r in rs) {
            val n = r["alert"]
            assertTrue(!r["expr"]?.toString().isNullOrBlank(), "$n: expr")
            assertTrue(!r["for"]?.toString().isNullOrBlank(), "$n: for")
            val labels = r["labels"] as Map<String, Any?>
            assertTrue(labels["severity"] in setOf("warning", "critical"), "$n: severity")
            val ann = r["annotations"] as Map<String, Any?>
            assertTrue(!ann["summary"]?.toString().isNullOrBlank(), "$n: summary")
            assertTrue(ann["runbook_url"]?.toString()?.contains("runbook-central-instance") == true, "$n: runbook_url")
        }
        val exprs = rs.joinToString("\n") { it["expr"].toString() }
        for (m in listOf("svod_up", "svod_index_synced", "svod_index_keyword_ready", "svod_queue_depth",
            "svod_write_latency_avg_ms", "svod_conflicts", "svod_sync_held_seconds",
            "svod_sync_out_of_sync_seconds", "svod_embedding_state")) {
            assertTrue(Regex("""\b$m\b""").containsMatchIn(exprs), "no alert covers $m")
        }
        val down = rs.single { it["alert"] == "SvodEngineDown" }["expr"].toString()
        assertTrue(down.contains("absent(svod_up)"), "engine down must use absent()")
        // svod_up is always 1 while the engine answers; a failed scrape shows only in Prometheus' own up series,
        // whose job label must match the scrape config.
        assertTrue(down.contains("up{job=\"svod\"} == 0"), "engine down must watch up{job=\"svod\"}: $down")
        assertTrue(Regex("""job_name:\s*svod\s""").containsMatchIn(read("examples/monitoring/prometheus-scrape.yml")),
            "prometheus-scrape.yml job_name must be svod (SvodEngineDown keys on it)")
    }

    @Test
    fun `runbook links the monitoring examples`() {
        val text = read("docs/runbook-central-instance.md")
        val idx = text.indexOf("## 14. Monitoring")
        assertTrue(idx >= 0, "runbook has no Monitoring heading")
        val section = text.substring(idx)
        val files = listOf("svod-alerts.yml", "prometheus-scrape.yml", "svod-grafana-dashboard.json")
        for (f in files) {
            assertTrue(section.contains("examples/monitoring/$f"), "section does not name $f")
            assertTrue(Files.exists(repoRoot.resolve("examples/monitoring/$f")), "$f missing")
        }
        assertTrue(section.contains("localAdmin") && section.contains("admin key"), "section must explain the admin key")
        assertTrue(Files.exists(repoRoot.resolve("examples/monitoring/README.md")))
        assertTrue(read("examples/README.md").contains("monitoring/README.md"), "examples/README.md must link monitoring")
    }
}
