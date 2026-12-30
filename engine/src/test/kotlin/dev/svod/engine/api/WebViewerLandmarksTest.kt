package dev.svod.engine.api

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer must work with a screen reader and the keyboard: one h1, every pane named by
 * its h2, a skip link to main, and a polite live log for the agent activity feed (WCAG 1.3.1, 2.4.1,
 * 4.1.3). There is no browser in the test sandbox, so this checks the markup and stylesheet text.
 */
class WebViewerLandmarksTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun html(): String = Files.readString(viewerDir().resolve("index.html"))
    private fun css(): String = Files.readString(viewerDir().resolve("style.css"))

    @Test
    fun `the brand is the single h1 inside the header`() {
        val html = html()
        assertEquals(1, Regex("<h1[\\s>]").findAll(html).count(), "exactly one h1")
        val header = Regex("<header[^>]*>(.*?)</header>", RegexOption.DOT_MATCHES_ALL).find(html)
        assertNotNull(header, "the page has a header")
        assertTrue(Regex("<h1 class=\"name\">Svod</h1>").containsMatchIn(header.groupValues[1]), "the h1 is the brand")
    }

    @Test
    fun `a skip link is the first thing in body and targets main`() {
        val html = html()
        val bodyStart = html.indexOf("<body>")
        assertTrue(bodyStart >= 0, "the page has a plain <body> tag")
        val body = html.substring(bodyStart + "<body>".length).trimStart()
        assertTrue(
            body.startsWith("<a class=\"skip-link\" href=\"#main\">Skip to main content</a>"),
            "the skip link comes before the header",
        )
        assertTrue(Regex("<main[^>]*id=\"main\"[^>]*tabindex=\"-1\"").containsMatchIn(html), "main can take focus")
        val css = css()
        assertTrue(css.contains(".skip-link"), "the skip link is styled")
        assertTrue(css.contains(".skip-link:focus"), "the skip link appears on focus")
        assertTrue(Regex("main#main:focus\\s*\\{\\s*outline:\\s*none").containsMatchIn(css), "no ring around the whole grid")
    }

    @Test
    fun `every pane section is named by its h2`() {
        val html = html()
        val pairs = mapOf(
            "search-pane" to "searchHeading",
            "feed-pane" to "feedHeading",
            "diff-pane" to "diffHeading",
            "review-pane" to "reviewHeading",
            "similar-pane" to "similarHeading",
            "health-pane" to "healthHeading",
            "rules-pane" to "rulesHeading",
            "conflicts-pane" to "conflictsHeading",
            "trash-pane" to "trashHeading",
            "audit-pane" to "auditHeading",
        )
        for ((cls, heading) in pairs) {
            assertTrue(
                Regex("<section class=\"$cls\"[^>]*aria-labelledby=\"$heading\"").containsMatchIn(html),
                "section.$cls is labelled by #$heading",
            )
            assertTrue(Regex("<h2 id=\"$heading\"").containsMatchIn(html), "an h2 has id $heading")
        }
    }

    @Test
    fun `the activity feed is a polite log`() {
        val feed = Regex("<ol id=\"feed\"[^>]*>").find(html())
        assertNotNull(feed, "the feed list exists")
        val tag = feed.value
        assertTrue(tag.contains("role=\"log\""), "role=log")
        assertTrue(tag.contains("aria-live=\"polite\""), "polite announcements")
        assertTrue(tag.contains("aria-relevant=\"additions\""), "only additions are announced")
        assertTrue(tag.contains("aria-labelledby=\"feedHeading\""), "the log is named by its heading")
    }
}
