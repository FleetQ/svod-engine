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
 * The reference viewer's "engine unreachable" overlay: it must announce itself, keep keyboard users
 * out of the panes behind it, move focus to Retry once, and give start-up help that suits where the
 * engine runs. There is no JS test runner by design (ADR-0008), so this checks the served files.
 */
class WebViewerOfflineTest {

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

    private fun offlineBlock(html: String): String {
        val start = html.indexOf("<div id=\"offline\"")
        assertTrue(start >= 0, "the offline overlay is present")
        val end = html.indexOf("<script", start)
        assertTrue(end > start, "the overlay comes before the script tag")
        return html.substring(start, end)
    }

    @Test
    fun `the offline overlay announces itself`() {
        val block = offlineBlock(page("/"))
        assertTrue(Regex("""id="offlineMsg"[^>]*role="alert"""").containsMatchIn(block), "the outage message is a live region")
        assertTrue(block.contains("id=\"offlineUrl\""), "the engine URL is still shown")
        assertTrue(block.contains("<button id=\"retry\" type=\"button\">"), "Retry is a plain button")
    }

    @Test
    fun `start-up help covers more than macOS`() {
        val block = offlineBlock(page("/"))
        val local = block.indexOf("id=\"offlineLocal\"")
        val remote = block.indexOf("id=\"offlineRemote\"")
        assertTrue(local >= 0, "there is local start-up help")
        assertTrue(remote >= 0, "there is help for a remote engine")
        val localPart = if (remote > local) block.substring(local, remote) else block.substring(local)
        assertTrue(localPart.contains("launchctl kickstart"), "macOS command")
        assertTrue(localPart.contains("systemctl --user start svod"), "Linux command")
        assertTrue(localPart.contains("config.json"), "run-the-binary command")
        val remoteTag = block.substring(remote, block.indexOf('>', remote))
        assertTrue(remoteTag.contains("hidden"), "the remote help starts hidden")
        assertTrue(block.contains("Ask whoever runs it"), "the remote help says who can start it")
    }

    @Test
    fun `going offline makes main inert and focuses Retry once`() {
        val js = page("/app.js")
        val start = js.indexOf("function setConnected")
        assertTrue(start >= 0, "setConnected exists")
        val end = js.indexOf("\n  function ", start + 1)
        val body = js.substring(start, if (end > start) end else js.length)
        assertTrue(body.contains(".inert = !on"), "the panes behind the overlay are inert while offline")
        assertTrue(body.contains("\$(\"retry\").focus("), "Retry gets focus")
        assertTrue(body.contains("wasOnline !== false"), "focus moves only on the transition to offline")
        assertTrue(body.contains("closest(\".bar\")"), "focus is not taken from the header inputs")
        assertTrue(body.contains("offlineMsg"), "the live region text is set when going offline")
        assertTrue(js.contains("let wasOnline = null"), "the previous state is remembered")
    }

    @Test
    fun `help depends on where the engine runs`() {
        val js = page("/app.js")
        assertTrue(js.contains("new URL(base).hostname"), "the engine host is read from the URL")
        for (h in listOf("\"127.0.0.1\"", "\"localhost\"", "\"[::1]\"")) assertTrue(js.contains(h), "loopback host $h")
        assertTrue(js.contains("\$(\"offlineLocal\").hidden"), "local help is toggled")
        assertTrue(js.contains("\$(\"offlineRemote\").hidden"), "remote help is toggled")
    }

    @Test
    fun `touch block is still the last rule`() {
        val css = page("/style.css")
        val help = css.indexOf(".offline ul")
        assertTrue(help >= 0, "there is a rule for the offline help list")
        val touch = css.lastIndexOf("44px tap targets")
        assertTrue(touch > help, "the touch block comes after the offline rules")
        val coarse = css.indexOf("@media (pointer: coarse)", touch)
        assertTrue(coarse > touch, "the touch block is a coarse-pointer media rule")
        assertTrue(css.indexOf("@media", coarse + 1) < 0, "nothing follows the touch block")
    }
}
