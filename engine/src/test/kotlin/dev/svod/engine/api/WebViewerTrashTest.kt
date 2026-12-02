package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import dev.svod.engine.events.EventTypes
import dev.svod.engine.mcp.McpFixture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Paths
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The reference viewer's Trash pane, checked against the real bundled files and endpoints. */
class WebViewerTrashTest {

    private val http = HttpClient.newHttpClient()
    private fun get(port: Int, path: String) =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(port: Int, path: String, body: String) =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
                .header("Origin", "http://127.0.0.1:$port")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private val viewer = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")
    private val author = Author("ui", "ui@svod.local")

    private fun withViewer(block: suspend (SvodEngine, Int) -> Unit) = runBlocking {
        assertTrue(Files.isRegularFile(viewer.resolve("index.html")), "bundled viewer at $viewer")
        val vault = Files.createTempDirectory("svod-viewer-trash-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(vault, scope)
        val index = IndexService(vault, vault.resolve(".svod").resolve("index"), NoneEmbedder).start()
        engine.onCommit { index.onCommit(it) }
        val api = AppApiServer(engine, index, EventBus(), config = AppApiServer.Config(webViewerPath = viewer.toString())).start(0)
        try {
            block(engine, api.port)
        } finally {
            api.stop(); index.close(); engine.close()
        }
    }

    /** Write a note, then soft-delete it (a delete needs the note's current revision). */
    private suspend fun writeAndDelete(engine: SvodEngine, path: String, text: String) {
        val written = engine.write(path, text, null, author) as WriteOutcome.Success
        assertTrue(engine.delete(path, written.revision, author) is WriteOutcome.Success, "delete $path")
    }

    private fun files(node: JsonElement): List<JsonObject> {
        val o = node.jsonObject
        if (o["type"]?.jsonPrimitive?.content == "file") return listOf(o)
        return o["children"]?.jsonArray?.flatMap { files(it) } ?: emptyList()
    }

    @Test
    fun `the bundled viewer ships the trash pane`(): Unit = withViewer { _, port ->
        val page = get(port, "/").body()
        for (s in listOf("data-svod-trash", "id=\"trashList\"", "id=\"trashCount\"", "id=\"trashRefresh\"", "id=\"trashMsg\"", ">Trash<")) {
            assertTrue(page.contains(s), "index.html must contain $s")
        }
        val js = get(port, "/app.js").body()
        for (s in listOf("/api/v1/trash", "/api/v1/file/restore", "trashPath", "data-trash-action", ".originalPath", ".deletedAt",
            "in trash", "Trash is empty", "restored", "already exists")) {
            assertTrue(js.contains(s), "app.js must contain $s")
        }
        // No permanent delete from the viewer.
        assertFalse(js.contains("\"DELETE\""), "app.js must not send DELETE")
        assertFalse(js.contains("data-trash-action=\"purge\""), "no purge action")
        val css = get(port, "/style.css").body()
        for (s in listOf(".trash-pane", ".trash-item", ".trash-actions")) {
            assertTrue(css.contains(s), "style.css must contain $s")
        }
    }

    @Test
    fun `the pane reads the fields the trash endpoint serves`(): Unit = withViewer { engine, port ->
        writeAndDelete(engine, "notes/a.md", "alpha\n")
        val r = get(port, "/api/v1/trash")
        assertEquals(200, r.statusCode(), r.body())
        val node = files(Json.parseToJsonElement(r.body())).single()
        assertTrue(node["path"]!!.jsonPrimitive.content.startsWith(".trash/"), node.toString())
        assertEquals("notes/a.md", node["originalPath"]!!.jsonPrimitive.content)
        val deletedAt = assertNotNull(node["deletedAt"]).jsonPrimitive.content
        OffsetDateTime.parse(deletedAt) // ISO-8601, which the viewer's Date() can read

        // The pane walks the tree and reads exactly these names.
        val js = get(port, "/app.js").body()
        for (s in listOf("node.type === \"file\"", "node.children", ".originalPath", ".deletedAt", "Date.parse(b.deletedAt)")) {
            assertTrue(js.contains(s), "app.js must read $s")
        }
    }

    @Test
    fun `an MCP delete reaches the open pane`(): Unit = runBlocking {
        McpFixture().use { fx ->
            val rev = (fx.engine.write("notes/c.md", "gamma\n", null, author) as WriteOutcome.Success).revision
            // UNDISPATCHED: the collector subscribes (replay = 0) before the delete publishes, without a sleep.
            val events = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                fx.eventBus.events
                    .filter { it.type == EventTypes.AGENT_ACTIVITY || it.type == EventTypes.COMMIT_CREATED }
                    .take(2).toList()
            }
            fx.tools.delete(fx.write, "notes/c.md", rev)
            val got = withTimeout(3_000) { events.await() }
            // An MCP delete names the tool on agent.activity only; both events carry the new .trash/ path.
            val activity = got.single { it.type == EventTypes.AGENT_ACTIVITY }.data
            assertEquals("delete", activity["tool"]!!.jsonPrimitive.content)
            for (ev in got) assertTrue(ev.data["path"]!!.jsonPrimitive.content.startsWith(".trash/"), "${ev.type}: ${ev.data}")
        }
        // So the pane reloads on a trash tool or a .trash/ path in any event, not only on commit.created with a tool.
        val js = Files.readString(viewer.resolve("app.js"))
        for (s in listOf("touchesTrash(ev)", "TRASH_TOOLS.has(d.tool)", "startsWith(\".trash/\")", "\"delete\", \"restore\", \"purge\"")) {
            assertTrue(js.contains(s), "app.js must contain $s")
        }
        assertFalse(js.contains("ev.type === \"commit.created\" && (tool === \"delete\""), "the trash reload must not need commit.created")
    }

    @Test
    fun `the pane's restore request succeeds same-origin`(): Unit = withViewer { engine, port ->
        writeAndDelete(engine, "notes/b.md", "beta\n")
        val node = files(Json.parseToJsonElement(get(port, "/api/v1/trash").body())).single()
        val trashPath = node["path"]!!.jsonPrimitive.content
        val to = node["originalPath"]!!.jsonPrimitive.content

        val r = post(port, "/api/v1/file/restore", """{"trashPath":"$trashPath","to":"$to"}""")
        assertEquals(200, r.statusCode(), r.body())
        assertEquals("notes/b.md", Json.parseToJsonElement(r.body()).jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("beta\n", engine.read("notes/b.md")!!.text)
        assertTrue(files(Json.parseToJsonElement(get(port, "/api/v1/trash").body())).isEmpty())

        // A second click on the restored row: the pane treats this as "already restored".
        val again = post(port, "/api/v1/file/restore", """{"trashPath":"$trashPath","to":"$to"}""")
        assertEquals(404, again.statusCode(), again.body())

        // And the pane builds this body: trashPath always, `to` when the original path is known.
        val js = get(port, "/app.js").body()
        for (s in listOf("{ trashPath, to }", "{ trashPath }", "\"Content-Type\": \"application/json\"")) {
            assertTrue(js.contains(s), "app.js must contain $s")
        }
    }
}
