package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The viewer's side of `memory.approvers`, checked in the served source (no JS test runner, ADR-0008). */
class WebViewerApproversTest {

    private val js: String by lazy {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = dir.toString())).use { fx ->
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

    @Test
    fun `a row says who can decide it, escaped`() {
        assertContains(functionBody("function reviewRow("),
            "meta.push(\"can be decided by \" + esc(it.approvers.join(\", \")) + \" or an admin\")")
    }

    @Test
    fun `the buttons of a row the caller cannot decide are disabled with a reason`() {
        assertContains(functionBody("function syncReviewButtons("),
            "reviewItems.get(path)", "reviewed.get(path)", "canReview === false",
            ".review-actions button[data-action], [data-review-edit], .review-edit button[data-edit-action='save']", "b.disabled = true;",
            "Only the folder's approvers or an admin can decide this")
    }

    @Test
    fun `a kept correction can be cancelled by a caller who cannot decide`() {
        val barred = functionBody("function syncReviewButtons(").substringAfter("canReview === false")
        assertTrue(".review-edit button\"" !in barred, "Cancel must not be disabled")
        assertContains(js, "(edit.disabled ? row.querySelector(\"[data-review-toggle]\") : edit).focus();")
    }

    @Test
    fun `select all skips rows the caller cannot decide`() {
        assertContains(functionBody("function bulkEligible("), "it.canReview !== false")
    }

    @Test
    fun `the refusal shows the server's message`() {
        assertContains(functionBody("async function act("), "j.error === \"not_approver\"", "j.message")
    }

    @Test
    fun `no correction is saved when the approval would be refused`() {
        val save = functionBody("async function saveAndApprove(")
        val guard = save.indexOf("item.canReview === false")
        assertTrue(guard in 0 until save.indexOf("method: \"PUT\""), "returns before the save")
    }

    @Test
    fun `a batch skips a refused row and goes on`() {
        val batch = functionBody("async function actOnSelected(")
        val barred = batch.indexOf("e.error === \"not_approver\"")
        val stop = batch.indexOf("r.status === 403) {\n          stopped")
        assertTrue(barred in 0 until stop, "handled before the stop for any other 403")
        assertContains(batch.substring(barred, stop), "barred.push(path)", "reviewSelected.delete(path)", "continue;")
        assertContains(batch, "const barred = [];", "barred.includes(n.path)", "+ waiting.length + barred.length",
            "- barred.length", "barred.slice(0, 5)", "barred.length > 5")
    }

    @Test
    fun `only an approval waits for the memory it supersedes`() {
        val held = functionBody("async function actOnSelected(")
            .substringAfter("for (const path of order)").substringBefore("waiting.push(path)")
        assertContains(held, "if (action === \"approve\" && relatedNotes(item).some(",
            // Select all skips a barred version, so it is not in the batch to be refused.
            "reviewItems.get(n.path)?.canReview === false")
    }
}
