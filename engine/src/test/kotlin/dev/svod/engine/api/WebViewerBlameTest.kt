package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** "Who wrote this" on an open note in the reference viewer, checked as text like the other viewer tests. */
class WebViewerBlameTest {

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
    fun `the note view has the toggle, its status and the attributed list around the note text`() {
        val html = asset("/")
        val button = Regex("""<button[^>]*id="blameToggle"[^>]*>Who wrote this</button>""").find(html)?.value
        assertTrue(button != null, "no #blameToggle button")
        assertContains(button!!, "type=\"button\"", "aria-pressed=\"false\"")
        assertTrue(Regex("""<span[^>]*id="blameMsg"[^>]*role="status"""").containsMatchIn(html), "#blameMsg has role=status")
        assertContains(html, "<ol id=\"noteBlame\" class=\"blame\" aria-label=\"Who wrote each line\" hidden></ol>")
        val order = listOf("id=\"noteRetireMsg\"", "class=\"note-blame-tools\"", "id=\"noteContent\"", "id=\"noteBlame\"", "id=\"noteLinks\"")
            .map { html.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), "element order: $order")
    }

    @Test
    fun `it loads on a press, drops late replies and handles 401, 404 and errors`() {
        val js = asset("/app.js")
        val load = functionBody(js, "async function loadBlame(path)")
        assertContains(
            load,
            "const seq = ++blameSeq;",
            "/api/v1/file/blame?path=\${encodeURIComponent(path)}", "await api(", "cache: \"no-store\"",
            "r.status === 401", "resetBlame(); showLocked();", "r.status === 404",
            "No line history is available for this note.", "Could not load who wrote this note. ",
            "retryButton(() => loadBlame(path))", "setAttribute(\"aria-pressed\", \"true\")",
        )
        assertEquals(3, load.split("seq !== blameSeq").size - 1, "checked after each await and on error")
        assertTrue(load.indexOf("\$(\"noteContent\").hidden = true") > load.indexOf("renderBlame(path, j)"), "text stays until the lines load")

        val reset = functionBody(js, "function resetBlame()")
        assertContains(
            reset,
            "blameSeq++;", "\$(\"noteBlame\").textContent = \"\";", "\$(\"noteBlame\").hidden = true;",
            "\$(\"noteContent\").hidden = false;", "\$(\"blameMsg\").textContent = \"\";", "setAttribute(\"aria-pressed\", \"false\")",
        )
        assertContains(functionBody(js, "async function openNote(path, from)"), "resetBlame();")
        assertContains(functionBody(js, "function resetVaultState("), "resetBlame();")
        assertContains(functionBody(js, "function showNoteMessage("), "resetRecalls();")
        assertContains(functionBody(js, "function showNoteMessage("), "resetBlame();")
        assertContains(js, "\$(\"blameToggle\").addEventListener(\"click\"", "loadBlame(\$(\"notePath\").textContent)")
        assertTrue(js.indexOf("let blameSeq = 0;") in 0 until js.indexOf("\n  connect();"), "declared before the first call")
    }

    @Test
    fun `lines are grouped by commit, drawn as text and open their diff`() {
        val js = asset("/app.js")
        val render = functionBody(js, "function renderBlame(path, j)")
        assertContains(
            render,
            "createElement", "textContent", "l.commit", "colorFor(l.agent || l.author)", "\"agent \"",
            "linkButton(\"Show diff\", () => selectItem(li, path, run.commit))", "blame-run", "tabIndex = -1",
            "year: \"numeric\"", "slice(0, 8)", "This note is empty.", "500", "not shown", "join(\"\\n\")",
        )
        assertFalse("innerHTML" in render, "note text and author names are untrusted")
        assertContains(functionBody(js, "function selectItem(li, path, commit)"), ".blame-run.active")
        val reveal = functionBody(js, "function revealPane(headingId, from)")
        assertContains(reveal, "from.closest(\"#noteBlame\") ? \"Back to who wrote this\"", "\"Back to history\" : \"Back to activity\"")
    }

    @Test
    fun `the list hides and has 44px touch targets`() {
        val css = asset("/style.css")
        assertContains(css, ".blame[hidden] { display: none; }")
        val touch = css.substring(css.indexOf("44px tap targets"))
        for (selector in listOf(""".note-blame-tools button""", """.blame button.ghost.linkish""")) {
            assertTrue(Regex(Regex.escape(selector) + """[^{]*\{[^}]*min-height: 44px""").containsMatchIn(touch), "a touch rule sizes $selector")
        }
    }

    @Test
    fun `the endpoint answers with the names the viewer reads`() {
        serve().use { fx ->
            runBlocking {
                val first = fx.engine.write("a b.md", "one\ntwo\n", null, Author("Scribe", "scribe@agents.svod.local", "scribe"))
                assertTrue(first is WriteOutcome.Success, "$first")
                val second = fx.engine.write("a b.md", "one\nTWO\n", first.revision, Author("Ana", "ana@example.test"))
                assertTrue(second is WriteOutcome.Success, "$second")
            }
            val j = Json.parseToJsonElement(fx.get("/api/v1/file/blame?path=${enc("a b.md")}").body()).jsonObject
            val lines = j["lines"]!!.jsonArray.map { it.jsonObject }
            assertEquals(2, lines.size)
            assertNotEquals(lines[0]["commit"], lines[1]["commit"])
            assertEquals(listOf("Scribe", "Ana"), lines.map { it["author"]!!.jsonPrimitive.content })
            assertEquals("scribe", lines[0]["agent"]?.jsonPrimitive?.content)
            val js = fx.get("/app.js").body()
            for (k in listOf("line", "text", "commit", "author", "epochSeconds", "agent")) {
                assertTrue(k in lines[0].keys, "$k in ${lines[0]}")
                assertContains(js, "l.$k")
            }
            assertContains(js, "j.lines")
        }
    }
}
