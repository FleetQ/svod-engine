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
 * The review, conflicts and trash panes keep keyboard focus after an action or a list reload.
 * There is no JS test runner by design (ADR-0008), so this checks the served source.
 */
class WebViewerListFocusTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun fixture() =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private val js: String by lazy {
        fixture().use { fx ->
            val r = fx.get("/app.js")
            assertEquals(200, r.statusCode())
            r.body().replace("\r\n", "\n")
        }
    }

    private fun functionBody(declaration: String): String {
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = js.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return js.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (n in needles) assertTrue(text.contains(n), "must contain: $n")
    }

    /** Each needle occurs, in this order. */
    private fun assertInOrder(text: String, vararg needles: String) {
        var from = 0
        for (n in needles) {
            val at = text.indexOf(n, from)
            assertTrue(at >= 0, "must contain, in order: $n")
            from = at + n.length
        }
    }

    @Test
    fun `a shared helper records the focused row and control`() {
        val mark = functionBody("function rowFocus(")
        assertContains(mark, "document.activeElement", "li[data-path]", "dataset.path", "classList.contains(\"done\")",
            "scrollTop", "after", "before")
        for (attribute in listOf("data-action", "data-review-edit", "data-review-toggle", "data-review-select",
            "data-review-reason", "data-edit-action", "data-conflict-action", "data-trash-action", "data-merge-side")) {
            assertContains(js, "\"$attribute\"")
        }
        functionBody("function settleFocus(")
    }

    @Test
    fun `review actions and reloads keep focus`() {
        // A focused open row must stay focused on a reload, not hand focus to its Close button.
        assertContains(functionBody("function reviewView("), "mark: rowFocus(reviewList)",
            "focused !== li && li.contains(focused)")
        assertContains(functionBody("function restoreReviewRow("),
            "settleFocus(reviewList, view.mark, \$(\"reviewRefresh\"))")
        assertInOrder(functionBody("function renderReview("), "Nothing is waiting for review.",
            "settleFocus(reviewList, view.mark, \$(\"reviewRefresh\"))", "return;")
        assertInOrder(functionBody("async function act("), "const mark = rowFocus(reviewList);", "b.disabled = true",
            "await loadReview()", "syncReviewButtons(drawn)", "settleFocus(reviewList, mark, \$(\"reviewRefresh\"))")
        val settle = "settleFocus(reviewList, mark, \$(\"reviewRefresh\"))"
        assertInOrder(functionBody("async function saveAndApprove("), "const mark = rowFocus(reviewList);",
            "reviewBusy.add(path)", "if (saved === null) {", "sync();", settle, "await act(path, \"approve\", saved",
            "vaultId !== vault) return;", settle)
    }

    @Test
    fun `the recently decided list keeps focus`() {
        val settle = "settleFocus(decidedList, mark, \$(\"reviewRefresh\"))"
        assertInOrder(functionBody("function renderDecided("), "const mark = rowFocus(decidedList);",
            "setPlaceholder(decidedList,", settle, "return;", "decidedList.replaceChildren(", settle)
        assertInOrder(functionBody("async function loadDecided("), "const mark = rowFocus(decidedList);",
            "setPlaceholder(decidedList, msg)", settle)
        // The button is enabled again before the settle, so a refused Reopen gets focus back.
        assertInOrder(functionBody("function decidedRow("), "data-action=\"reopen\"",
            "const mark = rowFocus(decidedList);", "button.disabled = true", "await act(", "await loadDecided()",
            "if (base !== engine || vaultId !== vault) return;", "button.disabled = false", settle)
        // All its rows are done, so a done neighbour can take focus there, but not in the queue.
        assertContains(functionBody("function settleFocus("),
            "(list === decidedList || !r.classList.contains(\"done\"))")
    }

    @Test
    fun `a reload refused for its key moves focus to the key button`() {
        assertInOrder(functionBody("function showLocked("), "const mark = rowFocus(list);",
            ".append(keyButton())", "settleFocus(list, mark, keyEl)")
    }

    @Test
    fun `the conflicts pane keeps focus`() {
        val settle = "settleFocus(conflictList, mark, \$(\"conflictRefresh\"))"
        assertInOrder(functionBody("function renderConflicts("), "const mark = rowFocus(conflictList);",
            "conflictList.innerHTML = \"\"", settle, "return;", "edit.setSelectionRange(", settle)
        assertContains(functionBody("function openConflictRow("), "pre.dataset.mergeSide = side")
        val resolve = functionBody("async function resolveConflict(")
        assertContains(resolve, "ack, mark = rowFocus(conflictList))",
            "resolveConflict(path, resolution, content, true, mark)")
        assertInOrder(resolve, "await loadConflicts()", "if (base === engine && vaultId === vault) $settle")
    }

    @Test
    fun `the trash pane keeps focus and scroll`() {
        val settle = "settleFocus(trashList, mark, \$(\"trashRefresh\"))"
        assertInOrder(functionBody("function renderTrash("), "const mark = rowFocus(trashList);",
            "const listTop = trashList.scrollTop;", "trashList.innerHTML = \"\"", settle, "return;",
            "trashList.scrollTop = listTop;", settle)
        assertInOrder(functionBody("async function restoreTrash("), "const mark = rowFocus(trashList);",
            "b.disabled = true", "await loadTrash()", "if (base === engine && vaultId === vault) $settle")
    }

    @Test
    fun `focus is never stolen and a neighbouring row gets it, not its button`() {
        val settle = functionBody("function settleFocus(")
        assertContains(settle, "if (!mark) return;", "document.body",
            "!(focused.disabled && list.contains(focused))", "mark.done", "mark.after",
            "mark.before", ".empty button", "refresh", "if (!row.hasAttribute(\"tabindex\")) row.tabIndex = -1;")
        // Focus on another row must be visible; the same row keeps the reader's scroll position.
        assertContains(settle, "if (!same) row.scrollIntoView({ block: \"nearest\" });")
        // The only control looked up in a row is the recorded one, on the same row.
        assertInOrder(settle, "const same = ", "same.querySelector(mark.selector)", "mark.after")
        assertEquals(1, Regex("""mark\.selector\)""").findAll(settle).count())
        val calls = Regex("""\.focus\(([^)]*)\)""").findAll(settle).map { it.groupValues[1] }.toList()
        assertTrue(calls.isNotEmpty() && calls.all { it == "{ preventScroll: true }" }, "got $calls")
    }
}
