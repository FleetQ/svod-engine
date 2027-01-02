package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `memory.approvers`: only the named people and engine admins decide memories in a covered folder. */
class FolderApproversTest {

    private val ui = Author("ui", "ui@svod.local")
    private val path = "security/x.md"

    private class Fixture(approvers: Map<String, List<String>>) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root: Path = Files.createTempDirectory("svod-approvers-")
        val secrets: Path = Files.createTempDirectory("svod-approvers-secrets-")
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()

        init {
            engine.onCommit { index.onCommit(it) }
        }

        private val view = object : VaultView {
            override val id = "a"
            override val name = "a"
            override val engine = this@Fixture.engine
            override val index = this@Fixture.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        private val router = object : VaultRouter {
            override fun ids() = listOf("a")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null || id == "a") view else null
            override fun all() = listOf<VaultView>(view)
        }

        private fun user(id: String, role: String? = "EDITOR", admin: Boolean = false): SvodConfig.UserSettings {
            val f = secrets.resolve("$id.key")
            Files.writeString(f, "k-$id")
            val grants = if (role == null) emptyList() else listOf(SvodConfig.VaultGrant("a", role))
            return SvodConfig.UserSettings(id, id, "$id@co", "file:$f", admin, grants)
        }

        private val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("a", root.toString())),
            users = listOf(user("maria"), user("ivan"), user("rita", role = "READER"), user("boss", role = null, admin = true)),
        )
        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(memoryApprovers = approvers),
            users = UserRegistry(config.toUserSpecs()),
        ).start(0)
        private val http = HttpClient.newHttpClient()

        private fun send(b: HttpRequest.Builder, key: String?): HttpResponse<String> {
            if (key != null) b.header("Authorization", "Bearer $key")
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun uri(p: String) = URI.create("http://127.0.0.1:${running.port}$p")

        fun review(action: String, path: String, key: String?, until: String? = null): HttpResponse<String> = send(
            HttpRequest.newBuilder(uri("/api/v1/memory/review"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    """{"path":"$path","action":"$action"""" + (until?.let { ""","until":"$it"""" } ?: "") + "}",
                )),
            key,
        )

        /** A create-only PUT: no expectedRevision. */
        fun create(path: String, content: String, key: String?): HttpResponse<String> = send(
            HttpRequest.newBuilder(uri("/api/v1/file?path=$path"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(buildJsonObject { put("content", content) }.toString())),
            key,
        )

        fun queue(key: String?): Map<String, JsonObject> {
            val r = send(HttpRequest.newBuilder(uri("/api/v1/memory/review")).GET(), key)
            assertEquals(200, r.statusCode(), r.body())
            return Json.parseToJsonElement(r.body()).jsonObject["items"]!!.jsonArray
                .map { it.jsonObject }.associateBy { it["path"]!!.jsonPrimitive.content }
        }

        override fun close() {
            running.stop()
            index.close()
            engine.close()
            scope.cancel()
            root.toFile().deleteRecursively()
            secrets.toFile().deleteRecursively()
        }
    }

    private val rules = mapOf("security" to listOf("maria", "rita"))

    private fun note(extra: String = "", status: String = "provisional", type: String = "fact") =
        "---\ntype: $type\nstatus: $status\n$extra---\nText."

    private suspend fun Fixture.put(at: String, text: String) {
        val o = engine.write(at, text, engine.read(at)?.revision, ui)
        assertTrue(o is WriteOutcome.Success, "$o")
    }

    private suspend fun Fixture.status(at: String) = MarkdownChunker.parse(engine.read(at)!!.text).status

    private fun HttpResponse<String>.field(name: String) =
        Json.parseToJsonElement(body()).jsonObject[name]!!.jsonPrimitive.content

    private fun assertRefused(r: HttpResponse<String>, path: String) {
        assertEquals(403, r.statusCode(), r.body())
        assertEquals("not_approver", r.field("error"))
        val message = r.field("message")
        for (needle in listOf(path, "maria", "rita", "admin")) assertTrue(needle in message, message)
    }

    private fun assertOk(r: HttpResponse<String>) = assertEquals(200, r.statusCode(), r.body())

    @Test
    fun `an editor who is not named cannot approve, decline or reopen`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note())
            for (action in listOf("approve", "decline", "reopen")) assertRefused(fx.review(action, path, "k-ivan"), path)
            assertEquals(1, fx.engine.history(path).size, "no commit is written")
        }
    }

    @Test
    fun `an editor can write a rule in a covered folder but only an approver makes it active`(): Unit = runBlocking {
        Fixture(mapOf("memory/policy" to listOf("maria"))).use { fx ->
            val rule = "memory/policy/rule-0123456789abcd.md"
            assertOk(fx.create(rule, note(type = "policy"), "k-ivan"))
            val refused = fx.review("approve", rule, "k-ivan")
            assertEquals(403, refused.statusCode(), refused.body())
            assertEquals("not_approver", refused.field("error"))
            assertTrue("maria" in refused.field("message"), refused.body())
            assertEquals("provisional", fx.status(rule))
            assertOk(fx.review("approve", rule, "k-maria"))
            assertEquals("active", fx.status(rule))
        }
    }

    @Test
    fun `only an approver can defer in a listed folder`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note())
            val until = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(7).toString()
            assertRefused(fx.review("defer", path, "k-ivan", until), path)
            assertEquals(1, fx.engine.history(path).size, "no commit is written")
            assertOk(fx.review("defer", path, "k-maria", until))
            assertEquals(2, fx.engine.history(path).size)
            assertEquals("provisional", fx.status(path))
        }
    }

    @Test
    fun `the named approver, an admin and the keyless local UI decide`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note())
            assertOk(fx.review("approve", path, "k-maria"))
            assertOk(fx.review("reopen", path, "k-boss"))
            assertOk(fx.review("decline", path, null))
            assertEquals("revoked", fx.status(path))
        }
    }

    @Test
    fun `naming a reader does not widen their access`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note())
            val r = fx.review("approve", path, "k-rita")
            assertEquals(403, r.statusCode(), r.body())
            assertEquals("provisional", fx.status(path))
        }
    }

    @Test
    fun `only an approver can retire an active never-reviewed memory in a covered folder`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note(status = "active"))
            assertRefused(fx.review("decline", path, "k-ivan"), path)
            assertEquals(403, fx.review("decline", path, "k-rita").statusCode())
            assertEquals(1, fx.engine.history(path).size, "no commit is written")
            assertEquals("active", fx.status(path))
            assertOk(fx.review("decline", path, "k-maria"))
            assertEquals("revoked", fx.status(path))
        }
    }

    @Test
    fun `a folder without approvers is open to any editor`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put("security-archive/x.md", note())
            assertOk(fx.review("approve", "security-archive/x.md", "k-ivan"))
        }
    }

    @Test
    fun `an approval cannot revoke a procedure in a covered folder`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            val old = "security/deploy.md"
            val new = "memory/procedure/deploy-v2.md"
            fx.put(old, note(status = "active", type = "procedure"))
            fx.put(new, note("supersedes: $old\n", type = "procedure"))
            assertRefused(fx.review("approve", new, "k-ivan"), old)
            assertEquals("active", fx.status(old))
            assertEquals("provisional", fx.status(new))
            assertEquals(1, fx.engine.history(old).size)
            assertEquals(1, fx.engine.history(new).size)
            assertOk(fx.review("approve", new, "k-maria"))
            assertEquals("revoked", fx.status(old))
        }
    }

    @Test
    fun `the queue says who can decide each covered note`(): Unit = runBlocking {
        Fixture(rules).use { fx ->
            fx.put(path, note())
            fx.put("memory/fact/open.md", note())
            fx.index.waitIdle()

            fun canReview(key: String?) = fx.queue(key).getValue(path)["canReview"]!!.jsonPrimitive.content
            assertEquals("false", canReview("k-ivan"))
            assertEquals("true", canReview("k-maria"))
            assertEquals("true", canReview("k-boss"))
            assertEquals("true", canReview(null))
            assertEquals("false", canReview("k-rita"), "a reader cannot review, named or not")

            val items = fx.queue("k-ivan")
            assertEquals(listOf("maria", "rita"), items.getValue(path)["approvers"]!!.jsonArray.map { it.jsonPrimitive.content })
            val open = items.getValue("memory/fact/open.md")
            assertFalse("approvers" in open, "$open")
            assertFalse("canReview" in open, "$open")
        }
    }

    @Test
    fun `an empty map changes nothing`(): Unit = runBlocking {
        Fixture(emptyMap()).use { fx ->
            fx.put(path, note())
            fx.index.waitIdle()
            val item = fx.queue("k-ivan").getValue(path)
            assertFalse("approvers" in item || "canReview" in item, "$item")
            assertOk(fx.review("approve", path, "k-ivan"))
        }
    }
}
