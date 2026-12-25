package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's Memory review pane lets a reviewer correct a waiting memory's text and then
 * approve the saved revision. There is no JS test runner by design (ADR-0008), so this checks the
 * served files, plus the two requests the pane sends.
 */
class WebViewerReviewEditTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun fixture() =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun served(path: String): String = fixture().use { fx ->
        val r = fx.get(path)
        assertEquals(200, r.statusCode())
        r.body().replace("\r\n", "\n")
    }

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

    @Test
    fun `a waiting row has an Edit button`() {
        val row = functionBody(served("/app.js"), "function reviewRow(")
        assertContains(row, "data-review-edit", "aria-label=\"Edit \${esc(it.path)}\"", "syncReviewButtons(li)")
    }

    @Test
    fun `the editor changes the body only and never uses innerHTML for note text`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function splitNote("),
            "/^\\uFEFF?---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n?/", "head", "body")
        val editor = functionBody(js, "function showReviewEditor(")
        assertContains(editor, "createElement(\"textarea\")", "\"merge-edit\"", "edit.spellcheck = false", "edit.value",
            "splitNote(proposal.content).body", "\"Corrected text for \" + path", "\"Save and approve\"", "\"Cancel\"",
            "textContent", "dataset.editAction", "setAttribute(\"aria-label\"")
        assertTrue("innerHTML" !in editor, "the editor must not set innerHTML")
    }

    @Test
    fun `save sends the shown revision and approves the saved one`() {
        val js = served("/app.js")
        val save = functionBody(js, "async function saveAndApprove(")
        assertContains(save, "method: \"PUT\"", "/api/v1/file?path=\${encodeURIComponent(path)}",
            "content: head + next, expectedRevision: revision", "reviewBusy.add(path)", "reviewBusy.delete(path)",
            "r.status === 409", "r.status === 401 || r.status === 403", "errorText(r, \"save failed\")",
            "act(path, \"approve\", saved, item", "Your correction is saved but not approved: ", "Decline")
        assertEquals(1, Regex("api\\(").findAll(save).count(), "the revision is never re-read from the file")
        assertContains(functionBody(js, "async function act("), "reviewEdits.delete(path)", "return ok;")
        assertContains(js, "saveAndApprove(path)", "button[data-review-edit]", "button[data-edit-action]")
    }

    @Test
    fun `an unsaved correction survives a reload and blocks a plain approve`() {
        val js = served("/app.js")
        assertContains(js, "const reviewEdits = new Map();", "reviewEdits.clear()")
        assertTrue("reviewEdits.clear()" !in functionBody(js, "function resetLists("), "a reconnect keeps typed text")
        assertContains(functionBody(js, "function renderReviewDetail("),
            "reviewEdits.get(proposal.path)", "showReviewEditor(node, proposal)", "your correction is kept")
        assertContains(functionBody(js, "function syncReviewButtons("),
            "reviewEdits.has(path)", "Save or cancel your correction first", ".review-edit button", "readOnly")
        assertContains(functionBody(js, "function closeReviewRow("), "reviewEdits.delete(openReview)")
        assertContains(functionBody(js, "function reviewView("), "[data-review-edit]", ".review-edit textarea", "scrollTop")
        assertContains(functionBody(js, "function placeReviewEditor("), "setSelectionRange(", "scrollTop", "style.height")
        assertContains(functionBody(js, "function restoreReviewRow("), "placeReviewEditor(")
        assertContains(functionBody(js, "async function refreshRelatedNotes("), "placeReviewEditor(")
    }

    @Test
    fun `a batch approve is refused while a ticked memory has an unsaved correction`() {
        val js = served("/app.js")
        val batch = functionBody(js, "async function actOnSelected(")
        val guard = batch.substringBefore("window.confirm(")
        assertContains(guard, "action === \"approve\" ? [...picked.keys()].filter((path) => reviewEdits.has(path))",
            "if (held.length) {", "Save or cancel", "Unsaved corrections that will be discarded")
        assertContains(guard.substringAfter("if (held.length) {").substringBefore("\n    }"), "return;")
        assertContains(batch.substringAfter("if (r.ok) {"), "reviewEdits.delete(path)")
        // No correction can be started or typed while the batch runs.
        assertContains(functionBody(js, "function syncReviewButtons("),
            "const busy = reviewBusy.has(path) || bulkRunning;", "[data-review-edit]", "const locked = !shown || busy;")
    }

    @Test
    fun `the editor is locked during a decision and an untouched one does not outlive a reset`() {
        val js = served("/app.js")
        val act = functionBody(js, "async function act(")
        val beforeRequest = act.substringBefore("await postReview(")
        assertTrue(beforeRequest.indexOf("reviewBusy.add(path)") in 0 until beforeRequest.indexOf("syncReviewButtons(row)"),
            "the textarea is read-only before the request is sent")
        assertContains(act.substringAfter("await loadReview()"), "syncReviewButtons(")
        assertContains(functionBody(js, "function resetLists("), "if (entry.text === null) reviewEdits.delete(path);")
        val save = functionBody(js, "async function saveAndApprove(")
        assertContains(save.substringAfter("reviewEdits.delete(path);").substringBefore("await act("),
            "reviewSelected.delete(path)")
    }

    private fun obj(body: String) = Json.parseToJsonElement(body).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private val agent = Author("claude", "claude@agents.svod.local")
    private val path = "memory/fact/port.md"
    private val original = "---\ntype: fact\nstatus: provisional\n---\nThe port is 80."
    private val corrected = "---\ntype: fact\nstatus: provisional\n---\nThe port is 8080."

    private fun write(content: String, expectedRevision: String) = JsonObject(
        mapOf("content" to JsonPrimitive(content), "expectedRevision" to JsonPrimitive(expectedRevision)),
    ).toString()

    private fun approve(fx: ApiFixture, revision: String) = fx.post(
        "/api/v1/memory/review",
        Json.encodeToString(MemoryReviewActionDto.serializer(), MemoryReviewActionDto(path, "approve", revision)),
    )

    private fun file(fx: ApiFixture) = obj(fx.get("/api/v1/file?path=${ApiFixture.enc(path)}").body())

    @Test
    fun `the edit then approve requests keep both texts in history`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.engine.write(path, original, null, agent)
            fx.index.waitIdle()

            val put = fx.put("/api/v1/file?path=${ApiFixture.enc(path)}", write(corrected, file(fx).s("revision")))
            assertEquals(200, put.statusCode(), put.body())
            val approved = approve(fx, obj(put.body()).s("revision"))
            assertEquals(200, approved.statusCode(), approved.body())
            assertEquals("active", obj(approved.body()).s("status"))

            val commits = obj(fx.get("/api/v1/file/history?path=${ApiFixture.enc(path)}").body())["commits"]!!
                .jsonArray.map { it.jsonObject }
            assertEquals(3, commits.size, "the agent's text, the correction and the approval")
            fun at(i: Int) = obj(
                fx.get("/api/v1/file/revision?path=${ApiFixture.enc(path)}&revision=${commits[i].s("commit")}").body(),
            ).s("content")
            assertEquals(original, at(2))
            assertEquals(corrected, at(1))
            assertTrue(at(0).contains("status: active") && at(0).endsWith("The port is 8080."), at(0))
            assertEquals("claude", commits[2].s("author"))
            assertTrue(commits[1].s("author") != "claude", "the correction is the person's")
        }
    }

    @Test
    fun `a stale edit and a stale approve are refused`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.engine.write(path, original, null, agent)
            val first = file(fx).s("revision")
            fx.engine.write(path, "$original\nMore.", first, agent)
            fx.index.waitIdle()

            val url = "/api/v1/file?path=${ApiFixture.enc(path)}"
            assertEquals(409, fx.put(url, write(corrected, first)).statusCode())
            assertEquals("$original\nMore.", file(fx).s("content"))

            val put = fx.put(url, write(corrected, file(fx).s("revision")))
            assertEquals(200, put.statusCode(), put.body())
            val saved = obj(put.body()).s("revision")
            fx.engine.write(path, "$corrected\nChanged again.", saved, agent)
            fx.index.waitIdle()

            val r = approve(fx, saved)
            assertEquals(409, r.statusCode(), r.body())
            assertTrue(file(fx).s("content").contains("status: provisional"))
        }
    }

    @Test
    fun `the editor is styled and the touch block stays last`() {
        val css = served("/style.css")
        assertContains(css, ".review-edit {", ".review-edit textarea {")
        assertTrue(css.indexOf(".review-edit {") < css.indexOf("44px tap targets"), "the touch block stays last")
    }
}
