package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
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
 * The reference viewer opens the note named by `#note=<path>&vault=<id>` and copies such a link from the
 * open note. There is no JS test runner by design (ADR-0008), so this checks the served files.
 */
class WebViewerNoteLinkTest {

    private val UI = Author("ui", "ui@svod.local")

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
        assertContains(js, "let noteTarget = null")
        val read = functionBody(js, "function readNoteLink(")
        assertInOrder(read, "location.hash.startsWith(\"#note=\")", "noteTarget = null;", ".split(\"&\")",
            "try {", "decodeURIComponent(", "catch")
        assertTrue("innerHTML" !in read && "querySelector" !in read, "the link is untrusted text")
        assertContains(js, "addEventListener(\"hashchange\", () => { readNoteLink(); followNoteLink(); });")
        assertContains(js, "document.addEventListener(\"input\", (ev) => { if (!ev.target.closest(\".bar\")) noteTarget = null; });")
        assertContains(js, "  readNoteLink();\n  readReviewLink();\n  connect();\n})();")
    }

    @Test
    fun `the note opens only once the vault is settled`() {
        val js = script()
        assertContains(js, "let vaultSettled = false")
        val connect = functionBody(js, "async function connect()")
        assertInOrder(connect, "vaultSettled = false;", "await loadVaults()", "vaultSettled = true;",
            "loadBrowse();", "followNoteLink();", "connectWs();")
        assertContains(functionBody(js, "function followNoteLink("),
            "if (!noteTarget || wasOnline !== true || !vaultSettled) return;")
        assertContains(functionBody(js, "function showLocked("), "vaultSettled = false;")
    }

    @Test
    fun `the linked vault is chosen and unsaved work is still protected`() {
        val js = script()
        assertContains(functionBody(js, "async function loadVaults("),
            "const current = vaultId || (hasUnsavedWork() ? defaultId : \"\") || noteTarget?.vault;")
        val follow = functionBody(js, "function followNoteLink(")
        assertInOrder(follow, "!vaults.some(", "not available with this key or on this engine", "return;",
            "\$(\"vaultPicker\")", "dispatchEvent(new Event(\"change\"))", "if (vaultId !== vault)", "noteTarget = null;",
            "return;", "openLinkedNote(path)")
        assertTrue("resetVaultState(" !in follow && "vaultId = " !in follow, "switching goes through the picker's handler")
        val show = functionBody(js, "function showNoteMessage(")
        assertContains(show, "noteSeq++", "\$(\"notePath\").textContent = path;", "\$(\"noteContent\").textContent = text;",
            "\$(\"noteCopy\").hidden = true;", "removeAttribute(\"aria-busy\")", "resetRetire();", "resetRecalls();")
        assertTrue("innerHTML" !in show, "the path is untrusted text")
    }

    @Test
    fun `an unavailable vault takes scroll and focus once and a failed vault list is told apart`() {
        val js = script()
        assertContains(functionBody(js, "function readNoteLink("), "noteTargetShown = false;")
        assertInOrder(functionBody(js, "function showNoteMessage("),
            "if (!noteTargetShown) revealPane(\"noteHeading\");", "noteTargetShown = true;")
        assertInOrder(functionBody(js, "function followNoteLink("),
            "if (vault && vault !== vaultId && !vaults.some(", "vaults.length", "This engine gave no list of vaults")
    }

    @Test
    fun `a link waits while an engine URL or key is half typed`() {
        assertInOrder(functionBody(script(), "function followNoteLink("),
            "document.activeElement?.closest(\".bar\")", "endpointEl.value.trim()", "!== base",
            "keyEl.value.trim() !== apiKey", "return;", "showNoteMessage(", "openLinkedNote(path)")
    }

    @Test
    fun `a missing note says so`() = runBlocking<Unit> {
        val open = functionBody(script(), "async function openNote(path, from)")
        assertContains(open, "noteTarget = null;", "fr.status === 404",
            "This note is not in this vault. It may have been moved, renamed or deleted.",
            "(note unavailable)", "retryButton(() => openNote(path))")
        serve().use { fx ->
            val path = "notes/a b & #c.md"
            fx.engine.write(path, "# A", null, UI)
            assertEquals(200, fx.get("/api/v1/file?path=${enc(path)}").statusCode())
            assertEquals(404, fx.get("/api/v1/file?path=${enc("notes/missing.md")}").statusCode())
        }
    }

    @Test
    fun `the copied link holds the path and vault and never a key`() {
        val link = functionBody(script(), "function noteLink(")
        assertContains(link, "new URL(base, location.href)", "origin", "pathname",
            "\"#note=\" + encodeURIComponent(path)", "\"&vault=\" + encodeURIComponent(vaultId)")
        for (secret in listOf("apiKey", "keyEl", "keyStoreKey", "sessionStorage", "location.search")) {
            assertTrue(secret !in link, "the link must not use $secret")
        }
    }

    @Test
    fun `the Copy link button is hidden until a note is loaded and reports the result`() {
        val html = asset("/")
        assertInOrder(html, "id=\"notePath\"",
            "<button type=\"button\" id=\"noteCopy\" class=\"ghost linkish copy-link\" hidden>Copy link</button>",
            "id=\"noteBack\"", "<p id=\"noteCopyMsg\" class=\"muted note-meta\" role=\"status\"></p>", "id=\"noteContent\"")
        val js = script()
        val click = js.substringAfter("\$(\"noteCopy\").addEventListener(\"click\"").substringBefore("\n  });\n")
        assertContains(click, "noteLink(\$(\"notePath\").textContent)", "navigator.clipboard.writeText(link)",
            "seq === noteSeq", "Link copied.", "window.prompt(\"Copy this link:\", link)")
        val open = functionBody(js, "async function openNote(path, from)")
        assertInOrder(open, "\$(\"noteCopy\").hidden = true;", "\$(\"noteCopyMsg\").textContent = \"\";",
            "if (seq !== noteSeq) return;", "\$(\"noteCopy\").hidden = false;")
        assertContains(functionBody(js, "function resetVaultState("),
            "\$(\"noteCopy\").hidden = true;", "\$(\"noteCopyMsg\").textContent = \"\";")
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
