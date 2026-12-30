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
 * The sticky jump bar of the reference viewer's one-column layout: one tap per pane on phones and
 * tablets. There is no JS test runner by design (ADR-0008), so this checks the served files.
 */
class WebViewerJumpBarTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun page(path: String): String = serve().use { fx ->
        val r = fx.get(path)
        assertEquals(200, r.statusCode())
        r.body()
    }

    private fun nav(html: String): String {
        val start = html.indexOf("<nav class=\"jump-bar\" aria-label=\"Jump to section\">")
        assertTrue(start >= 0, "the jump bar nav exists")
        val end = html.indexOf("</nav>", start)
        assertTrue(end > start, "the jump bar nav is closed")
        return html.substring(start, end)
    }

    /** The text of the block that opens at the first '{' after [from], by brace depth. */
    private fun block(css: String, from: Int): String {
        val open = css.indexOf('{', from)
        assertTrue(open >= 0, "a block opens after $from")
        var depth = 0
        for (i in open until css.length) {
            when (css[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return css.substring(open + 1, i) }
            }
        }
        error("unbalanced braces")
    }

    @Test
    fun `the jump bar is the first child of main`() {
        val html = page("/")
        val main = html.indexOf("<main class=\"grid\"")
        val nav = html.indexOf("<nav class=\"jump-bar\" aria-label=\"Jump to section\">")
        val search = html.indexOf("<section class=\"search-pane\"")
        assertTrue(main >= 0 && nav > main, "the nav comes after <main class=\"grid\" ...>")
        assertTrue(search > nav, "the nav comes before the search pane")
    }

    @Test
    fun `every jump link targets an existing section id`() {
        val html = page("/")
        val hrefs = Regex("href=\"#([a-z]+)\"").findAll(nav(html)).map { it.groupValues[1] }.toList()
        assertEquals(listOf("search", "activity", "review", "similar", "health", "rules", "conflicts", "trash", "audit"), hrefs)
        for (id in hrefs) {
            assertTrue(Regex("<section [^>]*id=\"$id\"").containsMatchIn(html), "a <section> has id=\"$id\"")
        }
    }

    @Test
    fun `the review link mirrors the review count`() {
        val html = page("/")
        val review = nav(html).substringAfter("href=\"#review\"").substringBefore("</a>")
        assertTrue(review.contains("<span id=\"jumpReviewCount\" class=\"jump-count\"></span>"), "the review link holds the count")
        val js = page("/app.js")
        assertTrue(Regex("\"jumpReviewCount\"").findAll(js).count() >= 3, "app.js sets and clears the mirrored count")
        assertTrue(js.contains("$(\"jumpReviewCount\").textContent = total ?"), "renderReview mirrors the total")
    }

    @Test
    fun `the jump bar shows only in the one-column layout`() {
        val css = page("/style.css")
        assertTrue(block(css, css.indexOf(".jump-bar {")).contains("display: none;"), "hidden by default")
        val media = block(css, css.indexOf("@media (max-width: 1100px)"))
        assertTrue(media.contains(".jump-bar {") && media.contains("display: flex"), "shown in the one-column layout")
        assertTrue(media.contains("position: sticky") && media.contains("top: var(--header-h)"), "sticky under the header")
        assertTrue(
            media.contains("scroll-padding-top: calc(var(--header-h) + var(--jump-h))"),
            "anchor jumps and scrollIntoView leave room for both sticky bars",
        )
        assertTrue(css.contains("--jump-h: 46px;") && css.contains("--jump-h: 57px;"), "the jump bar height is set for fine and coarse pointers")
    }

    @Test
    fun `jump links are 44px tap targets on touch screens and the touch block stays last`() {
        val css = page("/style.css")
        val comment = css.indexOf("44px tap targets")
        assertTrue(comment >= 0, "the touch block comment exists")
        val touch = block(css, comment)
        val rule = touch.substringAfter(".jump-bar a", "")
        assertTrue(rule.isNotEmpty() && rule.substringBefore("}").contains("min-height: 44px"), "jump links are 44px tall")
        assertTrue(css.lastIndexOf("@media") == css.indexOf("@media (pointer: coarse)", comment), "the touch block is still the last @media")
    }
}
