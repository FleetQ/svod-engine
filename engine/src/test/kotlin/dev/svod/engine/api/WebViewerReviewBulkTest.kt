package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's Memory review pane can approve or decline several ticked rows at once, one
 * review request per row. There is no JS test runner by design (ADR-0008), so this checks the served
 * files, plus the endpoint the batch calls.
 */
class WebViewerReviewBulkTest {

    private val author = Author("ui", "ui@svod.local")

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

    private fun review(fx: ApiFixture, path: String, action: String, revision: String) =
        fx.post(
            "/api/v1/memory/review",
            Json.encodeToString(MemoryReviewActionDto.serializer(), MemoryReviewActionDto(path, action, revision)),
        )

    private fun listed(fx: ApiFixture): Map<String, String> =
        Json.parseToJsonElement(fx.get("/api/v1/memory/review?limit=100").body()).jsonObject["items"]!!.jsonArray
            .map { it.jsonObject }
            .associate { it["path"]!!.jsonPrimitive.content to it["revision"]!!.jsonPrimitive.content }

    @Test
    fun `the pane ships the bulk controls`() {
        val html = served("/index.html")
        val pane = html.substringAfter("id=\"reviewMsg\"").substringBefore("id=\"reviewList\"")
        assertContains(pane, "id=\"reviewBulk\"", "role=\"group\"", "aria-label=\"Decide on several memories\" hidden",
            "id=\"reviewSelectAll\"", "Select all shown", "id=\"reviewSelected\"",
            "id=\"reviewApproveSelected\"", "Approve selected", "id=\"reviewDeclineSelected\"", "Decline selected")
        for (id in listOf("reviewApproveSelected", "reviewDeclineSelected")) {
            val tag = pane.substringAfter("id=\"$id\"").substringBefore(">")
            assertTrue("disabled" in tag, "$id starts disabled")
        }
        assertContains(served("/app.js"), "data-review-select aria-label=\"Select \${esc(it.path)}\"")
        assertContains(served("/style.css"), ".review-bulk[hidden] { display: none; }")
    }

    @Test
    fun `select all skips flagged and contradicting rows`() {
        val js = served("/app.js")
        assertContains(functionBody(js, "function bulkEligible("), "needsReview", "contradicts")
        val selectAll = js.substringAfter("\$(\"reviewSelectAll\").addEventListener(\"change\"", "").substringBefore("\n  });")
        assertContains(selectAll, "bulkEligible(")
        assertContains(functionBody(js, "function syncReviewBulk("), "bulkEligible", "indeterminate", "reviewBusy.size")
    }

    @Test
    fun `a batch is confirmed, sequential and bound to the ticked revisions`() {
        val js = served("/app.js")
        val batch = functionBody(js, "async function actOnSelected(")
        assertContains(batch, "window.confirm(", "picked.size", "for (const path of order)",
            "await postReview(path, action, revision)", "[...reviewSelected]", "reviewed.set(path",
            "await loadReview()")
        assertTrue(batch.indexOf("window.confirm(") < batch.indexOf("postReview("), "confirmed before any request")
        assertContains(batch.substringBefore("window.confirm("), "reviewReasons.get(path)", "Typed reasons that will be discarded")
        assertTrue("Promise.all" !in batch, "one request at a time")
        assertContains(functionBody(js, "async function postReview("), "expectedRevision: revision")
        assertContains(functionBody(js, "async function act("), "postReview(path, action, revision, reason)")
        assertContains(js, "reviewSelected.set(li.dataset.path, li.dataset.revision)")
    }

    @Test
    fun `a batch stops when the engine or key changes and pauses list reloads`() {
        val js = served("/app.js")
        val batch = functionBody(js, "async function actOnSelected(")
        val loop = batch.substringAfter("for (const path of order)")
        val request = loop.indexOf("await postReview(")
        assertTrue(loop.substring(0, request).contains("run !== bulkSeq"), "checked before each request")
        assertTrue(loop.substring(request).contains("run !== bulkSeq"), "checked after each reply")
        assertContains(batch, "run = ++bulkSeq", "reviewSeq++", "showLocked()", "r.status === 403")
        assertContains(functionBody(js, "function resetLists("),
            "bulkSeq++", "bulkRunning = false", "reviewSelected.clear()", "syncReviewBulk()")
        assertContains(functionBody(js, "async function loadReview("), "if (bulkRunning) return;")
        assertContains(functionBody(js, "function syncReviewButtons("), "bulkRunning")
    }

