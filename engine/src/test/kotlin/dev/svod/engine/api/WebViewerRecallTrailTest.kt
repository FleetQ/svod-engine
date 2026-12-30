package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
import dev.svod.engine.index.NoneEmbedder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Who received this" under an open note in the reference viewer, checked as text like the other viewer tests. */
class WebViewerRecallTrailTest {

    private fun serve(): ApiFixture {
        val dir = Paths.get(System.getProperty("svod.projectDir"), "..", "examples", "web-viewer").normalize()
        return ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = dir.toString()))
    }

    private fun asset(path: String): String = serve().use { it.get(path).body().replace("\r\n", "\n") }

    private fun functionBody(source: String, declaration: String): String {
        val start = source.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = source.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return source.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (needle in needles) assertTrue(text.contains(needle), "expected '$needle' in:\n$text")
    }

    @Test
    fun `the note view has the recall region and button between the links and the history`() {
        val html = asset("/")
        assertContains(html, "id=\"noteRecalls\"", "id=\"recallLoad\"", "Who received this", "id=\"recallResult\"")
        val at = html.indexOf("id=\"noteRecalls\"")
        assertTrue(html.indexOf("id=\"noteLinks\"") < at && at < html.indexOf("id=\"noteHistory\""), "region order")
    }

    @Test
    fun `it loads only on a press, drops late replies and handles 401, 403 and errors`() {
        val js = asset("/app.js")
        val load = functionBody(js, "async function loadRecalls(path, seq)")
        assertContains(
            load,
            "/api/v1/audit/recalls?path=\${encodeURIComponent(path)}",
            "r.status === 401", "showLocked()", "r.status === 403", "Admin key needed", "retryButton(() => loadRecalls(path, seq))",
        )
        assertEquals(3, load.split("seq !== noteSeq").size - 1, "checked after each await and on error")
        assertContains(js, "\$(\"recallLoad\").addEventListener(\"click\", () => loadRecalls(")
        assertEquals(3, js.split("loadRecalls(").size - 1, "only the declaration, the button and Retry call it")

        val open = functionBody(js, "async function openNote(path, from)")
        assertContains(open, "resetRecalls();")
        assertFalse("loadRecalls" in open, "opening a note must not load the trail")
        assertContains(functionBody(js, "function resetVaultState("), "resetRecalls();")
        assertContains(functionBody(js, "function resetRecalls("), "\$(\"recallResult\").textContent = \"\";", "\$(\"recallResult\").hidden = true;")

        val render = functionBody(js, "function renderRecalls(j)")
        assertContains(render, "agentId", "firstAt", "lastAt", "count", "Recorded since", "No delivery of this note is recorded", "textContent")
        assertFalse("innerHTML" in load + render, "agent ids are untrusted")
    }

    @Test
    fun `the region hides and has 44px touch targets`() {
        val css = asset("/style.css")
        assertContains(css, ".recall-result[hidden] { display: none; }")
        val touch = css.substring(css.indexOf("44px tap targets"))
        assertTrue(Regex("""\.note-recalls button[^{]*\{[^}]*min-height: 44px""").containsMatchIn(touch), "a touch rule sizes the buttons")
    }

    @Test
    fun `the endpoint answers with the names the viewer reads`() {
        serve().use { fx ->
            fx.audit.record("scribe", "context_pack", "recalled", paths = listOf("a b.md"))
            val j = Json.parseToJsonElement(fx.get("/api/v1/audit/recalls?path=${enc("a b.md")}").body()).jsonObject
            val agent = j["agents"]!!.jsonArray.single().jsonObject
            val js = fx.get("/app.js").body()
            for (k in agent.keys) assertContains(js, "a.$k")
            for (k in listOf("agents", "recordedSince", "skipped")) {
                assertTrue(k in j.keys, "$k in $j")
                assertContains(js, "j.$k")
            }
        }
    }
}
