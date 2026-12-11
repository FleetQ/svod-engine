package dev.svod.engine.events

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebhookDispatcherTest {

    private class Received(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        val json: JsonObject get() = Json.parseToJsonElement(body).jsonObject
    }

    /** A local stub receiver: records every request and answers with the next queued status (200 when empty). */
    private class Stub : AutoCloseable {
        val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())
        val statuses = ConcurrentLinkedQueue<Int>()
        private val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                val headers = ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.first() }
                received += Received(ex.requestMethod, ex.requestURI.path, headers, body)
                val code = statuses.poll() ?: 200
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}/hook"
        override fun close() = server.stop(0)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bus = EventBus()

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun dispatcher(vararg hooks: SvodConfig.WebhookSettings, guard: RemoteGuard = RemoteGuard.OFF) =
        WebhookDispatcher(scope, bus, hooks.toList(), guard, maxAttempts = 3, backoffMillis = 20).also { it.start() }

    private suspend fun awaitCount(stub: Stub, n: Int) = withTimeout(5_000) {
        while (stub.received.size < n) delay(20)
    }

    private fun publishCommit() = bus.publish(EventTypes.COMMIT_CREATED) {
        put("commit", "abc123"); put("path", "notes/a.md"); put("author", "Scribe"); put("agentId", "scribe"); put("vault", "work")
        put("content", "NOTE_TEXT_MUST_NOT_LEAK")
    }

    @Test
    fun `a subscribed event is posted once as metadata-only JSON with the delivery headers`() = runBlocking {
        Stub().use { stub ->
            val d = dispatcher(SvodConfig.WebhookSettings(stub.url, listOf(EventTypes.COMMIT_CREATED)))
            bus.publish(EventTypes.FILE_CHANGED) { put("path", "notes/a.md") } // not subscribed
            publishCommit()
            awaitCount(stub, 1)
            delay(200)
            d.stop()
            assertEquals(1, stub.received.size, "exactly one delivery")
            val r = stub.received.single()
            assertEquals("POST", r.method)
            assertEquals("/hook", r.path)
            val body = r.json
            assertEquals(setOf("type", "ts", "vault", "path", "agent", "commit"), body.keys)
            assertEquals("commit.created", body["type"]!!.jsonPrimitive.content)
            assertEquals("work", body["vault"]!!.jsonPrimitive.content)
            assertEquals("notes/a.md", body["path"]!!.jsonPrimitive.content)
            assertEquals("scribe", body["agent"]!!.jsonPrimitive.content, "agent is the agentId, not the author name")
            assertEquals("abc123", body["commit"]!!.jsonPrimitive.content)
            assertFalse("NOTE_TEXT_MUST_NOT_LEAK" in r.body, "note content is never forwarded")
            assertTrue(r.headers["content-type"]!!.startsWith("application/json"))
            assertEquals("svod-engine/${SvodNode.ENGINE_VERSION}", r.headers["user-agent"])
            assertEquals("commit.created", r.headers["x-svod-event"])
            assertNotNull(java.util.UUID.fromString(r.headers["x-svod-delivery"]))
            assertEquals(null, r.headers["x-svod-signature"], "unsigned without a secretRef")
        }
    }

    @Test
    fun `a secretRef signs the body with HMAC-SHA256`() = runBlocking {
        Stub().use { stub ->
            val secretFile = Files.createTempFile("svod-hook-", ".secret")
            Files.writeString(secretFile, "shh-test-secret\n")
            dispatcher(SvodConfig.WebhookSettings(stub.url, listOf(EventTypes.COMMIT_CREATED), secretRef = "file:$secretFile"))
            publishCommit()
            awaitCount(stub, 1)
            val r = stub.received.single()
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec("shh-test-secret".toByteArray(), "HmacSHA256")) }
            val expected = "sha256=" + mac.doFinal(r.body.toByteArray()).joinToString("") { "%02x".format(it) }
            assertEquals(expected, r.headers["x-svod-signature"])
        }
    }

    @Test
    fun `a 5xx is retried and a 4xx is not`() = runBlocking {
        Stub().use { retried ->
            retried.statuses += listOf(500, 429)
            dispatcher(SvodConfig.WebhookSettings(retried.url, listOf(EventTypes.COMMIT_CREATED)))
            publishCommit()
            awaitCount(retried, 3)
            val ids = retried.received.map { it.headers["x-svod-delivery"] }.toSet()
            assertEquals(1, ids.size, "retries keep the same delivery id")
        }
        Stub().use { gaveUp ->
            gaveUp.statuses += listOf(500, 500, 500, 500)
            dispatcher(SvodConfig.WebhookSettings(gaveUp.url, listOf(EventTypes.CONFLICT)))
            bus.publish(EventTypes.CONFLICT) { put("path", "x.md") }
            awaitCount(gaveUp, 3)
            delay(300)
            assertEquals(3, gaveUp.received.size, "at most maxAttempts tries")
        }
        Stub().use { rejected ->
            rejected.statuses += 400
            dispatcher(SvodConfig.WebhookSettings(rejected.url, listOf(EventTypes.AGENT_ACTIVITY)))
            bus.publish(EventTypes.AGENT_ACTIVITY) { put("agentId", "scribe") }
            awaitCount(rejected, 1)
            delay(300)
            assertEquals(1, rejected.received.size, "a 4xx other than 429 is not retried")
        }
    }

    @Test
    fun `slack format posts a text message`() = runBlocking {
        Stub().use { stub ->
            dispatcher(SvodConfig.WebhookSettings(stub.url, listOf(EventTypes.MEMORY_REVIEW_PENDING), format = "slack"))
            bus.publish(EventTypes.MEMORY_REVIEW_PENDING) {
                put("vault", "work"); put("path", "memory/fact/x.md"); put("agentId", "scribe"); put("commit", "abc123"); put("reason", "requireReview")
            }
            awaitCount(stub, 1)
            val body = stub.received.single().json
            assertEquals(setOf("text"), body.keys)
            val text = body["text"]!!.jsonPrimitive.content
            assertTrue("memory.review_pending" in text && "memory/fact/x.md" in text && "work" in text, text)
        }
    }

    @Test
    fun `slack text escapes mention and link markup from an agent-chosen path`() {
        val ev = SvodEvent(EventTypes.COMMIT_CREATED, 0, kotlinx.serialization.json.buildJsonObject { put("path", "notes/<!channel>&.md") })
        val text = WebhookDispatcher.bodyFor("slack", ev)["text"]!!.jsonPrimitive.content
        assertTrue("notes/&lt;!channel&gt;&amp;.md" in text && "<" !in text, text)
    }

    @Test
    fun `a hook whose secret cannot be resolved is skipped and the others still deliver`() = runBlocking {
        Stub().use { broken ->
            Stub().use { ok ->
                dispatcher(
                    SvodConfig.WebhookSettings(broken.url, listOf(EventTypes.COMMIT_CREATED), secretRef = "env:SVOD_TEST_UNSET_WEBHOOK_SECRET_9X"),
                    SvodConfig.WebhookSettings(ok.url, listOf(EventTypes.COMMIT_CREATED)),
                )
                publishCommit()
                awaitCount(ok, 1)
                delay(200)
                assertEquals(0, broken.received.size, "no unsigned delivery for a hook whose secret is missing")
            }
        }
    }

    @Test
    fun `denyPrivateRemotes keeps the dispatcher off private addresses`() = runBlocking {
        Stub().use { stub ->
            dispatcher(SvodConfig.WebhookSettings(stub.url, listOf(EventTypes.COMMIT_CREATED)), guard = RemoteGuard(true))
            publishCommit()
            delay(500)
            assertEquals(0, stub.received.size, "a loopback hook is refused by the guard")
        }
    }

    @Test
    fun `an unreachable receiver never throws and stop is clean`() = runBlocking {
        val d = dispatcher(SvodConfig.WebhookSettings("http://127.0.0.1:1/none", listOf(EventTypes.COMMIT_CREATED), timeoutSeconds = 1))
        publishCommit()
        delay(300)
        d.stop()
        bus.publish(EventTypes.COMMIT_CREATED) { put("commit", "after-stop") }
    }
}
