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
 * The reference viewer opens the Memory review row named by `#review=<path>`. There is no JS test runner by
 * design (ADR-0008), so this checks the served script.
 */
class WebViewerReviewLinkTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun script(): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString())).use { fx ->
            val r = fx.get("/app.js")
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
    fun `the link is read with a guarded decode, on load and on hashchange`() {
        val js = script()
        assertContains(js, "let reviewTarget = null")
        assertContains(functionBody(js, "function readReviewLink("),
            "location.hash.startsWith(\"#review=\")", "try {", "decodeURIComponent(", "catch")
        assertContains(js, "addEventListener(\"hashchange\", () => { readReviewLink(); loadReview(); });")
        assertContains(js, "  readReviewLink();\n  connect();\n})();")
    }

    @Test
    fun `the row is opened after the list is drawn`() {
        val js = script()
        assertContains(functionBody(js, "async function loadReview("),
            "if (seq === reviewSeq) { renderReview(j); followReviewLink(")
        val follow = functionBody(js, "function followReviewLink(")
        assertContains(follow, "reviewItems.get(reviewTarget)", "closeReviewRow()", "openReviewRow(li, it)",
            "scrollIntoView(", ".focus(", "reviewMsg.textContent", "not in the list shown", "another vault",
            "if (reviewMsg.textContent === reviewTargetMsg) reviewMsg.textContent = \"\";",
            "if (!reviewTargetShown) reviewMsg.scrollIntoView(")
        assertTrue(follow.indexOf("return;") < follow.indexOf("reviewTarget = null"), "a missing target is kept")
    }

    @Test
    fun `a click on the list drops the target and following a link decides nothing`() {
        val js = script()
        val click = js.substringAfter("reviewList.addEventListener(\"click\", (ev) => {").substringBefore("const editBtn")
        assertContains(click, "if (ev.target.closest(\".review-item\")) reviewTarget = null;")
        assertContains(functionBody(js, "async function actOnSelected("), "reviewTarget = null;")
        assertContains(js, "document.addEventListener(\"input\", (ev) => { if (!ev.target.closest(\".bar\")) reviewTarget = null; });")
        for (declaration in listOf("function readReviewLink(", "function followReviewLink(")) {
            val body = functionBody(js, declaration)
            for (forbidden in listOf("act(", "postReview(", "actOnSelected(", "api(", "send(", "fetch(", ".click()")) {
                assertTrue(forbidden !in body, "$declaration must not call $forbidden")
            }
        }
    }
}
