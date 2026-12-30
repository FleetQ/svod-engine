package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WebViewerTest {

    private val http = HttpClient.newHttpClient()
    private fun get(port: Int, path: String) =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    @Test
    fun `viewer is served same-origin when configured, and API routes still win`() {
        val vault = Files.createTempDirectory("svod-viewer-")
        val viewer = Files.createTempDirectory("svod-web-")
        Files.writeString(viewer.resolve("index.html"), "<!doctype html><title>Svod</title><body data-svod-viewer>ok")
        Files.writeString(viewer.resolve("app.js"), "console.log('svod');")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(
            engine, index, EventBus(),
            config = AppApiServer.Config(webViewerPath = viewer.toString()),
        ).start(0)
        try {
            val root = get(api.port, "/")
            assertEquals(200, root.statusCode())
            assertTrue(root.body().contains("data-svod-viewer"), "index.html served at /")
            assertTrue(get(api.port, "/app.js").body().contains("svod"), "static assets served")
            // explicit API/lifecycle routes are not shadowed by the static handler
            assertEquals(200, get(api.port, "/health").statusCode())
            assertTrue(get(api.port, "/api/v1/settings").body().contains("apiVersion"))
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    /**
     * The SPA fallback must not swallow the API namespace.
     *
     * Measured on the live engine before this guard: `/api/v1/does-not-exist`, `/api/v1/graph/nope`
     * and `/api/v9/settings` all returned **200 text/html**, so a client could not tell "no such
     * endpoint" from "endpoint returned a page" — and a typed client raised a DECODING error rather
     * than a not-found one. This is the test that would have caught it.
     */
    @Test
    fun `an unknown API path is a JSON 404, not the viewer's index page`() {
        val vault = Files.createTempDirectory("svod-viewer-")
        val viewer = Files.createTempDirectory("svod-web-")
        Files.writeString(viewer.resolve("index.html"), "<!doctype html><title>Svod</title><body data-svod-viewer>ok")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(
            engine, index, EventBus(),
            config = AppApiServer.Config(webViewerPath = viewer.toString()),
        ).start(0)
        try {
            for (path in listOf("/api/v1/does-not-exist", "/api/v1/graph/nope", "/api/v9/settings")) {
                val r = get(api.port, path)
                assertEquals(404, r.statusCode(), "$path must be a 404")
                assertTrue(
                    r.body().contains("unknown_route"),
                    "$path must answer with the JSON error shape, got: ${r.body().take(120)}",
                )
                assertTrue("data-svod-viewer" !in r.body(), "$path must not be answered with the SPA page")
            }
            // The other direction: the guard must not shadow real routes or the viewer's own paths.
            assertEquals(200, get(api.port, "/api/v1/settings").statusCode())
            assertEquals(200, get(api.port, "/").statusCode())
            assertTrue(get(api.port, "/some/client/side/route").body().contains("data-svod-viewer"))
            assertEquals(200, get(api.port, "/health").statusCode())
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    @Test
    fun `unknown API paths are a JSON 404 even with no viewer configured`() {
        val vault = Files.createTempDirectory("svod-viewer-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(engine, index, EventBus()).start(0)
        try {
            val r = get(api.port, "/api/v1/does-not-exist")
            assertEquals(404, r.statusCode())
            // Without the guard this is Ktor's bare 404 with an empty body — the answer must not
            // depend on whether the viewer happens to be configured.
            assertTrue(r.body().contains("unknown_route"), "got: ${r.body().take(120)}")
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    @Test
    fun `the bundled viewer ships the memory review pane and can approve same-origin`(): Unit = runBlocking {
        val viewer = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")
        assertTrue(Files.isRegularFile(viewer.resolve("index.html")), "bundled viewer at $viewer")
        val vault = Files.createTempDirectory("svod-viewer-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        engine.onCommit { index.onCommit(it) }
        val api = AppApiServer(
            engine, index, EventBus(),
            config = AppApiServer.Config(webViewerPath = viewer.toString()),
        ).start(0)
        try {
            val page = get(api.port, "/").body()
            for (id in listOf("data-svod-review", "id=\"reviewList\"", "id=\"reviewCount\"", "id=\"reviewRefresh\"", "id=\"reviewMsg\"")) {
                assertTrue(page.contains(id), "index.html must contain $id")
            }
            val js = get(api.port, "/app.js").body()
            for (s in listOf("/api/v1/memory/review", "expectedRevision", "approve", "decline", "reopen")) {
                assertTrue(js.contains(s), "app.js must contain $s")
            }

            val path = "memory/fact/review-me.md"
            engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA fact waiting for review.", null, Author("ui", "ui@svod.local"))
            index.waitIdle()
            val list = Json.parseToJsonElement(get(api.port, "/api/v1/memory/review?limit=100").body()).jsonObject
            val item = list["items"]!!.jsonArray.single().jsonObject
            assertEquals(path, item["path"]!!.jsonPrimitive.content)
            val revision = item["revision"]!!.jsonPrimitive.content

            // What the pane sends: JSON body with expectedRevision, from the viewer's own origin.
            val body = """{"path":"$path","action":"approve","expectedRevision":"$revision"}"""
            val r = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${api.port}/api/v1/memory/review"))
                    .header("Content-Type", "application/json")
                    .header("Origin", "http://127.0.0.1:${api.port}")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("active", Json.parseToJsonElement(r.body()).jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    private fun <T> withBundledViewer(block: (port: Int) -> T): T {
        val viewer = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")
        assertTrue(Files.isRegularFile(viewer.resolve("index.html")), "bundled viewer at $viewer")
        val vault = Files.createTempDirectory("svod-viewer-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(
            engine, index, EventBus(),
            config = AppApiServer.Config(webViewerPath = viewer.toString()),
        ).start(0)
        try {
            return block(api.port)
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    /** The first row of a list in index.html, plus the list's opening tag. */
    private fun firstRow(page: String, id: String): Pair<String, String> {
        val open = Regex("""<ol[^>]*id="$id"[^>]*>""").find(page) ?: error("no <ol id=\"$id\"> in index.html")
        val rest = page.substring(open.range.last + 1)
        val li = Regex("""<li[^>]*>([\s\S]*?)</li>""").find(rest) ?: error("no row in #$id")
        return open.value to li.value
    }

    @Test
    fun `review and conflict panes start loading, not empty`() {
        withBundledViewer { port ->
            val page = get(port, "/").body()
            for (id in listOf("reviewList", "conflictList")) {
                val (ol, li) = firstRow(page, id)
                assertTrue(ol.contains("aria-busy=\"true\""), "#$id must start aria-busy, got: $ol")
                assertTrue(li.contains("class=\"empty\"") && li.contains("Loading..."), "#$id must start as Loading..., got: $li")
            }
            assertTrue("Nothing is waiting for review." !in page, "index.html must not claim the review queue is empty")
            assertTrue("No open sync conflicts." !in page, "index.html must not claim there are no conflicts")
        }
    }

    /** The body of a function in app.js, from its declaration to the function's closing brace. */
    private fun functionBody(source: String, declaration: String): String {
        val js = source.replace("\r\n", "\n") // a CRLF checkout must not hide the closing brace
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = js.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return js.substring(start, end)
    }

    @Test
    fun `action and refresh buttons name the note or pane they act on`() {
        withBundledViewer { port ->
            val page = get(port, "/").body()
            for ((id, label) in listOf(
                "reviewRefresh" to "Refresh memory review",
                "conflictRefresh" to "Refresh sync conflicts",
                "trashRefresh" to "Refresh trash",
                "auditRefresh" to "Refresh audit log",
                "healthRefresh" to "Refresh vault health",
            )) {
                val tag = Regex("""<button[^>]*id="$id"[^>]*>""").find(page)?.value
                    ?: error("no <button id=\"$id\"> in index.html")
                assertTrue(tag.contains("aria-label=\"$label\""), "#$id must be named '$label', got: $tag")
            }
            val js = get(port, "/app.js").body()
            for (s in listOf(
                "data-action=\"reopen\" aria-label=\"Reopen \${esc(it.path)}\">Reopen</button>",
                "data-action=\"approve\" aria-label=\"Approve \${esc(it.path)}\">Approve</button>",
                "data-action=\"decline\" aria-label=\"Decline \${esc(it.path)}\">Decline</button>",
                "data-conflict-action=\"keepMine\" aria-label=\"Keep ours for \${esc(c.path)}\">Keep ours</button>",
                "data-conflict-action=\"acceptIncoming\" aria-label=\"Take theirs for \${esc(c.path)}\">Take theirs</button>",
                "data-conflict-action=\"content\" aria-label=\"Save merge for \${esc(c.path)}\">Save merge</button>",
                "data-trash-action=\"restore\" aria-label=\"Restore \${esc(t.originalPath || t.path)}\">Restore</button>",
            )) {
                assertTrue(js.contains(s), "app.js must name the row button: $s")
            }
        }
    }

    @Test
    fun `search status is announced to screen readers`() {
        withBundledViewer { port ->
            val page = get(port, "/").body()
            val tag = Regex("""<p[^>]*id="searchStatus"[^>]*>""").find(page)?.value
                ?: error("no <p id=\"searchStatus\"> in index.html")
            assertTrue(tag.contains("role=\"status\""), "#searchStatus must be a status live region, got: $tag")
        }
    }

    @Test
    fun `the diff pane has a hidden restore button wired to file revert, and it works same-origin`(): Unit = runBlocking {
        val viewer = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")
        val vault = Files.createTempDirectory("svod-viewer-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(engine, index, EventBus(), config = AppApiServer.Config(webViewerPath = viewer.toString())).start(0)
        try {
            val page = get(api.port, "/").body()
            // style.css has no generic .hidden rule, so the button must use the hidden attribute (UA display:none)
            // and nothing in style.css may give it a display value that would override it.
            val tag = Regex("<button[^>]*id=\"revertBtn\"[^>]*>").find(page)?.value ?: error("index.html must have #revertBtn")
            assertTrue(Regex("\\shidden[\\s>]").containsMatchIn(tag), "#revertBtn must start with the hidden attribute: $tag")
            assertTrue("class=" !in tag, "#revertBtn must not rely on a class to hide: $tag")
            val css = get(api.port, "/style.css").body()
            assertTrue("revertBtn" !in css, "style.css must not style #revertBtn's display")
            assertTrue(Regex("(?m)^button\\s*\\{[^}]*display").find(css) == null, "a generic button display rule would override [hidden]")
            val js = get(api.port, "/app.js").body()
            for (s in listOf("/api/v1/file/revert", "expectedRevision", "\$(\"revertBtn\").hidden = true", "\$(\"revertBtn\").hidden = false")) {
                assertTrue(js.contains(s), "app.js must contain $s")
            }
            assertTrue(!js.contains("\$(\"revertBtn\").classList"), "app.js must not toggle a class to hide #revertBtn")
            val showDiff = functionBody(js, "async function showDiff")
            assertTrue(showDiff.indexOf("hideRevert()") in 0 until showDiff.indexOf("await api("), "showDiff must hide the button before loading")
            assertTrue(functionBody(js, "function hideRevert").contains("revertTarget = null"), "hideRevert must drop the old target")
            val endpointChange = js.substring(js.indexOf("endpointEl.addEventListener(\"change\""))
            assertTrue(endpointChange.substring(0, endpointChange.indexOf("\n  });")).contains("hideRevert()"), "switching engine must hide the button")

            val author = Author("ui", "ui@svod.local")
            val v1 = engine.write("n.md", "# one", null, author) as dev.svod.engine.core.WriteOutcome.Success
            val v2 = engine.write("n.md", "# two", v1.revision, author) as dev.svod.engine.core.WriteOutcome.Success
            val body = """{"path":"n.md","revision":"${v1.commit}","expectedRevision":"${v2.revision}"}"""
            val r = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${api.port}/api/v1/file/revert"))
                    .header("Content-Type", "application/json")
                    .header("Origin", "http://127.0.0.1:${api.port}")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("# one", engine.read("n.md")!!.text)
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    @Test
    fun `note and diff panes are marked busy while loading`() {
        withBundledViewer { port ->
            val js = get(port, "/app.js").body()
            for ((decl, id) in listOf("async function showDiff" to "diff", "async function openNote" to "noteContent")) {
                val body = functionBody(js, decl)
                assertTrue(body.contains("\$(\"$id\").setAttribute(\"aria-busy\", \"true\")"), "$decl must mark #$id busy")
                assertTrue(body.contains("finally"), "$decl must clear the busy mark in a finally block")
                assertTrue(body.contains("\$(\"$id\").removeAttribute(\"aria-busy\")"), "$decl must clear #$id's busy mark")
            }
        }
    }

    @Test
    fun `note and diff panels are focusable named regions`() {
        withBundledViewer { port ->
            val page = get(port, "/").body()
            for ((id, label) in listOf("noteContent" to "Note content", "diff" to "Diff")) {
                val tag = Regex("""<pre[^>]*id="$id"[^>]*>""").find(page)?.value
                    ?: error("no <pre id=\"$id\"> in index.html")
                for (attr in listOf("tabindex=\"0\"", "role=\"region\"", "aria-label=\"$label\"")) {
                    assertTrue(tag.contains(attr), "#$id must carry $attr, got: $tag")
                }
            }
            val js = get(port, "/app.js").body()
            assertTrue(
                functionBody(js, "async function showDiff").contains("\$(\"diff\").setAttribute(\"aria-label\", \"Diff of \""),
                "showDiff must name #diff after the note it shows",
            )
            assertTrue(
                functionBody(js, "async function openNote").contains("\$(\"noteContent\").setAttribute(\"aria-label\", \"Note \""),
                "openNote must name #noteContent after the note it shows",
            )
        }
    }

    @Test
    fun `search, note and diff failures show a plain message and a retry`() {
        withBundledViewer { port ->
            val js = get(port, "/app.js").body()
            for (raw in listOf("\"(diff failed: \" + e", "\"(note failed: \" + err", "\"search failed: \" + err")) {
                assertTrue(raw !in js, "app.js must not show the raw error: $raw")
            }
            assertTrue(js.contains("function retryButton("), "app.js must define retryButton")
            val expected = mapOf(
                "async function showDiff" to listOf("Could not load this diff.", "retryButton(() => showDiff(path, commit))"),
                "async function openNote" to listOf("Could not load this note.", "retryButton(() => openNote(path))"),
                "async function runSearch" to listOf("Search could not reach the engine.", "retryButton(() => runSearch())"),
            )
            for ((decl, needles) in expected) {
                val body = functionBody(js, decl)
                for (n in needles) assertTrue(body.contains(n), "$decl must contain: $n")
            }
        }
    }

    @Test
    fun `viewer shows an API-key-needed state on 401 instead of empty lists`() {
        withBundledViewer { port ->
            val js = get(port, "/app.js").body()
            for (s in listOf(
                "function showLocked",
                "Enter an API key above to load this",
                "The API key was rejected. Enter another above to load this.",
                "Enter API key",
                "keyEl.focus()",
                "removeAttribute(\"aria-busy\")",
            )) {
                assertTrue(js.contains(s), "app.js must contain $s")
            }
            // connect(), loadReview() and loadConflicts() all route a 401 to the locked state. Match the
            // exact call sites: act() and resolveConflict() already test `status === 401`, and the
            // `function showLocked()` declaration would also count as a bare `showLocked()` match.
            for (s in listOf("if (seq === reviewSeq) showLocked();", "if (seq === conflictSeq) showLocked();")) {
                assertTrue(js.contains(s), "app.js must route a list 401 to the locked state: $s")
            }
            assertTrue(
                Regex("""probe\.status === 401\) \{\s*showLocked\(\);""").containsMatchIn(js),
                "connect() must route a 401 probe to the locked state",
            )
            val css = get(port, "/style.css").body()
            assertTrue(css.contains(".linkish"), "style.css must style the in-row key button")
        }
    }

    @Test
    fun `no viewer route when unconfigured`() {
        val vault = Files.createTempDirectory("svod-viewer-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val api = AppApiServer(engine, index, EventBus()).start(0)
        try {
            assertEquals(404, get(api.port, "/").statusCode())
            assertEquals(200, get(api.port, "/health").statusCode())
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }
}
