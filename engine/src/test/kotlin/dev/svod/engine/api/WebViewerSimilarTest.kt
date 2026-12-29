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

    private fun section(js: String): String {
        val start = js.indexOf("// ── similar memories")
        assertTrue(start >= 0, "app.js must have a similar memories section")
        assertTrue(start > js.indexOf("// ── trash"), "the section comes after the trash")
        val end = js.indexOf("// ──", start + 5)
        assertTrue(end > start && js.startsWith("// ── vault health", end), "the section sits before vault health")
        return js.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (n in needles) assertTrue(text.contains(n), "must contain: $n")
    }

    @Test
    fun `the page has an idle similar memories pane after the review pane`() {
        val html = served("/index.html")
        val start = html.indexOf("<section class=\"similar-pane\"")
        assertTrue(start > html.indexOf("<section class=\"review-pane\""), "after the review pane")
        assertTrue(start < html.indexOf("<section class=\"rules-pane\""), "right after the review pane")
        val pane = html.substring(start, html.indexOf("</section>", start))
        assertContains(pane, "id=\"similar\"", "data-svod-similar", "<h2 id=\"similarHeading\">Similar memories</h2>",
            "class=\"review-tools\"", "id=\"similarCount\"", "id=\"similarFind\" class=\"ghost\">Find similar</button>",
            "id=\"similarMsg\"", "role=\"status\"", "<ol id=\"similarList\"",
            "<li class=\"empty\">Press Find similar to compare active memories. Nothing is changed.</li>")
        assertFalse(pane.contains("Loading..."), "the pane does not load by itself")
        assertFalse(pane.contains("aria-busy"), "nothing is busy at the start")
    }

    @Test
    fun `the scan runs only on the button, one at a time`() {
        val js = served("/app.js")
        assertContains(js, "\$(\"similarFind\").addEventListener(\"click\", () => loadSimilar());")
        for (declaration in listOf("async function connect(", "function onEvent(", "async function loadVaults(")) {
            assertFalse(functionBody(js, declaration).contains("loadSimilar"), "$declaration must not load similar memories")
        }
        val picker = js.substringAfter("\$(\"vaultPicker\").addEventListener(\"change\"").substringBefore("\n  });\n")
        assertFalse(picker.contains("loadSimilar"), "a vault switch does not load similar memories")
        val load = functionBody(js, "async function loadSimilar(")
        assertContains(load, "if (similarRunning) return;", "similarRunning = true;", "Comparing memories...")
        assertFalse(load.contains("disabled"), "the button stays focusable")
    }

    @Test
    fun `the scan uses the chosen vault, drops stale replies and reports failures`() {
        val js = served("/app.js")
        val load = functionBody(js, "async function loadSimilar(")
        assertContains(load, "api(`\${base}/api/v1/memory/clusters`, { cache: \"no-store\" })", "const seq = ++similarSeq;",
            "if (seq !== similarSeq) return;", "r.status === 401", "showLocked();", "press Find similar again",
            "r.status === 404", "contract 0.45.0", "errorText(r, \"similar memories failed\")",
            "retryButton(() => loadSimilar())", "finally", "if (seq === similarSeq)")
        assertFalse(load.contains("No similar memories"), "a failure never says nothing was found")
        val failed = functionBody(js, "function similarFailed(")
        assertContains(failed, "similarList.replaceChildren()", "\$(\"similarCount\").textContent = \"\"")
        assertContains(functionBody(js, "function resetLists("), "resetSimilar();")
        assertContains(functionBody(js, "function resetSimilar("), "similarSeq++", "similarRunning = false",
            "\$(\"similarCount\").textContent = \"\"", "similarMsg.textContent = \"\"",
            "removeAttribute(\"aria-busy\")", "similarIdle")
        for (declaration in listOf("function showLocked(", "function showLoading(")) {
            assertFalse(functionBody(js, declaration).contains("similarList"), "$declaration leaves the pane idle")
        }
    }

    @Test
    fun `the pane is read-only and writes text only`() {
        val code = section(served("/app.js"))
        assertContains(code, "createElement", "textContent", "badge bad", "contradiction",
            "Math.floor(c.similarity * 100)", "No similar memories found.")
        for (banned in listOf("innerHTML", "POST", "PUT", "PATCH", "DELETE", "-action", "dataset")) {
            assertFalse(code.contains(banned), "the similar memories code must not contain $banned")
        }
    }

    @Test
    fun `a member opens its note and can be returned to`() {
        val js = served("/app.js")
        val member = functionBody(js, "function similarMember(")
        assertContains(member, "similarText(\"button\", \"similar-member\"", "type = \"button\"",
            "openNote(m.path, button);", "if (!oneColumn.matches) \$(\"note\").scrollIntoView({ block: \"nearest\" });")
        assertContains(functionBody(js, "function revealPane("),
            "from.closest(\"#similarList\") ? \"Back to similar memories\"")
        val css = served("/style.css")
        assertContains(css, ".note { scroll-margin-top: var(--header-h); }", ".similar-member", ".similar-pane")
    }

    @Test
    fun `the endpoint serves the fields the pane reads`(): Unit = runBlocking {
        fixture().use { fx ->
            val ui = Author("ui", "ui@svod.local")
            val body = "The production database runs on the Frankfurt host with"
            fx.engine.write("memory/fact/a.md", "---\ntype: fact\nstatus: active\nsubject: db\n---\n$body nightly backups.", null, ui)
            fx.engine.write(
                "memory/fact/b.md",
                "---\ntype: fact\nstatus: active\nsubject: database\ncontradicts: memory/fact/a.md\n---\n$body hourly backups.",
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
            fun read(name: String) = Regex("\\b$name\\.(\\w+)").findAll(code).map { it.groupValues[1] }.toSet()
            assertEquals(setOf("scanned", "clusters"), read("j"))
            assertEquals(setOf("type", "similarity", "contradiction", "members"), read("c"))
            assertEquals(setOf("path", "title", "subject"), read("m"))
            assertTrue(report.keys.containsAll(read("j")), "report: ${report.keys}")
            assertTrue(group.keys.containsAll(read("c")), "group: ${group.keys}")
            assertTrue(member.keys.containsAll(read("m")), "member: ${member.keys}")
        }
    }
}
