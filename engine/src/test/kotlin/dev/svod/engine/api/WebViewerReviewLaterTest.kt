package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's Memory review pane can set a waiting memory aside until a date ("Later").
 * There is no JS test runner by design (ADR-0008), so this checks the served files.
 */
class WebViewerReviewLaterTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun served(path: String): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString())).use { fx ->
            val r = fx.get(path)
            assertEquals(200, r.statusCode())
            r.body().replace("\r\n", "\n")
        }

    private val js by lazy { served("/app.js") }

    private fun functionBody(declaration: String): String {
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
    fun `the pane ships the date and the batch button`() {
        val pane = served("/index.html").substringAfter("id=\"reviewBulk\"").substringBefore("id=\"reviewList\"")
        assertContains(pane, "Later until", "type=\"date\" id=\"reviewLaterDate\"", "id=\"reviewLaterSelected\"", "Later selected")
        val tag = pane.substringAfter("id=\"reviewLaterSelected\"").substringBefore(">")
        assertTrue("disabled" in tag, "starts disabled")
        assertContains(served("/style.css").substringAfter("44px tap targets"), ".review-bulk input[type=\"date\"] { min-height: 44px;")
        assertContains(js, "\$(\"reviewLaterSelected\").addEventListener(\"click\", () => actOnSelected(\"defer\"))")
        assertContains(js, "laterDate.value = utcDay(7)")
        assertContains(functionBody("function syncLaterDate("), "laterDate.min = utcDay(1)", "laterDate.max = utcDay(365)")
        assertContains(functionBody("function renderReview("), "syncLaterDate()")
    }

    @Test
    fun `a waiting row has Later and a deferred row shows its return date escaped`() {
        val row = functionBody("function reviewRow(")
        assertContains(row, "data-action=\"defer\" aria-label=\"Later \${esc(it.path)}\">Later</button>",
            "back on \${esc(it.deferredUntil)}", "\" later\"", "!later && typeof it.waitDays === \"number\"")
        assertContains(functionBody("function syncReviewButtons("), "b.dataset.action === \"defer\"")
    }

    @Test
    fun `until is sent only for defer and a deferred row is not treated as decided`() {
        val post = functionBody("async function postReview(")
        assertContains(post, "action === \"defer\" ? { until: laterDate.value }", "action !== \"defer\" && reason")
        val act = functionBody("async function act(")
        assertContains(act, "if (action !== \"defer\") reviewReasons.delete(path);",
            "else if (action !== \"defer\") reviewed.set(path", "set aside, back on", "j.error === \"not_waiting\"")
        assertTrue(act.indexOf("laterUntil()") in 0 until act.indexOf("postReview("), "the date is checked first")
    }

    @Test
    fun `a batch can defer without discarding reasons or passing an unsaved correction`() {
        val batch = functionBody("async function actOnSelected(")
        assertContains(batch, "laterUntil()", "Set aside \${picked.size}", "action === \"defer\" ? 0",
            "if (action !== \"defer\") {", "Set aside")
        assertContains(batch.substringBefore("if (held.length) {"),
            "action === \"defer\" ? [...picked.keys()].filter((path) => reviewEdits.has(path))")
        assertContains(batch, "deferredUntil && !picked.has(n.path)")
        assertContains(functionBody("function syncReviewBulk("), "\$(\"reviewLaterSelected\").disabled = off", "laterDate.disabled = bulkRunning")
        assertContains(functionBody("function bulkEligible("), "!it.deferredUntil")
    }

    @Test
    fun `focus moves to the next row when a row is set aside`() {
        assertContains(functionBody("function rowFocus("), "later: li.classList.contains(\"later\")")
        assertContains(functionBody("function settleFocus("), "mark.later || !row.classList.contains(\"later\")")
    }
}
