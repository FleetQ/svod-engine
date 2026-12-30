package dev.svod.engine.api

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.mcp.AuditLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The reference viewer's read-only Audit log pane, checked against the real bundled files and endpoint. */
class WebViewerAuditTest {

    private val http = HttpClient.newHttpClient()
    private fun get(port: Int, path: String) =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private val viewer = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")

    /** Every outcome SvodTools writes to the audit trail. */
    private val outcomes = listOf(
        "ok", "blocked", "denied", "rate_limited", "conflict", "not_found", "deduped", "bad_request", "internal_error", "not_configured",
        "recalled",
    )

    @Test
    fun `the audit pane draws entry paths as text, ten and then a count`(): Unit = withViewer { _, port ->
        val js = get(port, "/app.js").body()
        val start = js.indexOf("function auditRow(e)")
        val row = js.substring(start, js.indexOf("function renderAudit", start))
        for (s in listOf("e.paths", "slice(0, 10)", "more", "textContent")) assertTrue(row.contains(s), "auditRow must use $s: $row")
        assertFalse(row.contains("innerHTML"))
    }

    private fun withViewer(block: suspend (Path, Int) -> Unit) = runBlocking {
        assertTrue(Files.isRegularFile(viewer.resolve("index.html")), "bundled viewer at $viewer")
        val vault = Files.createTempDirectory("svod-viewer-audit-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        engine.onCommit { index.onCommit(it) }
        val api = AppApiServer(
            engine, index, EventBus(),
            config = AppApiServer.Config(webViewerPath = viewer.toString()),
        ).start(0)
        try {
            block(engine.root, api.port)
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    /** The audit section of index.html, from its marker to its closing tag. */
    private fun auditSection(page: String): String {
        val start = page.indexOf("data-svod-audit")
        assertTrue(start >= 0, "index.html must have an audit pane marked data-svod-audit")
        val end = page.indexOf("</section>", start)
        assertTrue(end > start, "the audit pane must close with </section>")
        return page.substring(start, end)
    }

    @Test
    fun `the bundled viewer ships the audit pane`(): Unit = withViewer { _, port ->
        val page = get(port, "/").body()
        for (s in listOf("data-svod-audit", "id=\"auditList\"", "id=\"auditCount\"", "id=\"auditRefresh\"", "id=\"auditMsg\"",
            "id=\"auditFilters\"", "id=\"auditAgent\"", "id=\"auditOutcome\"", "id=\"auditSince\"", "id=\"auditMore\"",
            "Audit log", "Older entries")) {
            assertTrue(page.contains(s), "index.html must contain $s")
        }
        val js = get(port, "/app.js").body()
        for (s in listOf("/api/v1/audit", "loadAudit", "renderAudit", "Admin key needed", "nextBefore", "before=", "since=",
            "outcome=", "agent=", "toISOString()")) {
            assertTrue(js.contains(s), "app.js must contain $s")
        }
        val css = get(port, "/style.css").body()
        for (s in listOf(".audit-pane", ".audit-filters", ".audit ")) {
            assertTrue(css.contains(s), "style.css must contain $s")
        }
    }

    @Test
    fun `the audit pane is read-only`(): Unit = withViewer { _, port ->
        val section = auditSection(get(port, "/").body())
        assertFalse(Regex("data-[a-z-]*action").containsMatchIn(section), "the audit pane has no action buttons: $section")
        val select = section.substring(section.indexOf("id=\"auditOutcome\""), section.indexOf("</select>"))
        for (o in outcomes) assertTrue(select.contains("value=\"$o\""), "the outcome filter must list $o")
        assertTrue(select.contains("value=\"\""), "the outcome filter must offer 'any outcome'")

        // Agent ids, paths and details are agent-supplied: the pane's code builds rows with textContent only.
        val js = get(port, "/app.js").body()
        val start = js.indexOf("// ── audit log")
        assertTrue(start >= 0, "app.js must have an audit log section")
        val end = js.indexOf("// ──", start + 5)
        val audit = js.substring(start, if (end > start) end else js.length)
        assertFalse(audit.contains("innerHTML"), "the audit pane never writes innerHTML")
        assertTrue(audit.contains("textContent"), "the audit pane writes text with textContent")
    }

    @Test
    fun `the pane reads what the viewer's engine serves`(): Unit = withViewer { root, port ->
        val log = AuditLog(AuditLog.fileFor(root))
        log.record("agent-a", "remember", "ok", path = "notes/a.md")
        log.record("agent-b", "write", "blocked", path = "notes/b.md", detail = "rule: aws-key")
        log.record("agent-a", "write", "ok", path = "notes/c.md")

        val r = get(port, "/api/v1/audit?outcome=ok&limit=1")
        assertEquals(200, r.statusCode(), r.body())
        val j = Json.parseToJsonElement(r.body()).jsonObject
        val entries = j["entries"]!!.jsonArray
        assertEquals(1, entries.size)
        val e = entries.single().jsonObject
        assertEquals("notes/c.md", e["path"]!!.jsonPrimitive.content, "newest first")
        for (k in listOf("seq", "ts", "tsMs", "agentId", "tool", "outcome")) assertTrue(e.containsKey(k), "entry has $k: $e")
        assertEquals(2, j["total"]!!.jsonPrimitive.int)
        assertEquals(0, j["skipped"]!!.jsonPrimitive.int)
        assertTrue(j.containsKey("nextBefore"), "a partial page carries the cursor: $j")

        // The pane reads exactly these names.
        val js = get(port, "/app.js").body()
        for (s in listOf("j.entries", "j.total", "j.skipped", "j.nextBefore", ".tsMs", ".agentId", ".tool", ".outcome",
            ".path", ".target", ".detail")) {
            assertTrue(js.contains(s), "app.js must read $s")
        }
    }
}