    @Test
    fun `an own-agent refusal is shown for one row and skipped in a batch`() {
        val js = served("/app.js")
        val single = functionBody(js, "async function act(")
        assertContains(single, "r.status === 403", "j.error === \"own_agent_proposal\"", "j.message",
            "This engine needs a writer or admin to review memories.")

        val batch = functionBody(js, "async function actOnSelected(")
        val own = batch.indexOf("own_agent_proposal")
        val stop = batch.indexOf("r.status === 403) {\n          stopped")
        assertTrue(own in 0 until stop, "checked before the stop for any other 403")
        val branch = batch.substring(own, stop)
        assertContains(branch, "refused.push(path)", "reviewSelected.delete(path)", "continue;")
        assertContains(batch, "const refused = [];", "succeeded + changed.length + refused.length + failed + 1",
            "- refused.length", "refused.slice(0, 5)", "refused.length > 5", "another person")
        assertContains(batch, "This engine needs a writer or admin to review memories.", "break;")

        // A version whose predecessor was refused is held back before it is posted: approving it would not retire that one.
        val held = batch.substringAfter("for (const path of order)").substringBefore("await postReview(")
        assertContains(held, "relatedNotes(item)", "\"supersedes\"", "refused.includes(n.path)", "waiting.includes(n.path)",
            "waiting.push(path)", "reviewSelected.delete(path)", "continue;")
        assertContains(batch, "- waiting.length", "waiting.slice(0, 5)")
    }

    @Test
    fun `a changed memory is unticked`() {
        val render = functionBody(served("/app.js"), "function renderReview(")
        assertContains(render, "reviewSelected.delete(", "?.revision !== revision", "unticked", "syncReviewBulk()")
        assertTrue(render.indexOf("syncReviewBulk()") < render.indexOf("Nothing is waiting for review."))
    }

    @Test
    fun `the endpoint treats a batch as separate decisions`(): Unit = runBlocking {
        fixture().use { fx ->
            val paths = (1..3).map { "memory/fact/f$it.md" }
            for (p in paths) fx.engine.write(p, "---\ntype: fact\nstatus: provisional\n---\nFact $p.", null, author)
            fx.index.waitIdle()
            val revisions = listed(fx)
            assertEquals(paths.toSet(), revisions.keys)
            fx.engine.write(paths[2], "---\ntype: fact\nstatus: provisional\n---\nEdited.", revisions[paths[2]], author)
            val historyBefore = paths.map { fx.engine.history(it).size }

            val replies = paths.map { review(fx, it, "approve", revisions.getValue(it)) }
            assertEquals(listOf(200, 200, 409), replies.map { it.statusCode() })
            val commits = replies.take(2).map { Json.parseToJsonElement(it.body()).jsonObject["commit"]!!.jsonPrimitive.content }
            assertNotEquals(commits[0], commits[1], "each decision is its own commit")
            assertEquals(
                listOf(historyBefore[0] + 1, historyBefore[1] + 1, historyBefore[2]),
                paths.map { fx.engine.history(it).size },
            )
        }
    }

    @Test
    fun `a superseded procedure is approved before the one that replaces it`(): Unit = runBlocking {
        val js = served("/app.js")
        assertContains(functionBody(js, "function reviewOrder("), "relatedNotes(", "\"supersedes\"", "visited")
        assertContains(functionBody(js, "async function actOnSelected("), "reviewOrder(")

        for (oldFirst in listOf(true, false)) {
            fixture().use { fx ->
                val v1 = "memory/procedure/v1.md"
                val v2 = "memory/procedure/v2.md"
                fx.engine.write(v1, "---\ntype: procedure\nstatus: provisional\nsubject: deploy\n---\n1. Build", null, author)
                fx.engine.write(v2, "---\ntype: procedure\nstatus: provisional\nsubject: deploy\nsupersedes: $v1\n---\n1. Ship", null, author)
                fx.index.waitIdle()
                val revisions = listed(fx)

                for (p in if (oldFirst) listOf(v1, v2) else listOf(v2, v1)) {
                    val r = review(fx, p, "approve", revisions.getValue(p))
                    assertEquals(200, r.statusCode(), r.body())
                }
                assertEquals(if (oldFirst) "revoked" else "active", MarkdownChunker.parse(fx.engine.read(v1)!!.text).status)
                assertEquals("active", MarkdownChunker.parse(fx.engine.read(v2)!!.text).status)
            }
        }
    }
}
