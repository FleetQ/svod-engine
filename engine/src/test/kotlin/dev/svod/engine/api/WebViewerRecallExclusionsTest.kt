package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The "left out of default recall" message over an open note in the reference viewer. There is no JS test
 * runner by design (ADR-0008), so this serves the real viewer folder and checks its files as text.
 */
class WebViewerRecallExclusionsTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun asset(path: String): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))
            .use { it.get(path).body().replace("\r\n", "\n") }

    private fun functionBody(source: String, declaration: String): String {
        val start = source.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = source.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return source.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (needle in needles) assertTrue(text.contains(needle), "expected '$needle' in:\n$text")
    }

    @Test
    fun `a hidden region sits between the note heading and its meta line`() {
        val html = asset("/")
        val region = "<div id=\"noteExclusions\" class=\"note-exclusions\" role=\"region\" " +
            "aria-label=\"Why default recall leaves this note out\" hidden></div>"
        assertContains(html, region)
        val at = html.indexOf(region)
        assertTrue(html.indexOf("id=\"noteHeading\"") < at && at < html.indexOf("id=\"noteMeta\""), "region order")
    }

    @Test
    fun `the message is drawn for the latest note only and cleared with it`() {
        val js = asset("/app.js")
        val open = functionBody(js, "async function openNote(path, from)")
        assertContains(open, "renderExclusions([]);", "renderExclusions(f.recallExclusions);")
        assertTrue(open.indexOf("renderExclusions([]);") < open.indexOf("try {"), "cleared before the note loads")
        assertTrue(open.indexOf("seq !== noteSeq") < open.indexOf("renderExclusions(f.recallExclusions);"), "late replies dropped")
        assertContains(functionBody(js, "function resetVaultState("), "renderExclusions([]);")
        assertContains(functionBody(js, "function showNoteMessage(path, text)"), "renderExclusions([]);")
    }

    @Test
    fun `every reason is written as text and only a resolved replacement is a button`() {
        val render = functionBody(asset("/app.js"), "function renderExclusions(list)")
        assertContains(
            render,
            "\"Left out of default recall:\"",
            "\"private note\"", "\"captured session\"", "\"draft under messy/\"", "\"revoked\"",
            "\"superseded by \"", "expired on ", "\"waiting for review (provisional)\"",
            "|| x.reason",
            "x.expiredAt.split(\"T\")[0]",
            "if (x.supersededByPath)",
            "linkButton(x.supersededByPath, () => openLinkedNote(x.supersededByPath))",
            "not found in this vault, or several notes share the name",
            "box.hidden = !",
        )
        assertTrue(render.split("linkButton(").size == 2, "one button only")
        assertTrue(!render.contains("innerHTML"), "frontmatter is untrusted")
    }

    @Test
    fun `the region hides, wraps and has 44px touch targets`() {
        val css = asset("/style.css")
        assertContains(css, ".note-exclusions[hidden] { display: none; }")
        assertTrue(Regex("""\n\.note-exclusions \{[^}]*flex: none[^}]*overflow-wrap: anywhere""").containsMatchIn(css))
        assertTrue(Regex("""\n\.note-exclusions \{[^}]*overflow: auto; max-height: 22vh""").containsMatchIn(css), "a long name scrolls")
        val touch = css.substring(css.indexOf("44px tap targets"))
        assertTrue(
            Regex("""\.note-exclusions button\.ghost\.linkish \{[^}]*min-height: 44px""").containsMatchIn(touch),
            "a touch rule sizes the link button",
        )
    }
}
