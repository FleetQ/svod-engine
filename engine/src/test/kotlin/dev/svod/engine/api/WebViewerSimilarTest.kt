package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's read-only "Similar memories" pane. There is no JS test runner by design
 * (ADR-0008), so this checks the served files, plus the endpoint the pane reads.
 */
class WebViewerSimilarTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun fixture() =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun served(path: String): String = fixture().use { fx ->
        val r = fx.get(path)
        assertEquals(200, r.statusCode())
        r.body().replace("\r\n", "\n")
    }

    private fun functionBody(js: String, declaration: String): String {
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = js.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return js.substring(start, end)
    }

    /** The whole "similar memories" section of app.js. */
    private fun section(js: String): String {
        val start = js.indexOf("// ── similar memories")
        val end = js.indexOf("// ── ", start + 1)
        assertTrue(start >= 0 && end > start, "app.js has a similar memories section")
        assertTrue(end <= js.indexOf("// ── audit log"), "the section comes before the audit log")
        return js.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (n in needles) assertTrue(text.contains(n), "must contain: $n")
    }

    @Test
    fun `the pane follows the review queue and starts idle`() {
        val html = served("/index.html")
        assertTrue(
            Regex("</section>\\s*<section class=\"similar-pane\" id=\"similar\" data-svod-similar aria-labelledby=\"similarHeading\">")
                .containsMatchIn(html.substringAfter("class=\"review-pane\"")),
            "the similar pane exists",
        )
        assertTrue(html.indexOf("class=\"similar-pane\"") < html.indexOf("class=\"health-pane\""), "right after review")
        val pane = html.substringAfter("class=\"similar-pane\"").substringBefore("</section>")
        assertContains(pane, "<h2 id=\"similarHeading\">Similar memories</h2>", "class=\"review-tools\"", "id=\"similarCount\"",
            "id=\"similarFind\" class=\"ghost\"", ">Find similar</button>", "<p id=\"similarMsg\"", "role=\"status\"",
            "<ol id=\"similarList\"", "Press Find similar to compare active memories. Nothing is changed.")
        assertFalse(pane.contains("Loading..."), "idle text, not a loading one")
        assertFalse(pane.contains("aria-busy"), "not busy at first")
    }

    @Test
    fun `the scan runs on demand only`() {
        val js = served("/app.js")
        assertContains(js, "\$(\"similarFind\").addEventListener(\"click\", () => loadSimilar())")
        for (declaration in listOf("async function connect(", "function onEvent(", "async function loadVaults(")) {
            assertFalse(functionBody(js, declaration).contains("loadSimilar"), "$declaration must not scan")
        }
        val change = js.substringAfter("\$(\"vaultPicker\").addEventListener").substringBefore("// ── locked")
        assertFalse(change.contains("loadSimilar"), "a vault switch must not scan")
        assertContains(functionBody(js, "async function loadSimilar("), "if (similarRunning) return;")
        for (declaration in listOf("function showLocked(", "function showLoading(")) {
            assertFalse(functionBody(js, declaration).contains("similarList"), "$declaration leaves the pane to reset")
        }
    }

    @Test
    fun `the request uses the vault, drops stale replies and reports failures`() {
        val js = served("/app.js")
        val load = functionBody(js, "async function loadSimilar(")
        assertContains(load, "await api(`\${base}/api/v1/memory/clusters`, { cache: \"no-store\" })",
            "const seq = ++similarSeq;", "seq !== similarSeq", "r.status === 401", "showLocked();",
            "press Find similar again", "r.status === 404", "0.45.0", "errorText(r, \"similar memories failed\")",
            "retryButton(() => loadSimilar())", "setAttribute(\"aria-busy\", \"true\")", "finally")
        assertFalse(load.contains(".disabled"), "the button keeps keyboard focus")
        assertFalse(load.contains("No similar memories found"), "a failure never says nothing was found")

        val reset = functionBody(js, "function resetSimilar(")
        assertContains(reset, "similarSeq++", "similarRunning = false", "\$(\"similarCount\").textContent = \"\"",
            "similarMsg.textContent = \"\"", "removeAttribute(\"aria-busy\")", "setPlaceholder(similarList, similarIdle)")
        assertContains(functionBody(js, "function resetLists("), "resetSimilar();")
    }

    @Test
    fun `the pane is read-only and sets text only`() {
        val js = served("/app.js")
        val code = section(js)
        assertContains(code, "textContent", "\"badge bad\"", "\"contradiction\"", "Math.floor(", "at least ",
            "No similar memories found.")
        for (banned in listOf("innerHTML", "POST", "PUT", "PATCH", "DELETE", "method:", "-action", "dataset.action")) {
            assertFalse(code.contains(banned), "the similar section must not contain $banned")
        }
    }

    @Test
    fun `a member opens its note with a way back`() {
        val js = served("/app.js")
        val code = section(js)
        assertContains(code, "\"similar-member\"", "type = \"button\"", "openNote(m.path, button);",
            "if (!oneColumn.matches) \$(\"note\").scrollIntoView({ block: \"nearest\" });")
        assertContains(functionBody(js, "function revealPane("), "from.closest(\"#similarList\")", "\"Back to similar memories\"")

        val css = served("/style.css")
        assertContains(css, ".note { scroll-margin-top: var(--header-h); }", ".similar-member {")
    }

    @Test
    fun `the endpoint serves the fields the pane reads`(): Unit = runBlocking {
        fixture().use { fx ->
            val text = "The nightly backup job writes its archive to the shared storage volume every night."
            fx.engine.write("memory/fact/a.md", "---\ntype: fact\nstatus: active\nsubject: backup\n---\n$text", null,
                Author("ui", "ui@svod.local"))
            fx.engine.write("memory/fact/b.md",
                "---\ntype: fact\nstatus: active\nsubject: backup\ncontradicts: memory/fact/a.md\n---\n$text", null,
                Author("ui", "ui@svod.local"))
            fx.index.waitIdle()
            val r = fx.get("/api/v1/memory/clusters")
            assertEquals(200, r.statusCode(), r.body())
            val report = Json.parseToJsonElement(r.body()).jsonObject
            val group = report["clusters"]!!.jsonArray.single().jsonObject
            assertTrue(group["contradiction"]!!.jsonPrimitive.boolean)
            val members = group["members"]!!.jsonArray.map { it.jsonObject }
            assertEquals(2, members.size)

            val code = section(served("/app.js"))
            fun read(name: String) = Regex("\\b$name\\.(\\w+)").findAll(code).map { it.groupValues[1] }.toSet()
            assertEquals(setOf("scanned", "clusters"), read("j"))
            assertEquals(setOf("type", "members", "similarity", "contradiction"), read("c"))
            assertEquals(setOf("path", "title", "subject"), read("m"))
            assertTrue(report.keys.containsAll(read("j")))
            assertTrue(group.keys.containsAll(read("c")))
            for (member in members) assertTrue(member.keys.containsAll(read("m")))
        }
    }
}
