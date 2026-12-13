package dev.svod.engine.events

import com.sun.net.httpserver.HttpServer
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WebhookDispatcherTest {

    private class Hit(val path: String, val headers: Map<String, String>, val body: String)

    /** A local stub: answers each request with the next code of [codes] (the last one repeats). */
    private class Stub(vararg codes: Int) : AutoCloseable {
        val hits: MutableList<Hit> = Collections.synchronizedList(mutableListOf())
        private val answers = codes.toList().ifEmpty { listOf(200) }
        private val n = AtomicInteger()
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                hits += Hit(ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
                val code = answers[minOf(n.getAndIncrement(), answers.size - 1)]
                if (code in 300..399) ex.responseHeaders.add("Location", "/elsewhere")
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}/hook?token=QUERYSECRET"
        override fun close() = server.stop(0)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun dispatcher(
        bus: EventBus, vararg hooks: SvodConfig.WebhookSettings, guard: RemoteGuard = RemoteGuard.OFF,
    ) = WebhookDispatcher(scope, bus, hooks.toList(), guard, maxAttempts = 3, backoffMillis = 10).also { it.start() }

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
    }

    private fun publishCommit(bus: EventBus) = bus.publish(EventTypes.COMMIT_CREATED) {
        put("commit", "abc123"); put("path", "notes/a.md"); put("author", "Scribe"); put("agentId", "scribe")
        put("vault", "team"); put("content", "NOTE_TEXT_MUST_NOT_LEAVE")
    }

    @Test
    fun `a subscribed event is posted once as metadata-only JSON`() {
        Stub().use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            bus.publish(EventTypes.FILE_CHANGED) { put("path", "notes/a.md") }
            bus.publish(EventTypes.CONFLICT) { put("path", "notes/a.md") }
            publishCommit(bus)
            waitFor { stub.hits.isNotEmpty() }
            Thread.sleep(200)
            d.stop()
            assertEquals(1, stub.hits.size, "only the subscribed event, once")
            val hit = stub.hits.single()
            assertEquals("/hook", hit.path)
            val body = Json.parseToJsonElement(hit.body).jsonObject
            assertEquals(setOf("type", "ts", "vault", "path", "agent", "commit"), body.keys)
            assertEquals("commit.created", body["type"]!!.jsonPrimitive.content)
            assertEquals("team", body["vault"]!!.jsonPrimitive.content)
            assertEquals("notes/a.md", body["path"]!!.jsonPrimitive.content)
            assertEquals("scribe", body["agent"]!!.jsonPrimitive.content)
            assertEquals("abc123", body["commit"]!!.jsonPrimitive.content)
            assertTrue("NOTE_TEXT_MUST_NOT_LEAVE" !in hit.body, "no note content")
            assertEquals("application/json", hit.headers["content-type"])
            assertEquals("svod-engine/${SvodNode.ENGINE_VERSION}", hit.headers["user-agent"])
            assertEquals("commit.created", hit.headers["x-svod-event"])
            assertTrue(!hit.headers["x-svod-delivery"].isNullOrBlank())
            assertEquals(null, hit.headers["x-svod-signature"], "unsigned without secretRef")
        }
    }

    @Test
    fun `the agent falls back to the author`() {
        val ev = SvodEvent("commit.created", 1L, kotlinx.serialization.json.buildJsonObject { put("author", "Ada"); put("path", "p.md") })
        assertEquals("Ada", WebhookDispatcher.jsonBody(ev)["agent"]!!.jsonPrimitive.content)
    }

    @Test
    fun `slack text escapes control characters so a path cannot mention or link`() {
        val ev = SvodEvent("commit.created", 1L, kotlinx.serialization.json.buildJsonObject { put("path", "notes/<!channel>&<https://x|y>.md") })
        val text = WebhookDispatcher.slackBody(ev)["text"]!!.jsonPrimitive.content
        assertTrue('<' !in text && '>' !in text, text)
        assertTrue("&lt;!channel&gt;&amp;" in text, text)
    }

    @Test
    fun `a secretRef signs the body with HMAC-SHA256`() {
        val secretFile = Files.createTempFile("svod-hook-", ".secret")
        Files.writeString(secretFile, "hook-secret\n")
        Stub().use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created"), secretRef = "file:$secretFile"))
            publishCommit(bus)
            waitFor { stub.hits.isNotEmpty() }
            d.stop()
            val hit = stub.hits.single()
            val expected = "sha256=" + WebhookDispatcher.hmacHex("hook-secret".toByteArray(), hit.body.toByteArray())
            assertEquals(expected, hit.headers["x-svod-signature"])
            // Independently computed HMAC-SHA256 of a known input, so hmacHex itself is checked too.
            assertEquals(
                "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
                WebhookDispatcher.hmacHex("key".toByteArray(), "The quick brown fox jumps over the lazy dog".toByteArray()),
            )
        }
    }

    @Test
    fun `5xx and 429 are retried, other 4xx are not, redirects are not followed`() {
        Stub(503, 429, 200).use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            publishCommit(bus)
            waitFor { stub.hits.size >= 3 }
            Thread.sleep(200)
            d.stop()
            assertEquals(3, stub.hits.size, "two retries, then delivered")
            assertEquals(1, stub.hits.map { it.headers["x-svod-delivery"] }.toSet().size, "one delivery id across retries")
        }
        Stub(500).use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            publishCommit(bus)
            waitFor { stub.hits.size >= 3 }
            Thread.sleep(300)
            d.stop()
            assertEquals(3, stub.hits.size, "gives up after maxAttempts")
        }
        Stub(400).use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            publishCommit(bus)
            waitFor { stub.hits.isNotEmpty() }
            Thread.sleep(300)
            d.stop()
            assertEquals(1, stub.hits.size, "a 4xx is final")
        }
        Stub(302).use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            publishCommit(bus)
            waitFor { stub.hits.isNotEmpty() }
            Thread.sleep(300)
            d.stop()
            assertEquals(listOf("/hook"), stub.hits.map { it.path }, "the redirect target is never requested")
        }
    }

    @Test
    fun `slack format sends a text body`() {
        Stub().use { stub ->
            val bus = EventBus()
            val d = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("memory.review_pending"), format = "slack"))
            bus.publish(EventTypes.MEMORY_REVIEW_PENDING) {
                put("path", "memory/fact/x.md"); put("commit", "abc123"); put("agentId", "scribe"); put("vault", "team")
                put("tool", "remember"); put("reason", "requireReview")
            }
            waitFor { stub.hits.isNotEmpty() }
            d.stop()
            val body = Json.parseToJsonElement(stub.hits.single().body).jsonObject
            assertEquals(setOf("text"), body.keys)
            val text = body["text"]!!.jsonPrimitive.content
            assertTrue("memory.review_pending" in text && "memory/fact/x.md" in text && "scribe" in text, text)
        }
    }

    @Test
    fun `denyPrivateRemotes refuses a loopback hook and an unresolvable secret skips its hook`() {
        Stub().use { stub ->
            val bus = EventBus()
            val d1 = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")), guard = RemoteGuard(true))
            val d2 = dispatcher(
                bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created"), secretRef = "env:SVOD_TEST_UNSET_WEBHOOK_SECRET_9F2"),
            )
            publishCommit(bus)
            Thread.sleep(600)
            d1.stop(); d2.stop()
            assertTrue(stub.hits.isEmpty(), "no request reached the stub")
        }
    }

    @Test
    fun `an unreachable hook never throws and a stopped dispatcher sends nothing`() {
        val bus = EventBus()
        val d = dispatcher(bus, SvodConfig.WebhookSettings("http://127.0.0.1:1/hook", listOf("commit.created"), timeoutSeconds = 1))
        publishCommit(bus)
        Thread.sleep(300)
        d.stop()
        Stub().use { stub ->
            val d2 = dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            d2.stop()
            publishCommit(bus)
            Thread.sleep(300)
            assertTrue(stub.hits.isEmpty())
        }
        scope.cancel()
    }
}
