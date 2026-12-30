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
 * (ADR-0008), so this checks the served files, plus the endpoint the pane reads. No browser runs:
 * layout and scrolling are not proven here.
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

    private fun assertContains(text: String, vararg needles: String) {
        for (n in needles) assertTrue(text.contains(n), "must contain: $n")
    }

    /** The whole similar memories section of app.js. */
    private fun section(js: String): String {
        val start = js.indexOf("// ── similar memories")
        assertTrue(start >= 0, "app.js has a similar memories section")
        val end = js.indexOf("// ──", start + 5)
        assertTrue(end > start, "the section ends at the next one")
        return js.substring(start, end)
    }

    @Test
    fun `the pane sits after review and starts idle`() {
        val html = served("/index.html")
        val pane = Regex("<section class=\"similar-pane\" id=\"similar\" data-svod-similar[^>]*>.*?</section>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.value
        assertNotNull(pane, "section.similar-pane")
        assertContains(pane, "id=\"similarHeading\">Similar memories</h2>", "id=\"similarCount\"",
            "id=\"similarFind\" class=\"ghost\">Find similar</button>", "id=\"similarMsg\"", "role=\"status\"",
            "<ol id=\"similarList\" class=\"similar\">",
            "<li class=\"empty\">Press Find similar to compare active memories. Nothing is changed.</li>")
        assertFalse(pane.contains("Loading..."))
        assertFalse(pane.contains("aria-busy"))
        val at = html.indexOf("class=\"similar-pane\"")
        assertTrue(at > html.indexOf("class=\"review-pane\"") && at < html.indexOf("class=\"health-pane\""))
    }

    @Test
    fun `the scan runs only on a button press`() {
        val js = served("/app.js")
        assertContains(js, "\$(\"similarFind\").addEventListener(\"click\", () => loadSimilar());")
        for (declaration in listOf("async function connect(", "function onEvent(", "async function loadVaults(")) {
            assertFalse(functionBody(js, declaration).contains("loadSimilar"), declaration)
        }
        val switch = js.substringAfter("\$(\"vaultPicker\").addEventListener(\"change\"").substringBefore("// ── locked")
        assertFalse(switch.contains("loadSimilar"))
        assertContains(functionBody(js, "async function loadSimilar("), "if (similarRunning) return;", "similarRunning = true")
    }

    @Test
    fun `loading follows the vault, drops stale replies and reports errors`() {
        val js = served("/app.js")
        val load = functionBody(js, "async function loadSimilar(")
        assertContains(load, "await api(`\${base}/api/v1/memory/clusters`, { cache: \"no-store\" })",
            "const seq = ++similarSeq;", "r.status === 401", "showLocked();", "press Find similar again",
            "r.status === 404", "0.45.0", "errorText(r, \"similar memories failed\")",
            "retryButton(() => loadSimilar())", "if (seq === similarSeq)", "\"Comparing memories...\"")
        assertEquals(3, load.substringBefore("} catch").split("seq !== similarSeq) return").size - 1, "checked after each await")
        assertTrue(load.substringAfter("} catch").contains("seq !== similarSeq) return"))
        assertFalse(load.contains(".disabled"), "the button keeps keyboard focus")
        assertTrue(load.indexOf("showLocked();") < load.indexOf("press Find similar again"), "the message is set after the reset")
        assertContains(functionBody(js, "function resetLists("), "resetSimilar();")
        assertContains(functionBody(js, "function resetSimilar("), "similarSeq++", "similarRunning = false",
            "\$(\"similarCount\").textContent = \"\"", "similarMsg.textContent = \"\"",
            "removeAttribute(\"aria-busy\")", "setPlaceholder(similarList, similarIdle)")
        for (declaration in listOf("function showLocked(", "function showLoading(")) {
            assertFalse(functionBody(js, declaration).contains("similarList"), declaration)
        }
    }

    @Test
    fun `the pane is read-only and builds rows as text`() {
        val code = section(served("/app.js"))
        assertContains(code, "textContent", "createElement(", "Math.floor(c.similarity * 100)", "% similar to the first`", "\"badge bad\"",
            "\"contradiction\"", "contradicts another one", "\"No similar memories found.\"",
            "SIMILAR_SCAN_CAP = 2000;", "j.scanned >= SIMILAR_SCAN_CAP", "older memories may be left out")
        for (banned in listOf("innerHTML", "insertAdjacentHTML", "POST", "PUT", "PATCH", "DELETE", "method:", "-action")) {
            assertFalse(code.contains(banned), "the section must not contain $banned")
        }
    }

    @Test
    fun `a member opens in the note pane with a way back`() {
        val js = served("/app.js")
        assertContains(section(js), "button.type = \"button\";", "button.className = \"similar-member\";",
            "querySelectorAll(\".result.active, .rule-item.active\").forEach((x) => x.classList.remove(\"active\"));",
            "openNote(m.path, button);", "if (!oneColumn.matches) \$(\"note\").scrollIntoView({ block: \"nearest\" });")
        assertContains(functionBody(js, "function revealPane("), "from.closest(\"#similarList\") ? \"Back to similar memories\"")
        val css = served("/style.css")
        assertContains(css, ".note { scroll-margin-top: var(--header-h); }", ".similar-member {")
        val shared = css.lineSequence().single { it.startsWith(".search-pane,") && it.contains("flex-direction: column") }
        assertContains(shared, ".similar-pane")
        for (query in listOf("@media (min-width: 1500px)", "@media (min-width: 1101px) and (max-width: 1499px)", "@media (max-width: 1100px) {")) {
            assertContains(css.substringAfter(query).substringBefore("\n}"), ".similar-pane")
        }
    }

    @Test
    fun `the endpoint serves the fields the pane reads`(): Unit = runBlocking {
        fixture().use { fx ->
            val ui = Author("ui", "ui@svod.local")
            val body = "Deploys to production happen on Tuesday morning after the release review."
            fx.engine.write("memory/fact/a.md", "---\ntype: fact\nstatus: active\nsubject: deploys\n---\n$body", null, ui)
            fx.engine.write(
                "memory/fact/b.md",
                "---\ntype: fact\nstatus: active\nsubject: deploys\ncontradicts: '[[memory/fact/a]]'\n---\n$body",
                null, ui,
            )
            fx.index.waitIdle()
            val r = fx.get("/api/v1/memory/clusters")
            assertEquals(200, r.statusCode(), r.body())
            val report = Json.parseToJsonElement(r.body()).jsonObject
            val group = report["clusters"]!!.jsonArray.single().jsonObject
            assertTrue(group["contradiction"]!!.jsonPrimitive.boolean)
            val member = group["members"]!!.jsonArray.first().jsonObject

            val code = section(served("/app.js"))
            for ((prefix, served) in listOf("j" to report.keys, "c" to group.keys, "m" to member.keys)) {
                val read = Regex("\\b$prefix\\.(\\w+)").findAll(code).map { it.groupValues[1] }.toSet()
                assertTrue(read.isNotEmpty() && served.containsAll(read), "app.js reads $prefix.$read, served $served")
            }
        }
    }
}
