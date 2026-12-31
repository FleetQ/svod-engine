package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer opens the note named by `#note=<path>&vault=<id>` and copies such a link. There is
 * no JS test runner by design (ADR-0008), so this checks the served markup and script as text.
 */
class WebViewerNoteLinkTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun asset(path: String): String = serve().use { fx ->
        val r = fx.get(path)
        assertEquals(200, r.statusCode())
        r.body().replace("\r\n", "\n")
    }

    private fun script(): String = asset("/app.js")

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

    private fun assertInOrder(text: String, vararg needles: String) {
        var from = 0
        for (n in needles) {
            val at = text.indexOf(n, from)
            assertTrue(at >= 0, "must contain, in order: $n")
            from = at + n.length
        }
    }

    @Test
    fun `the link is read with a guarded decode, on load and on hashchange`() {
        val js = script()
        assertContains(js, "let noteTarget = null", "let vaultSettled = false")
        val read = functionBody(js, "function readNoteLink(")
        assertContains(read, "location.hash.startsWith(\"#note=\")", "split(\"&\")", "\"vault=\"", "noteTarget = null")
        assertInOrder(read, "try {", "decodeURIComponent(", "catch")
        assertTrue("innerHTML" !in read && "querySelector" !in read, "the link's values are untrusted")
        assertContains(js, "window.addEventListener(\"hashchange\", () => { readNoteLink(); followNoteLink(); });")
        assertContains(js, "document.addEventListener(\"input\", (ev) => { if (!ev.target.closest(\".bar\")) noteTarget = null; });")
        assertContains(js, "  readNoteLink();\n  readReviewLink();\n  connect();\n})();")
    }

    @Test
    fun `the note opens only once the vault is settled`() {
        val js = script()
        val connect = functionBody(js, "async function connect(")
        assertInOrder(connect, "vaultSettled = false;", "await fetch(", "await loadVaults()", "vaultSettled = true;",
            "loadReview();", "followNoteLink();", "connectWs();")
        assertContains(functionBody(js, "function showLocked("), "vaultSettled = false;")
        assertContains(functionBody(js, "function followNoteLink("),
            "if (!noteTarget || wasOnline !== true || !vaultSettled) return;")
    }

    @Test
    fun `the linked vault is chosen and unsaved work is still protected`() {
        val js = script()
        assertContains(functionBody(js, "async function loadVaults("),
            "const current = vaultId || (hasUnsavedWork() ? defaultId : \"\") || noteTarget?.vault;")
        val follow = functionBody(js, "function followNoteLink(")
        assertContains(follow, "vaults.some(", "not available with this key or on this engine")
        assertInOrder(follow, "picker.value = vault;", "picker.dispatchEvent(new Event(\"change\"))",
            "if (vaultId !== vault) {", "noteTarget = null;", "return;", "openLinkedNote(path)")
        assertTrue("resetVaultState" !in follow, "the change handler does the switch, with its confirm")
        val unavailable = functionBody(js, "function showNoteUnavailable(")
        assertContains(unavailable, "noteSeq++", "classList.remove(\"hidden\")", "\$(\"notePath\").textContent",
            "\$(\"noteContent\").textContent", "\$(\"noteMeta\").textContent = \"\"", "\$(\"noteHistory\")",
            "\$(\"noteLinks\")", "removeAttribute(\"aria-busy\")", "\$(\"noteCopy\").hidden = true")
        assertTrue("innerHTML = path" !in unavailable)
        // The Retire and "Who received this" controls of the note shown before must not act on this message.
        assertInOrder(unavailable, "resetRetire();", "resetRecalls();", "\$(\"recallLoad\").disabled = true;")
    }

    @Test
    fun `a missing note says so`() {
        val open = functionBody(script(), "async function openNote(path, from)")
        assertContains(open, "fr.status === 404",
            "This note is not in this vault. It may have been moved, renamed or deleted.", "(note unavailable)",
            "retryButton(() => openNote(path))")
        assertInOrder(open, "noteTarget = null;", "\$(\"noteCopy\").hidden = true;",
            "\$(\"noteCopyMsg\").textContent = \"\";", "try {", "\$(\"noteCopy\").hidden = false;")

        val path = "dir/a note & #1.md"
        serve().use { fx ->
            runBlocking { fx.engine.write(path, "# A", null, Author("ui", "ui@svod.local")) }
            assertEquals(200, fx.get("/api/v1/file?path=${ApiFixture.enc(path)}").statusCode())
            assertEquals(404, fx.get("/api/v1/file?path=${ApiFixture.enc("dir/none & #2.md")}").statusCode())
        }
    }

    @Test
    fun `the copied link holds the path and vault and never a key`() {
        val link = functionBody(script(), "function noteLink(")
        assertContains(link, "new URL(base, location.href)", ".origin", ".pathname", "\"#note=\"",
            "encodeURIComponent(path).replace(/%2F/g, \"/\")", "\"&vault=\" + encodeURIComponent(vaultId)")
        for (forbidden in listOf("apiKey", "keyEl", "keyStoreKey", "sessionStorage", "location.search")) {
            assertTrue(forbidden !in link, "noteLink must not mention $forbidden")
        }
    }

    @Test
    fun `the Copy link button is hidden until a note is loaded and reports the result`() {
        val html = asset("/")
        assertInOrder(html, "id=\"notePath\"",
            "<button type=\"button\" id=\"noteCopy\" class=\"ghost linkish copy-link\" hidden>Copy link</button>",
            "id=\"noteBack\"", "<p id=\"noteCopyMsg\" class=\"muted note-meta\" role=\"status\"></p>", "id=\"noteContent\"")
        val js = script()
        val click = js.substringAfter("\$(\"noteCopy\").addEventListener(\"click\"", "").substringBefore("\n  });\n")
        assertContains(click, "noteLink(\$(\"notePath\").textContent)", "await navigator.clipboard.writeText(link)",
            "seq === noteSeq", "\"Link copied.\"", "window.prompt(\"Copy this link:\", link)")
        assertContains(functionBody(js, "function resetVaultState("),
            "\$(\"noteCopy\").hidden = true;", "\$(\"noteCopyMsg\").textContent = \"\";")
        val css = asset("/style.css")
        assertContains(css, "button.ghost.linkish.copy-link[hidden] { display: none; }", "#noteCopyMsg:empty { display: none; }")
    }

    @Test
    fun `following a link changes nothing`() {
        val js = script()
        for (declaration in listOf("function readNoteLink(", "function followNoteLink(")) {
            val body = functionBody(js, declaration)
            for (forbidden in listOf("act(", "postReview(", "send(", "api(", "fetch(", ".click()")) {
                assertTrue(forbidden !in body, "$declaration must not call $forbidden")
            }
        }
    }
}
