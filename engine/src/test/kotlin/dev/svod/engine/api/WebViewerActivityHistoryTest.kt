package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's activity feed starts from `GET /api/v1/changes` and then follows the event
 * stream. There is no JS test runner by design (ADR-0008), so the viewer part checks the served script.
 */
class WebViewerActivityHistoryTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun script(): String = serve().use { fx ->
        val r = fx.get("/app.js")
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

    private fun assertContains(body: String, vararg parts: String) {
        for (part in parts) assertTrue(body.contains(part), "expected $part in:\n$body")
    }

    @Test
    fun `history is loaded from the change feed when the socket opens`() {
        val js = script()
        val load = functionBody(js, "async function loadChanges(")
        assertContains(load, "/api/v1/changes?max=50", "api(", "cache: \"no-store\"")
        assertContains(functionBody(js, "function connectWs("), "ws.onopen = () => loadChanges()")
    }

    @Test
    fun `history and live rows are de-duplicated and placed by time`() {
        val js = script()
        val load = functionBody(js, "async function loadChanges(")
        assertContains(load, "shownCommits.has(c.commit)", "shownCommits.add(c.commit)")
        assertContains(load, "Number(row.dataset.ts) < ts", "feed.insertBefore(", "trimFeed()")
        assertTrue(!load.contains("prepend("), "history rows are not always put on top")
        val add = functionBody(js, "function addItem(")
        assertContains(add, "shownCommits.has(commit)", "shownCommits.add(commit)", "feed.prepend(feedRow(", "trimFeed()")
        assertContains(functionBody(js, "function feedRow("), "li.dataset.ts = ts", "esc(", "colorFor(", "selectItem(")
        assertContains(functionBody(js, "function trimFeed("), "200")
    }

    @Test
    fun `a change entry is mapped to feed rows`() {
        val js = script()
        val load = functionBody(js, "async function loadChanges(")
        assertContains(load, "c.agent || (c.email || \"\").match(/^(.+)@agents\\.svod\\.local$/)?.[1] || c.author", "c.epochSeconds * 1000", "c.paths", ".kind", "c.pathCount")
        assertContains(load, "slice(0, 5)", "more files in this commit")
        for (verb in listOf(
            "add: \"created\"", "modify: \"wrote\"", "delete: \"deleted\"", "rename: \"moved\"", "restore: \"restored\"",
        )) assertTrue(js.contains(verb), "verb mapping $verb")
    }

    @Test
    fun `stale, locked, failed and cleared states are handled`() {
        val js = script()
        val load = functionBody(js, "async function loadChanges(")
        assertContains(load, "const seq = ++changesSeq", "r.status === 401", "showLocked()", "r.status === 404")
        assertTrue(Regex("""await r\.json\(\);\s*if \(seq !== changesSeq\) return;""").containsMatchIn(load), "a late body is dropped")
        assertContains(load, "Could not load recent changes. ", "retryButton(() => loadChanges())", "console.error(")
        assertContains(load, "setAttribute(\"aria-live\", \"off\")", "setAttribute(\"aria-live\", \"polite\")", "clearTimeout(")
        assertContains(functionBody(js, "function resetLists("), "changesSeq++")
        assertContains(functionBody(js, "function showLoading("), "shownCommits.clear()", "feed.replaceChildren(feedEmpty)", "feedWatching")
    }

    @Test
    fun `the change feed gives the viewer what it needs`() {
        serve().use { fx ->
            val path = "notes/history.md"
            // As for an agent bound to a user: only its commits carry the agent id.
            val scribe = fx.writeAgent.copy(author = fx.writeAgent.author.copy(agent = "scribe"))
            runBlocking { fx.tools.write(scribe, path, "# A", expectedRevision = null) }
            Thread.sleep(1100) // commit time is second-granular
            val revision = json(fx.get("/api/v1/file?path=${ApiFixture.enc(path)}").body())["revision"]!!.jsonPrimitive.content
            runBlocking { fx.tools.write(scribe, path, "# B", expectedRevision = revision) }

            val r = fx.get("/api/v1/changes?max=50")
            assertEquals(200, r.statusCode(), r.body())
            val changes = json(r.body())["changes"]!!.jsonArray.map { it.jsonObject }
                .filter { c -> c["paths"]!!.jsonArray.any { it.jsonObject["path"]!!.jsonPrimitive.content == path } }
            assertEquals(2, changes.size, r.body())
            assertEquals(
                listOf("modify", "add"),
                changes.map { it["paths"]!!.jsonArray.single().jsonObject["kind"]!!.jsonPrimitive.content },
            )
            for (c in changes) {
                assertEquals("scribe", c["agent"]!!.jsonPrimitive.content)
                assertEquals(1, c["pathCount"]!!.jsonPrimitive.int)
            }
            val times = changes.map { it["epochSeconds"]!!.jsonPrimitive.long }
            assertTrue(times[0] > times[1], "newest first: $times")
        }
    }

