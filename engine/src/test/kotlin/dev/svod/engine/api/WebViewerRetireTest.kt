package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Retiring an active memory from the reference viewer (examples/web-viewer). There is no JS test runner
 * by design (ADR-0008), so this serves the real viewer folder through the engine and checks the markup,
 * script and style as text.
 */
class WebViewerRetireTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun asset(path: String): String = serve().use { it.get(path).body().replace("\r\n", "\n") }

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
    fun `the note view has a hidden retire block and a separate status line`() {
        val html = asset("/")
        val start = html.indexOf("<div id=\"noteRetire\" class=\"note-retire\" hidden>")
        val message = html.indexOf("<p id=\"noteRetireMsg\" class=\"muted\" role=\"status\"></p>")
        assertTrue(start >= 0 && html.indexOf("id=\"noteMeta\"") < start, "after the note's meta line")
        assertTrue(message > start && message < html.indexOf("id=\"noteContent\""), "before the note's text")
        val block = html.substring(start, message)
        assertContains(
            block,
            ">Retire</button>", "id=\"noteRetireForm\" hidden", "id=\"noteRetireText\"",
            "class=\"review-reason\"", "maxlength=\"500\"", "placeholder=\"Reason (optional)\"", "aria-label=\"Reason (optional)\"",
            ">Retire memory</button>", ">Cancel</button>",
        )
        assertEquals(block.split("<div").size, block.split("</div>").size, "the status line is outside the hidden block")
    }

    @Test
    fun `opening a note resets the retire state and arms it only for the latest reply`() {
        val js = asset("/app.js")
        val open = functionBody(js, "async function openNote(path, from)")
        val reset = open.indexOf("resetRetire();")
        val check = open.indexOf("if (seq !== noteSeq) return;")
        assertTrue(reset >= 0 && reset < open.indexOf("await "), "reset before loading")
        assertTrue(check >= 0 && open.indexOf("armRetire(") > check, "armed after the noteSeq check")
        assertContains(functionBody(js, "function resetVaultState("), "resetRetire();")
        assertContains(functionBody(js, "function hasUnsavedWork()"), "noteRetireReason", ".trim()")
    }

    @Test
    fun `only an active memory that can be reopened is offered`() {
        val js = asset("/app.js")
        assertContains(functionBody(js, "function frontmatterValues(content)"), "splitNote(content).head", ".toLowerCase()")
        assertContains(
            functionBody(js, "function canRetire(path, meta)"),
            "\"active\"", "superseded_by", "supersededBy", "private",
            "expires_at", "expiresAt", "expires", "\"messy/sessions/\"", "\".trash/\"",
        )
        assertContains(js, "[\"policy\", \"preference\", \"fact\", \"episode\", \"procedure\"]")
        assertContains(functionBody(js, "function showRetire(path, reason)"), "This note cannot be retired here.")
    }

    @Test
    fun `retiring is the decline action with the revision on screen and the typed reason`() {
        val js = asset("/app.js")
        val submit = functionBody(js, "async function submitRetire()")
        assertContains(
            submit,
            "postReview(path, \"decline\", revision, reason)", "noteRetireReason", "reviewMsg.textContent",
            "await openNote(path)", "loadReview()", "\$(\"noteHeading\").focus(",
            "Retired. It is under Recently decided, where you can reopen it.",
        )
        assertFalse(submit.contains("await act(") || submit.contains(" act(path"), "act() writes to the review pane and moves focus there")
        assertTrue(submit.split("moved()) return;").size - 1 >= 4, "checked after each await")
        assertContains(submit, "base !== engine || vaultId !== vault")
    }

    @Test
    fun `the confirmation says what retiring does`() {
        val show = functionBody(asset("/app.js"), "function showRetire(path, reason)")
        assertContains(
            show,
            "recall", "stays in git", "Recently decided", "reopened",
            "cannot store it again through remember, even in slightly different words",
            "\"procedure\"", "cannot store the same text again through remember",
        )
    }

    @Test
    fun `each refusal has its own message`() {
        val submit = functionBody(asset("/app.js"), "async function submitRetire()")
        assertContains(
            submit,
            "r.status === 409", "\"superseded\"", "This note changed since it was opened.", "linkButton(\"Reload\"",
            "r.status === 403", "\"not_approver\"", "needs a writer or admin",
            "r.status === 401", "An API key is needed", "errorText(r", "setRetireBusy(false)",
        )
    }

    @Test
    fun `an empty status line takes no space and the retire block can be hidden`() {
        val css = asset("/style.css")
        assertContains(css, ".note-retire[hidden] { display: none; }", "#noteRetireMsg:empty { margin: 0; }")
        assertFalse(css.contains("rules pane (read-only)"))
    }
}
