package dev.svod.engine.api

import com.atlassian.oai.validator.OpenApiInteractionValidator
import com.atlassian.oai.validator.model.Request
import com.atlassian.oai.validator.model.SimpleResponse
import dev.svod.engine.core.Author
import dev.svod.engine.events.EventBus
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.mcp.McpFixture
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `GET /api/v1/lint`: engine-admin only, read-only vault health report on a running engine. */
class LintEndpointTest {

    private class Fx : AutoCloseable {
        val main = McpFixture(vaultId = "main")
        val team = McpFixture(vaultId = "team")
        private val secrets = Files.createTempDirectory("svod-lint-secrets-")
        private fun keyRef(id: String, value: String) = secrets.resolve("user-$id.key").also { Files.writeString(it, value) }.let { "file:$it" }
        val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("main", main.root.toString()), SvodConfig.VaultSettings("team", team.root.toString())),
            defaultVault = "main",
            users = listOf(
                SvodConfig.UserSettings("boss", "Boss Person", "boss@co", keyRef("boss", "k-admin"), admin = true),
                SvodConfig.UserSettings("maria", "Maria", "maria@co", keyRef("maria", "k-editor"), grants = listOf(SvodConfig.VaultGrant("main", "EDITOR"))),
                SvodConfig.UserSettings("rita", "Rita", "rita@co", keyRef("rita", "k-reader"), grants = listOf(SvodConfig.VaultGrant("main", "READER"))),
            ),
        )
        private fun view(id: String, fx: McpFixture) = object : VaultView {
            override val id = id
            override val name = id
            override val engine = fx.engine
            override val index = fx.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        private val views = mapOf("main" to view("main", main), "team" to view("team", team))
        private val router = object : VaultRouter {
            override fun ids() = listOf("main", "team")
            override fun defaultId() = "main"
            override fun resolve(id: String?): VaultView? = views[id ?: "main"]
            override fun all() = views.values.toList()
        }
        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false),
            users = UserRegistry(config.toUserSpecs()),
        ).start(0)
        private val http = HttpClient.newHttpClient()
        fun get(query: String, key: String? = "k-admin"): HttpResponse<String> {
            val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${running.port}/api/v1/lint$query"))
            if (key != null) b.header("Authorization", "Bearer $key")
            return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString())
        }

        override fun close() { running.stop(); main.close(); team.close() }
    }

    private val author = Author("Zed Author", "zed@x.test")
    private fun obj(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private suspend fun seedTeam(fx: Fx) {
        fx.team.engine.write("old.md", "---\nexpires_at: 2000-01-01\n---\n# Old\nold fact", null, author)
        fx.team.engine.write("links.md", "# Links\nsee [[nowhere]]", null, author)
    }

    @Test
    fun `admin gets findings, fixes and summary for the named vault`(): Unit = runBlocking {
        Fx().use { fx ->
            seedTeam(fx)
            val res = fx.get("?vault=team")
            assertEquals(200, res.statusCode(), res.body())
            val j = obj(res.body())
            assertFalse("command" in j.keys)
            assertFalse("exitCode" in j.keys)
            val s = j["summary"]!!.jsonObject
            assertEquals(2, s["total"]!!.jsonPrimitive.int)
            assertEquals(1, s["expired"]!!.jsonPrimitive.int)
            assertEquals(1, s["brokenLinks"]!!.jsonPrimitive.int)
            assertEquals(0, s["contradictions"]!!.jsonPrimitive.int)
            assertEquals(0, s["stale"]!!.jsonPrimitive.int)
            assertEquals(0, s["duplicates"]!!.jsonPrimitive.int)
            assertEquals(180, s["staleDays"]!!.jsonPrimitive.int)
            val findings = j["findings"]!!.jsonArray.map { it.jsonObject }
            val expired = findings.single { it["check"]!!.jsonPrimitive.content == "expired" }
            assertEquals("fail", expired["level"]!!.jsonPrimitive.content)
            assertEquals("old.md", expired["path"]!!.jsonPrimitive.content)
            assertTrue(expired["message"]!!.jsonPrimitive.content.startsWith("expired "))
            assertEquals("renew expires_at or delete the note", expired["fix"]!!.jsonPrimitive.content)
            val broken = findings.single { it["check"]!!.jsonPrimitive.content == "broken-link" }
            assertEquals("links.md", broken["path"]!!.jsonPrimitive.content)
            assertEquals("[[nowhere]]", broken["message"]!!.jsonPrimitive.content)
            assertEquals("create the target note or fix the wikilink", broken["fix"]!!.jsonPrimitive.content)

            // Omitting ?vault= lints the default vault, which is clean.
            val def = obj(fx.get("").body())
            assertEquals(0, def["summary"]!!.jsonObject["total"]!!.jsonPrimitive.int)
            assertEquals(0, def["findings"]!!.jsonArray.size)
        }
    }

    @Test
    fun `staleDays is echoed and validated`(): Unit = runBlocking {
        Fx().use { fx ->
            val ok = fx.get("?vault=team&staleDays=30")
            assertEquals(200, ok.statusCode(), ok.body())
            assertEquals(30, obj(ok.body())["summary"]!!.jsonObject["staleDays"]!!.jsonPrimitive.int)
            for (bad in listOf("0", "-1", "x", "1.5")) {
                val r = fx.get("?vault=team&staleDays=$bad")
                assertEquals(400, r.statusCode(), "$bad: ${r.body()}")
            }
        }
    }

    @Test
    fun `non-admins get 403, no key 401, unknown vault 404`(): Unit = runBlocking {
        Fx().use { fx ->
            assertEquals(403, fx.get("?vault=main", "k-editor").statusCode())
            assertEquals(403, fx.get("?vault=main", "k-reader").statusCode())
            assertEquals(403, fx.get("?vault=team", "k-reader").statusCode())
            assertEquals(401, fx.get("?vault=main", null).statusCode())
            assertEquals(401, fx.get("?vault=main", "nope").statusCode())
            val unknown = fx.get("?vault=ghost")
            assertEquals(404, unknown.statusCode())
            assertEquals("not_found", obj(unknown.body())["error"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `private content never appears`(): Unit = runBlocking {
        Fx().use { fx ->
            fx.team.engine.write("hidden.md", "---\nprivate: true\n---\n# Hidden\nsee [[secret-target]]", null, author)
            fx.team.engine.write(
                "open.md", "# Open\npublic text\n<private>see [[hidden-target]] SECRETWORD</private>\n[[nowhere]]", null, author,
            )
            val res = fx.get("?vault=team")
            assertEquals(200, res.statusCode(), res.body())
            assertTrue("[[nowhere]]" in res.body(), "public broken link is still reported: ${res.body()}")
            for (word in listOf("secret-target", "hidden-target", "SECRETWORD")) {
                assertFalse(word in res.body(), "$word leaked: ${res.body()}")
            }
        }
    }

    @Test
    fun `a vault holding a secret gives no secret finding over HTTP and the response conforms to the contract`(): Unit = runBlocking {
        // Built at runtime so no key literal is committed; the fixture engine runs with secret scanning off.
        val token = "gh" + "p_" + ('a'..'z').joinToString("") + "0123456789"
        Fx().use { fx ->
            fx.team.engine.write("keys.md", "# Keys\nstill here\ntoken: $token\n", null, author)
            val res = fx.get("?vault=team")
            assertEquals(200, res.statusCode(), res.body())
            assertFalse(token in res.body(), "the secret leaked: ${res.body()}")
            val j = obj(res.body())
            assertFalse(j["findings"]!!.jsonArray.any { it.jsonObject["check"]!!.jsonPrimitive.content == "secret" }, res.body())
            assertFalse("secrets" in j["summary"]!!.jsonObject.keys, res.body())

            val spec = Paths.get(System.getProperty("user.dir")).parent.resolve("contract/openapi.yaml")
            val validator = OpenApiInteractionValidator.createForSpecificationUrl(spec.toUri().toString()).build()
            val resp = SimpleResponse.Builder(200).withContentType("application/json").withBody(res.body()).build()
            val report = validator.validateResponse("/api/v1/lint", Request.Method.GET, resp)
            assertFalse(report.hasErrors(), "contract violation on GET /api/v1/lint: ${report.messages}")
        }
    }

    @Test
    fun `an expiring policy is a warning over HTTP and the response conforms to the contract`(): Unit = runBlocking {
        val soon = System.currentTimeMillis() / 1000 + 3 * 86_400
        Fx().use { fx ->
            seedTeam(fx)
            fx.team.engine.write("rule.md", "---\ntype: policy\nexpires_at: $soon\n---\nShip on Mondays.", null, author)
            val res = fx.get("?vault=team")
            assertEquals(200, res.statusCode(), res.body())
            val j = obj(res.body())
            assertEquals(1, j["summary"]!!.jsonObject["expiringSoon"]!!.jsonPrimitive.int)
            val findings = j["findings"]!!.jsonArray.map { it.jsonObject }
            val expiring = findings.single { it["check"]!!.jsonPrimitive.content == "expiring-soon" }
            assertEquals("warn", expiring["level"]!!.jsonPrimitive.content)
            assertEquals("rule.md", expiring["path"]!!.jsonPrimitive.content)
            val expired = findings.single { it["check"]!!.jsonPrimitive.content == "expired" }
            assertEquals("fail", expired["level"]!!.jsonPrimitive.content)

            val spec = Paths.get(System.getProperty("user.dir")).parent.resolve("contract/openapi.yaml")
            val validator = OpenApiInteractionValidator.createForSpecificationUrl(spec.toUri().toString()).build()
            val resp = SimpleResponse.Builder(200).withContentType("application/json").withBody(res.body()).build()
            val report = validator.validateResponse("/api/v1/lint", Request.Method.GET, resp)
            assertFalse(report.hasErrors(), "contract violation on GET /api/v1/lint: ${report.messages}")
        }
    }

    @Test
    fun `lint writes nothing`(): Unit = runBlocking {
        Fx().use { fx ->
            seedTeam(fx)
            val head = fx.team.engine.head()
            val notes = fx.team.engine.readAllNotes()
            val bytes = notes.keys.associateWith { Files.readAllBytes(fx.team.root.resolve(it)).toList() }
            assertEquals(200, fx.get("?vault=team").statusCode())
            assertEquals(head, fx.team.engine.head())
            assertEquals(notes.keys, fx.team.engine.readAllNotes().keys)
            for ((path, b) in bytes) assertEquals(b, Files.readAllBytes(fx.team.root.resolve(path)).toList(), path)
        }
    }
}
