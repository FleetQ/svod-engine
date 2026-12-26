package dev.svod.engine.api

import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The viewer packed into the engine: served with no checkout and no config key. */
class BundledWebViewerTest {

    private val http: HttpClient = HttpClient.newHttpClient()

    private val viewerSource: Path =
        Paths.get(System.getProperty("user.dir")).toAbsolutePath().parent.resolve("examples/web-viewer")

    private fun cfg(vault: Path = Files.createTempDirectory("svod-viewer-")) = SvodConfig(
        vaultPath = vault.toString(),
        appApiPort = 0,
        mcpPort = 0,
        embedder = SvodConfig.EmbedderSettings(provider = "none"),
        reranker = SvodConfig.RerankerSettings(provider = "none"),
        agents = listOf(SvodConfig.AgentSettings("t", "scribe", "WRITE")),
    )

    private fun request(port: Int, path: String, origin: String? = null) =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .apply { if (origin != null) header("Origin", origin) }

    private fun get(port: Int, path: String, origin: String? = null): HttpResponse<String> =
        http.send(request(port, path, origin).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(port: Int, path: String, body: String, origin: String): HttpResponse<String> =
        http.send(
            request(port, path, origin).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun contentType(r: HttpResponse<*>) = r.headers().firstValue("Content-Type").orElse("").lowercase()

    private fun withNode(config: SvodConfig, block: (Int) -> Unit) {
        val node = SvodNode.start(config)
        try {
            block(node.appApiPort)
        } finally {
            node.shutdown()
        }
    }

    private fun assertBuiltInPage(port: Int) {
        val index = get(port, "/")
        assertEquals(200, index.statusCode(), index.body())
        assertEquals(Files.readString(viewerSource.resolve("index.html")), index.body())
    }

    @Test
    fun `the jar holds the three viewer files byte for byte`() {
        for (name in listOf("index.html", "app.js", "style.css")) {
            val packed = assertNotNull(javaClass.classLoader.getResourceAsStream("web-viewer/$name"), "web-viewer/$name")
            assertContentEquals(Files.readAllBytes(viewerSource.resolve(name)), packed.use { it.readBytes() }, name)
        }
    }

    @Test
    fun `a config that sets neither key serves the viewer`() = withNode(cfg()) { port ->
        for ((path, file, type) in listOf(
            Triple("/", "index.html", "text/html"),
            Triple("/index.html", "index.html", "text/html"),
            Triple("/app.js", "app.js", "javascript"),
            Triple("/style.css", "style.css", "text/css"),
        )) {
            val r = get(port, path)
            assertEquals(200, r.statusCode(), path)
            assertTrue(type in contentType(r), "$path: ${contentType(r)}")
            assertTrue("utf-8" in contentType(r), "$path: ${contentType(r)}")
            assertEquals(Files.readString(viewerSource.resolve(file)), r.body(), path)
        }
    }

    @Test
    fun `the built-in viewer adds no catch-all`() = withNode(cfg()) { port ->
        assertBuiltInPage(port)
        val unknown = get(port, "/api/v1/does-not-exist")
        assertEquals(404, unknown.statusCode())
        assertTrue("unknown_route" in unknown.body(), unknown.body())
        assertEquals(200, get(port, "/health").statusCode())
        assertEquals(200, get(port, "/api/v1/settings").statusCode())
        for (path in listOf("/mcp", "/some/route", "/web-viewer/index.html")) {
            val r = get(port, path)
            assertEquals(404, r.statusCode(), path)
            assertTrue("<html" !in r.body().lowercase(), path)
        }
    }

    @Test
    fun `an explicit webViewerPath is served instead of the built-in files`() {
        val dir = Files.createTempDirectory("svod-own-viewer-")
        Files.writeString(dir.resolve("index.html"), "<html>my own viewer</html>")
        withNode(cfg().copy(webViewerPath = dir.toString())) { port ->
            val r = get(port, "/")
            assertEquals(200, r.statusCode())
            assertEquals("<html>my own viewer</html>", r.body())
            assertEquals("<html>my own viewer</html>", get(port, "/app.js").body(), "the built-in script is not mixed in")
        }
    }

    @Test
    fun `a webViewerPath that is not a directory does not fall back`() {
        val missing = Files.createTempDirectory("svod-own-viewer-").resolve("missing")
        withNode(cfg().copy(webViewerPath = missing.toString())) { port ->
            assertEquals(404, get(port, "/").statusCode())
            assertEquals(404, get(port, "/app.js").statusCode())
        }
    }

    @Test
    fun `webViewer false turns the viewer off with or without a path`() {
        val dir = Files.createTempDirectory("svod-own-viewer-")
        Files.writeString(dir.resolve("index.html"), "<html>my own viewer</html>")
        for (path in listOf(null, dir.toString())) {
            withNode(cfg().copy(webViewer = false, webViewerPath = path)) { port ->
                assertEquals(404, get(port, "/").statusCode(), "webViewerPath=$path")
                assertEquals(200, get(port, "/health").statusCode())
            }
        }
    }

    @Test
    fun `without localAdmin the viewer is off unless asked for`() {
        val shared = cfg().copy(
            localAdmin = false,
            users = listOf(SvodConfig.UserSettings("boss", "Boss", keyRef = "env:SVOD_TEST_UNSET_KEY", admin = true)),
        )
        withNode(shared) { port -> assertEquals(404, get(port, "/").statusCode()) }
        withNode(shared.copy(vaultPath = Files.createTempDirectory("svod-viewer-").toString(), webViewer = true)) { port ->
            assertBuiltInPage(port)
            assertEquals(401, get(port, "/api/v1/settings").statusCode())
        }
    }

    @Test
    fun `the viewer does not loosen the Origin check`() = withNode(cfg()) { port ->
        assertBuiltInPage(port)
        assertEquals(401, get(port, "/api/v1/settings", origin = "http://evil.example").statusCode())
        assertEquals(200, get(port, "/api/v1/settings", origin = "http://127.0.0.1:$port").statusCode())
    }

    @Test
    fun `a demo vault can be reviewed from the built-in viewer`() {
        val init = ConfigInit.write(Files.createTempDirectory("svod-viewer-demo-"), demo = true)
        withNode(init.config.copy(appApiPort = 0, mcpPort = 0)) { port ->
            assertBuiltInPage(port)
            val waiting = "demo/memory/cache-ttl.md"
            var revision: String? = null
            val deadline = System.currentTimeMillis() + 30_000
            // The index is built in the background after start.
            while (revision == null) {
                val list = get(port, "/api/v1/memory/review")
                assertEquals(200, list.statusCode(), list.body())
                revision = Json.parseToJsonElement(list.body()).jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject }
                    .firstOrNull { it["path"]!!.jsonPrimitive.content == waiting }
                    ?.get("revision")?.jsonPrimitive?.content
                if (revision == null) {
                    assertTrue(System.currentTimeMillis() < deadline, "$waiting never listed: ${list.body()}")
                    Thread.sleep(100)
                }
            }
            val approved = post(
                port, "/api/v1/memory/review",
                """{"path":"$waiting","action":"approve","expectedRevision":"$revision"}""",
                origin = "http://127.0.0.1:$port",
            )
            assertEquals(200, approved.statusCode(), approved.body())
            assertEquals("active", Json.parseToJsonElement(approved.body()).jsonObject["status"]!!.jsonPrimitive.content)
        }
    }
}
