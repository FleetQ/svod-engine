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
 * The reference viewer's Memory review pane can narrow the loaded queue by agent, type, folder and
 * reason for waiting, and bulk decisions act only on the rows shown. There is no JS test runner by
 * design (ADR-0008), so this checks the served files.
 */
class WebViewerReviewFilterTest {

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

    private val selects = listOf("reviewFilterAgent", "reviewFilterType", "reviewFilterFolder", "reviewFilterCause")

    @Test
    fun `the pane ships the filters`() {
        val html = served("/index.html")
        val pane = html.substringAfter("id=\"reviewMsg\"").substringBefore("id=\"reviewBulk\"")
        val group = pane.substringAfter("id=\"reviewFilters\"", "").substringBefore(">")
        assertContains(group, "role=\"group\"", "aria-label=", "hidden")
        for ((id, any) in selects.zip(listOf("any agent", "any type", "any folder", "any reason"))) {
            val select = pane.substringAfter("<select id=\"$id\"", "").substringBefore("</select>")
            assertContains(select, "aria-label=", "<option value=\"\">$any</option>")
        }
        assertContains(pane.substringAfter("id=\"reviewFilterAgent\"").substringBefore(">"), "latest change")
        assertContains(pane.substringAfter("id=\"reviewFilterClear\"").substringBefore("</button>"), "hidden", "Clear filters")
        assertContains(pane.substringAfter("id=\"reviewFilterNote\"").substringBefore(">"), "class=\"muted\"", "role=\"status\"")
        assertContains(served("/style.css"), ".review-filters[hidden] { display: none; }")
    }

    @Test
    fun `the filter keys use the fields the queue returns`() {
        val js = served("/app.js")
        val table = js.substringAfter("const REVIEW_FILTERS = {", "").substringBefore("\n  };")
        assertContains(table, "it.agent || it.author || \"\"", "it.type || \"\"", "it.path", "it.reviewCauses",
            "split(\":\")[0]", "causeText(", "no agent recorded", "no type", "vault root", "no reason recorded")
        assertContains(functionBody(js, "function reviewShown("), "every(", "=== null", ".includes(")
        assertContains(functionBody(js, "function visibleReviewItems("), "!reviewed.has(it.path)", "reviewShown(it)")
    }

    @Test
    fun `option text is untrusted and a chosen value stays`() {
        val sync = functionBody(served("/app.js"), "function syncReviewFilter(")
        assertContains(sync, "createElement(\"option\")", ".textContent", "keys.add(chosen)",
            "select.dataset.options !== drawn", "\"=\" + ")
        assertTrue("innerHTML" !in sync, "option text is agent supplied")
    }

    @Test
    fun `only visible rows are selected and decided`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function syncReviewBulk("), "visibleReviewItems().filter(bulkEligible)")
        val selectAll = js.substringAfter("\$(\"reviewSelectAll\").addEventListener(\"change\"").substringBefore("\n  });")
        assertContains(selectAll, "visibleReviewItems()")
        val batch = functionBody(js, "async function actOnSelected(").substringBefore("window.confirm(")
        assertContains(batch, "[...reviewSelected].filter(", "reviewShown(", "if (!picked.size) return;")
        assertContains(functionBody(js, "function renderReview("), "untickHidden()", "syncReviewFilter()",
            "closeHiddenReviewRow()", "drawReviewRows()")
        assertContains(functionBody(js, "function untickHidden("), "!reviewShown(", "reviewSelected.delete(")
        assertContains(functionBody(js, "function redrawReview("), "reviewView()", "closeHiddenReviewRow()",
            "untickHidden()", "reviewMsg.textContent", "syncReviewFilter()", "syncReviewBulk()", "drawReviewRows()",
            "restoreReviewRow(view)", "reviewList.scrollTop = 0")
        assertContains(js, "reviewFilter[name] = ev.target.value ? ev.target.value.slice(1) : null;",
            "\$(\"reviewFilterAgent\").focus()")
    }

    @Test
    fun `an approval whose superseded memory is hidden waits`() {
        val held = functionBody(served("/app.js"), "async function actOnSelected(")
            .substringAfter("for (const path of order)").substringBefore("await postReview(")
        assertContains(held, "reviewItems.has(n.path) && !reviewShown(reviewItems.get(n.path))", "waiting.push(path)")
    }

    @Test
    fun `a row that a reload hides is announced`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function renderReview(").substringAfter("closeHiddenReviewRow()"),
            "changed and is now hidden by the filters", "reviewEdits.has(reading)", "your correction is kept")
        assertContains(functionBody(js, "function sayHidden("), "!reviewShown(", "now hidden by the filters")
        assertContains(functionBody(js, "async function act(").substringAfter("await loadReview()"), "sayHidden([path])")
        assertContains(functionBody(js, "async function actOnSelected(").substringAfter("await loadReview()"),
            "if (run === bulkSeq) sayHidden(order);")
    }

    @Test
    fun `partial coverage and an empty match are stated`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function syncReviewFilter("), "reviewTotal > reviewItems.size",
            "Showing \${", "The filters cover only the", "textContent !== note")
        assertContains(functionBody(js, "function renderReview("), "reviewTotal = total", "Nothing is waiting for review.")
        assertContains(functionBody(js, "function drawReviewRows("), "No loaded memory matches the filters.")
    }

    @Test
    fun `the filter follows the vault and review links`() {
        val js = served("/app.js")
        val vault = functionBody(js, "function resetVaultState(")
        assertContains(vault.substringAfter("if (!keepDrafts) {").substringBefore("}"), "resetReviewFilter();")
        val lists = functionBody(js, "function resetLists(")
        assertContains(lists, "reviewTotal = 0;", "syncReviewFilter();")
        assertTrue("resetReviewFilter" !in lists, "a reconnect keeps the chosen filter")
        assertContains(functionBody(js, "function syncReviewBulk("), "REVIEW_FILTERS",
            ".disabled = bulkRunning || reviewBusy.size > 0")
        val link = functionBody(js, "function followReviewLink(")
        assertContains(link, "!reviewShown(", "resetReviewFilter()", "redrawReview()")
        assertTrue(link.indexOf("redrawReview()") < link.indexOf("reviewRowFor(reviewTarget)"))
    }
}
