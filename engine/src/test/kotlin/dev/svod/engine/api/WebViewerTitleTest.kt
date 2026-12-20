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
 * The reference viewer shows the number of memory items waiting for review in the browser tab
 * title, "(N) ", so a reviewer notices them from a background tab. There is no JS test runner by
 * design (ADR-0008), so this checks the served script.
 */
class WebViewerTitleTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun appJs(): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString())).use { fx ->
            val r = fx.get("/app.js")
            assertEquals(200, r.statusCode())
            r.body()
        }

    private fun functionBody(js: String, header: String): String {
        val start = js.indexOf(header)
        assertTrue(start >= 0, "$header is defined")
        val next = js.indexOf("\n  function ", start + header.length)
        val nextAsync = js.indexOf("\n  async function ", start + header.length)
        val end = listOf(next, nextAsync).filter { it >= 0 }.minOrNull() ?: js.length
        return js.substring(start, end)
    }

    @Test
    fun `the tab title helper is defined`() {
        val js = appJs()
        assertTrue(js.contains("const baseTitle = document.title;"), "the original title is remembered")
        assertTrue(js.contains("function reviewTitle(n)"), "a pure helper builds the title")
        assertTrue(js.contains("`(\${n}) \${baseTitle}`"), "the count is a \"(N) \" prefix")
    }

    @Test
    fun `the title follows the review total and clears on failure`() {
        val js = appJs()
        assertTrue(functionBody(js, "function renderReview(").contains("document.title = reviewTitle(total);"),
            "renderReview sets the title from the server total")
        val load = functionBody(js, "async function loadReview(")
        assertTrue(load.contains("if (!r.ok) {"), "loadReview has a failed-response branch")
        val failed = load.substring(load.indexOf("if (!r.ok) {"))
        assertTrue(failed.substringBefore("return;").contains("document.title = reviewTitle(0);"),
            "a failed review list clears the count from the title")
        assertTrue(load.contains("} catch (err) {"), "loadReview has a network-error branch")
        assertTrue(load.substringAfter("} catch (err) {").contains("document.title = reviewTitle(0);"),
            "a network error clears the count from the title")
    }

    @Test
    fun `locking or reloading clears the title`() {
        val js = appJs()
        assertTrue(functionBody(js, "function resetLists(").contains("document.title = reviewTitle(0);"),
            "resetLists (used by showLocked and showLoading) restores the title")
    }
}