    @Test
    fun `switching vaults refills the feed`() {
        val js = script()
        val start = js.indexOf("\$(\"vaultPicker\").addEventListener(\"change\"")
        assertTrue(start >= 0, "the vault picker has a change handler")
        val handler = js.substring(start, js.indexOf("\n  });", start))
        val load = handler.indexOf("loadChanges()")
        assertTrue(load >= 0, "the open socket does not fire onopen again, so the handler loads the feed")
        assertTrue(load > handler.indexOf("showLoading()"), "loaded after the previous vault's rows are cleared")
        assertTrue(load > handler.indexOf("if (!wasOnline) return;"), "offline, the next connect loads")
    }

    @Test
    fun `a deleted note's row names the note and its diff opens`() {
        val js = script()
        val load = functionBody(js, "async function loadChanges(")
        assertContains(load, "p.kind === \"delete\" && p.oldPath ? p.oldPath : p.path")
        assertContains(load, "path.startsWith(\".trash/\") ? null : c.commit")
        // The deleting commit holds no version of the note, so "Restore this version" is not offered there.
        assertContains(functionBody(js, "async function showDiff("), "if (!/^deleted file mode /m.test(j.diff || \"\")) showRevert(")

        serve().use { fx ->
            val path = "notes/gone.md"
            runBlocking { fx.tools.write(fx.writeAgent, path, "# Gone", expectedRevision = null) }
            val revision = json(fx.get("/api/v1/file?path=${ApiFixture.enc(path)}").body())["revision"]!!.jsonPrimitive.content
            runBlocking { fx.tools.delete(fx.writeAgent, path, revision) }

            val top = json(fx.get("/api/v1/changes?max=50").body())["changes"]!!.jsonArray.first().jsonObject
            val change = top["paths"]!!.jsonArray.single().jsonObject
            assertEquals("delete", change["kind"]!!.jsonPrimitive.content)
            assertEquals(path, change["oldPath"]!!.jsonPrimitive.content)
            val trashPath = change["path"]!!.jsonPrimitive.content
            assertTrue(trashPath.startsWith(".trash/"), trashPath)

            val commit = top["commit"]!!.jsonPrimitive.content
            fun diff(of: String) =
                fx.get("/api/v1/file/diff?path=${ApiFixture.enc(of)}&from=${ApiFixture.enc("$commit~1")}&to=$commit")
            assertEquals(400, diff(trashPath).statusCode(), "the trash path has no diff")
            val r = diff(path)
            assertEquals(200, r.statusCode(), r.body())
            val text = json(r.body())["diff"]!!.jsonPrimitive.content
            assertTrue(text.contains("-# Gone"), r.body())
            assertTrue(text.lines().any { it.startsWith("deleted file mode ") }, r.body())
            val revision404 = fx.get("/api/v1/file/revision?path=${ApiFixture.enc(path)}&revision=$commit")
            assertEquals(404, revision404.statusCode(), "nothing to restore at the deleting commit")
        }
    }

    @Test
    fun `a new vault's setup commit is not shown as activity`() {
        assertContains(
            functionBody(script(), "async function loadChanges("),
            "c.paths.every((p) => p.path === \".trash/.gitkeep\" || (p.path === \".gitignore\" && p.kind === \"add\"))) continue;",
        )
        serve().use { fx ->
            val setup = json(fx.get("/api/v1/changes?max=50").body())["changes"]!!.jsonArray.single().jsonObject
            assertEquals(
                setOf(".gitignore" to "add", ".trash/.gitkeep" to "add"),
                setup["paths"]!!.jsonArray.map { it.jsonObject }
                    .map { it["path"]!!.jsonPrimitive.content to it["kind"]!!.jsonPrimitive.content }.toSet(),
            )
        }
    }

    @Test
    fun `an agent not bound to a user is named by the id in its author email`() {
        serve().use { fx ->
            runBlocking { fx.tools.write(fx.writeAgent, "notes/unbound.md", "# A", expectedRevision = null) }
            val top = json(fx.get("/api/v1/changes?max=50").body())["changes"]!!.jsonArray.first().jsonObject
            assertEquals("Scribe", top["author"]!!.jsonPrimitive.content)
            assertEquals("${fx.writeAgent.agentId}@agents.svod.local", top["email"]!!.jsonPrimitive.content)
        }
    }

    private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
}
