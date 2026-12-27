package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's "Recently decided" section in the Memory review pane. There is no JS test
 * runner by design (ADR-0008), so this checks the served files, plus the endpoint the section reads.
 */
class WebViewerReviewDecidedTest {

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

    @Test
    fun `the review pane has a collapsed decided section after the queue`() {
        val html = served("/index.html")
        val pane = html.substringAfter("class=\"review-pane\"").substringBefore("</section>")
        val after = pane.substringAfter("id=\"reviewList\"")
        assertContains(after, "<details id=\"reviewDecided\" class=\"review-decided\">", "<summary>Recently decided",
            "id=\"decidedCount\"", "<ol id=\"decidedList\" class=\"review\">")

        val css = served("/style.css")
        assertContains(css.substringBefore("44px tap targets"), ".review-decided {", "border-top", "overflow: auto")
        assertContains(css.substringAfter("44px tap targets"), ".review-decided summary { min-height: 44px; }")
    }

    @Test
    fun `the section loads only while open and reopens through act`() {
        val js = served("/app.js")
        val load = functionBody(js, "async function loadDecided(")
        assertContains(load, "if (!decidedBox.open) {","/api/v1/memory/review/decided?limit=50",
            "cache: \"no-store\"", "r.status === 401", "showLocked();", "r.status === 404", "0.46.0", "seq === decidedSeq")
        assertContains(js, "decidedBox.addEventListener(\"toggle\", loadDecided)")
        val review = functionBody(js, "async function loadReview(")
        assertTrue(review.indexOf("loadDecided()") > review.indexOf("if (bulkRunning) return;"))

        val row = functionBody(js, "function decidedRow(")
        assertContains(row, "esc(it.title || it.path)", "esc(it.path)", "esc(it.excerpt)", "esc(it.status)",
            "esc(it.reviewedBy)", "esc(it.reviewReason)", "esc(when)", "toLocaleString()",
            "bulkRunning || reviewBusy.has(it.path)", "button.disabled = true",
            "act(it.path, \"reopen\", it.revision, it, \"\")", "button.disabled = false", "summary\").focus()")
        for (value in Regex("\\$\\{([^}]*)}").findAll(row).map { it.groupValues[1] }) {
            assertTrue(value.startsWith("esc(") || value.startsWith("meta.join("), "unescaped value: $value")
        }

        assertContains(functionBody(js, "function resetLists("), "decidedSeq++", "\$(\"decidedCount\").textContent = \"\"")
        for (declaration in listOf("function showLocked(", "function showLoading(")) {
            assertContains(functionBody(js, declaration), "decidedList")
        }
    }

    @Test
    fun `the endpoint serves the fields the section reads`(): Unit = runBlocking {
        fixture().use { fx ->
            fx.engine.write(
                "memory/fact/x.md",
                "---\ntype: fact\nstatus: revoked\nsubject: s\nreviewed_at: '2026-01-01T00:00:00Z'\nreviewed_by: Pat\nreview_reason: old\n---\nBody.",
                null, Author("ui", "ui@svod.local"),
            )
            fx.index.waitIdle()
            val r = fx.get("/api/v1/memory/review/decided?limit=50")
            assertEquals(200, r.statusCode(), r.body())
            val list = Json.parseToJsonElement(r.body()).jsonObject
            assertEquals(setOf("total", "items"), list.keys)
            val served = list["items"]!!.jsonArray.single().jsonObject.keys

            val js = served("/app.js")
            val read = (listOf("function decidedRow(", "function renderDecided(").joinToString("") { functionBody(js, it) })
                .let { Regex("\\bit\\.(\\w+)").findAll(it).map { m -> m.groupValues[1] }.toSet() }
            assertTrue(served.containsAll(read), "app.js reads $read, served $served")
            assertContains(read.joinToString(","), "path", "title", "excerpt", "status", "revision", "reviewedAt", "reviewedBy", "reviewReason")
        }
    }
}
