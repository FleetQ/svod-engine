package dev.svod.engine.api

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** POST /api/v1/vaults/{id}/read-only and the 423 every content-changing request gets while it is on. */
class VaultReadOnlyApiTest {

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    private fun assertLocked(r: HttpResponse<String>, what: String) {
        assertEquals(423, r.statusCode(), "$what: ${r.body()}")
        val j = json(r.body())
        assertEquals("vault_read_only", j["error"]!!.jsonPrimitive.content, what)
        assertTrue(j["message"]!!.jsonPrimitive.content.contains("default"), "$what names the vault")
    }

    private fun defaultRow(fx: ApiFixture) =
        json(fx.get("/api/v1/vaults").body())["vaults"]!!.jsonArray.single().jsonObject

    @Test
    fun `read-only refuses every content write with 423, keeps reads, and lifts cleanly`() {
        ApiFixture(NoneEmbedder).use { fx ->
            assertEquals(200, fx.put("/api/v1/file?path=a.md", """{"content":"# A\nkeep"}""").statusCode())
            assertEquals(false, defaultRow(fx)["readOnly"]!!.jsonPrimitive.boolean)
            val bytes = Files.readAllBytes(fx.root.resolve("a.md"))

            val on = fx.post("/api/v1/vaults/default/read-only", """{"readOnly":true}""")
            assertEquals(200, on.statusCode(), on.body())
            assertEquals("default", json(on.body())["id"]!!.jsonPrimitive.content)
            assertTrue(json(on.body())["readOnly"]!!.jsonPrimitive.boolean)
            assertTrue(fx.engine.readOnly)
            assertTrue(defaultRow(fx)["readOnly"]!!.jsonPrimitive.boolean, "GET /vaults shows the state")

            assertLocked(fx.put("/api/v1/file?path=a.md", """{"content":"changed"}"""), "PUT file")
            assertLocked(fx.delete("/api/v1/file?path=a.md"), "DELETE file")
            assertLocked(fx.post("/api/v1/file/move", """{"from":"a.md","to":"b.md"}"""), "move")
            assertLocked(fx.post("/api/v1/file/restore", """{"trashPath":".trash/a.md"}"""), "restore")
            assertLocked(fx.post("/api/v1/memory/review", """{"path":"a.md","action":"approve"}"""), "memory review")
            assertLocked(fx.post("/api/v1/conflicts/resolve", """{"path":"a.md","resolution":"keepMine"}"""), "conflict resolve")
            assertLocked(fx.post("/api/v1/memory/capture", """{"content":"x"}"""), "memory capture")

            assertTrue(bytes.contentEquals(Files.readAllBytes(fx.root.resolve("a.md"))), "note bytes unchanged")
            assertFalse(Files.exists(fx.root.resolve("b.md")))

            // Reads and exempt maintenance keep working.
            assertEquals(200, fx.get("/api/v1/file?path=a.md").statusCode())
            assertNotEquals(423, fx.post("/api/v1/index/pause", "{}").statusCode())
            assertNotEquals(423, fx.post("/api/v1/index/resume", "{}").statusCode())

            val off = fx.post("/api/v1/vaults/default/read-only", """{"readOnly":false}""")
            assertEquals(200, off.statusCode(), off.body())
            assertFalse(fx.engine.readOnly)
            val rev = json(fx.get("/api/v1/file?path=a.md").body())["revision"]!!.jsonPrimitive.content
            val again = fx.put("/api/v1/file?path=a.md", """{"content":"changed","expectedRevision":"$rev"}""")
            assertEquals(200, again.statusCode(), again.body())
        }
    }

    @Test
    fun `an unknown vault is 404`() {
        ApiFixture(NoneEmbedder).use { fx ->
            assertEquals(404, fx.post("/api/v1/vaults/nope/read-only", """{"readOnly":true}""").statusCode())
        }
    }

    @Test
    fun `an editor's refused write is audited as 423 and only an admin may switch`() {
        val root = Files.createTempDirectory("svod-ro-api-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(root, scope)
        val index = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val audit = ApiAuditLog(Files.createTempDirectory("svod-ro-audit-").resolve("audit-api.log"))
        val users = UserRegistry(listOf(
            UserRegistry.UserSpec("admin-key", "root", "Root", "root@example.test", admin = true),
            UserRegistry.UserSpec("editor-key", "ed", "Ed", "ed@example.test", grants = mapOf("default" to VaultRole.EDITOR)),
        ))
        val server = AppApiServer(
            vaults = SingleVaultRouter(engine, index, null, { null }),
            eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false),
            users = users,
            audit = audit,
        ).start(0)
        val http = HttpClient.newHttpClient()
        fun send(method: String, path: String, key: String, body: String = "{}") = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port}$path"))
                .header("Authorization", "Bearer $key").header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        try {
            assertEquals(403, send("POST", "/api/v1/vaults/default/read-only", "editor-key", """{"readOnly":true}""").statusCode())
            assertFalse(engine.readOnly)
            assertEquals(200, send("POST", "/api/v1/vaults/default/read-only", "admin-key", """{"readOnly":true}""").statusCode())

            assertLocked(send("PUT", "/api/v1/file?path=n.md", "editor-key", """{"content":"x"}"""), "editor PUT")
            assertEquals(200, send("GET", "/api/v1/tree", "editor-key").statusCode())

            // Monitoring writes the line after the response is sent; give it a moment.
            val deadline = System.currentTimeMillis() + 5_000
            while (audit.entries().none { it.status == 423 } && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val line = audit.entries().single { it.status == 423 }
            assertEquals("ed", line.userId)
            assertEquals("PUT", line.method)
            assertEquals("/api/v1/file", line.path)
        } finally {
            server.stop(); index.close(); engine.close()
        }
    }
}
