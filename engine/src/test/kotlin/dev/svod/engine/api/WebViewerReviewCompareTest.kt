package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's Memory review pane opens a waiting row to the full proposed note beside the
 * note it supersedes or contradicts. There is no JS test runner by design (ADR-0008), so this checks
 * the served files, plus the endpoints the pane reads.
 */
class WebViewerReviewCompareTest {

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
    fun `a review row can be expanded`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function reviewRow("),
            "<button type=\"button\" class=\"ghost\" data-review-toggle aria-expanded=\"false\"",
            "aria-label=\"\${label} \${esc(it.path)}\"",
            "relatedNotes(it).length ? \"Read and compare\" : \"Read in full\"")
        assertContains(functionBody(js, "function relatedNotes("),
            "it.supersedes", "it.contradicts", "split(\", \")", "path !== it.path")
        assertContains(functionBody(js, "function markOpen("),
            "classList.add(\"open\")", "setAttribute(\"aria-expanded\", \"true\")", "\"Close\"")
        assertContains(functionBody(js, "function openReviewRow("), "openReview = it.path", "review-detail")
        assertContains(functionBody(js, "function closeReviewRow("),
            "openReview = null", "reviewDetail = null", "reviewDetailSeq++")
        assertContains(js, "button[data-review-toggle]")
    }

    @Test
    fun `a waiting row says who changed it last and how long it has waited`() {
        val row = functionBody(served("/app.js"), "function reviewRow(")
        assertContains(row, "it.agent", "it.author", "it.waitDays", "\"last change by \"", "\"waiting less than a day\"",
            "\"waiting 1 day\"", "\"source \" + esc(it.source)")
        assertTrue("\"by \" + esc(it.source)" !in row, "the free-text source is not labelled 'by'")
        val block = row.substringAfter("if (!done) {").substringBefore("const actions")
        assertContains(block, "esc(it.agent)", "esc(it.author)", "it.waitDays")
    }

    @Test
    fun `a waiting row takes an optional reason that survives a redraw`() {
        val js = served("/app.js")
        val row = functionBody(js, "function reviewRow(")
        assertContains(row, "data-review-reason", "maxlength=\"500\"", "aria-label=\"Reason for \${esc(it.path)}, optional\"",
            "reason.value = reviewReasons.get(it.path) || \"\"")
        assertTrue(row.indexOf("data-review-reason") < row.indexOf("class=\"review-actions\""), "before the buttons")
        assertContains(js, "const reviewReasons = new Map();", "reviewReasons.set(")
        assertContains(functionBody(js, "function reviewView("), "[data-review-reason]", "selectionStart", "selectionEnd")
        assertContains(functionBody(js, "function restoreReviewRow("), "[data-review-reason]", "setSelectionRange(")
        assertContains(functionBody(js, "async function postReview("), "reason && reason.trim() ? { reason")
        assertContains(functionBody(js, "async function act("), "reviewReasons.delete(path)")
        assertContains(js, "reviewReasons.get(path)")
        assertContains(functionBody(js, "function resetLists("), "reviewReasons.clear()")
        assertContains(served("/style.css").substringAfter("44px tap targets"), ".review-reason { min-height: 44px; font-size: 16px; }")
    }

    @Test
    fun `the detail loads and renders notes as text only`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "async function fetchReviewNote("),
            "/api/v1/file?path=\${encodeURIComponent(path)}", "cache: \"no-store\"")
        assertContains(functionBody(js, "async function loadReviewDetail("),
            "Promise.all(", "fetchReviewNote", "seq !== reviewDetailSeq", "aria-busy")
        for (declaration in listOf("function renderReviewDetail(", "function reviewColumn(", "function renderLines(")) {
            val body = functionBody(js, declaration)
            assertTrue("innerHTML" !in body, "$declaration must not set innerHTML")
            assertContains(body, "textContent")
        }
        assertContains(functionBody(js, "function reviewColumn("),
            "pre.tabIndex = 0", "pre.setAttribute(\"role\", \"region\")", "pre.setAttribute(\"aria-label\"")
    }

    @Test
    fun `a missing target and a failed load are told apart`() {
        val js = served("/app.js")
        val column = functionBody(js, "function reviewColumn(")
        assertContains(column, "note.status === 404", "This note no longer exists at this path.",
            "Could not load this note.", "retryButton(")
        val load = functionBody(js, "async function loadReviewDetail(")
        assertContains(load, "status === 401", "showLocked();")
        assertContains(functionBody(js, "async function fetchReviewNote("), "console.error(")
        assertTrue("+ err" !in column && "\${err}" !in column, "the raw error is not shown")
    }

    @Test
    fun `an open row survives a queue reload and stays bound to the displayed revision`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function renderReview("),
            "reviewView()", "restoreReviewRow(view)", "no longer waiting for review", "reviewBusy.has(openReview)")
        assertContains(functionBody(js, "function restoreReviewRow("),
            "reviewDetail.revision === it.revision", "li.append(reviewDetail.node)",
            "This memory changed while you were reading it; the new version is shown below.",
            "refreshRelatedNotes(it)")
        assertContains(functionBody(js, "async function refreshRelatedNotes("), "The related note changed")
        assertContains(functionBody(js, "async function loadReviewDetail("),
            "proposal.revision !== it.revision", "changed since the list was loaded, reloading", "scheduleReview();")
        assertContains(functionBody(js, "function syncReviewButtons("),
            "reviewDetail.revision === li.dataset.revision", "reviewBusy.has(")
        val act = functionBody(js, "async function act(")
        assertContains(act, "reviewBusy.add(path)", "reviewBusy.delete(path)", ".review-actions button", "closeReviewRow()")
        assertContains(js, "reviewDetail.revision : li.dataset.revision")
        assertContains(functionBody(js, "function resetLists("),
            "openReview = null", "reviewDetail = null", "reviewDetailSeq++")
    }

    @Test
    fun `supersedes lines are marked, contradicts lines are not`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function markLines("), "replace(/\\r\$/, \"\")", "1000000", "return null")
        val render = functionBody(js, "function renderReviewDetail(")
        assertContains(render, "n.kind === \"supersedes\"", "markLines(", "Too long to mark the changed lines.",
            "\"del\"", "\"ins\"")
        assertContains(functionBody(js, "function renderLines("), "document.createElement(tag)")
    }

    @Test
    fun `the endpoints give the pane what it needs`(): Unit = runBlocking {
        fixture().use { fx ->
            val author = Author("ui", "ui@svod.local")
            val old = "memory/procedure/v1.md"
            val new = "memory/procedure/v2.md"
            val steps = (1..30).joinToString("\n") { "$it. Deploy step number $it" }
            val oldText = "---\ntype: procedure\nstatus: active\nsubject: deploy\n---\n$steps"
            val newText = "---\ntype: procedure\nstatus: provisional\nsubject: deploy\nsupersedes: $old\n---\n$steps\n31. Restart"
            fx.engine.write(old, oldText, null, author)
            fx.engine.write(new, newText, null, author)
            fx.index.waitIdle()

            val list = Json.parseToJsonElement(fx.get("/api/v1/memory/review?limit=100").body()).jsonObject
            val item = list["items"]!!.jsonArray.single().jsonObject
            assertEquals(old, item["supersedes"]!!.jsonPrimitive.content)
            assertTrue(item["excerpt"]!!.jsonPrimitive.content.length < newText.length, "the excerpt is cut")

            for ((path, text) in listOf(new to newText, old to oldText)) {
                val r = fx.get("/api/v1/file?path=${java.net.URLEncoder.encode(path, "UTF-8")}")
                assertEquals(200, r.statusCode(), r.body())
                val file = Json.parseToJsonElement(r.body()).jsonObject
                assertEquals(text, file["content"]!!.jsonPrimitive.content)
                if (path == new) assertEquals(item["revision"], file["revision"])
            }
            assertEquals(404, fx.get("/api/v1/file?path=memory%2Fprocedure%2Fgone.md").statusCode())
        }
    }

    @Test
    fun `the comparison is side by side when wide and stacked when narrow`() {
        val css = served("/style.css")
        assertContains(css,
            ".review-compare { display: grid; gap: 8px; grid-template-columns: repeat(auto-fit, minmax(min(100%, 300px), 1fr)); }",
            "content: \"+ \"", "content: \"- \"", ".review-item.open .excerpt { display: none; }")
        val wide = css.substringAfter("@media (min-width: 1500px) {").substringBefore("\n}\n")
        assertContains(wide, ".grid:has(.review-item.open)", "minmax(640px, 2fr)")
        assertTrue(css.indexOf(".review-compare") < css.indexOf("44px tap targets"), "the touch block stays last")
    }
}
