package dev.svod.engine.events

import com.sun.net.httpserver.HttpServer
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebhookDispatcherTest {

    private class Hit(val headers: Map<String, String>, val body: String)

    private class Stub(private val statuses: (Int) -> Int = { 200 }) : AutoCloseable {
        val hits = CopyOnWriteArrayList<Hit>()
        private val calls = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hook") { ex ->
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                hits += Hit(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
                val code = statuses(calls.incrementAndGet())
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}/hook?token=Q"
        override fun close() = server.stop(0)
    }

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) = runBlocking {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) delay(20)
    }

    private fun run(hooks: List<SvodConfig.WebhookSettings>, block: (EventBus) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bus = EventBus()
        val d = WebhookDispatcher(scope, bus, hooks, RemoteGuard(false), maxAttempts = 3, backoffMillis = 10)
        d.start()
        try {
            Thread.sleep(200) // let the collector subscribe (replay=0 SharedFlow)
            block(bus)
        } finally {
            d.stop()
            scope.cancel()
        }
    }

    @Test
    fun `a subscribed event is posted once as metadata-only json`() {
        Stub().use { stub ->
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))) { bus ->
                bus.publish(EventTypes.COMMIT_CREATED) {
                    put("commit", "abc123"); put("path", "notes/a.md"); put("agentId", "scribe"); put("vault", "v1")
                    put("content", "SECRET NOTE TEXT")
                }
                bus.publish(EventTypes.INDEX_UPDATED) { put("path", "other") }
                waitFor { stub.hits.isNotEmpty() }
                Thread.sleep(300)
            }
            assertEquals(1, stub.hits.size)
            val hit = stub.hits.single()
            val j = Json.parseToJsonElement(hit.body).jsonObject
            assertEquals("commit.created", j["type"]!!.jsonPrimitive.content)
            assertEquals("v1", j["vault"]!!.jsonPrimitive.content)
            assertEquals("notes/a.md", j["path"]!!.jsonPrimitive.content)
            assertEquals("scribe", j["agent"]!!.jsonPrimitive.content)
            assertEquals("abc123", j["commit"]!!.jsonPrimitive.content)
            assertTrue("ts" in j)
            assertFalse(hit.body.contains("SECRET NOTE TEXT"), "no note content in the body")
            assertEquals("application/json", hit.headers["content-type"])
            assertEquals("commit.created", hit.headers["x-svod-event"])
            assertTrue(hit.headers["x-svod-delivery"]!!.isNotBlank())
            assertTrue(hit.headers["user-agent"]!!.startsWith("svod-engine/"))
            assertFalse("x-svod-signature" in hit.headers, "unsigned without a secretRef")
        }
    }

    @Test
    fun `the body is signed with HMAC-SHA256 when a secret is set`() {
        Stub().use { stub ->
            val ref = "env:PATH" // always set; only used as a stand-in secret value
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("conflict"), secretRef = ref))) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
                waitFor { stub.hits.isNotEmpty() }
            }
            val hit = stub.hits.single()
            val secret = System.getenv("PATH")
            val expected = "sha256=" + WebhookDispatcher.sign(secret, hit.body.toByteArray(Charsets.UTF_8))
            assertEquals(expected, hit.headers["x-svod-signature"])
        }
    }

    @Test
    fun `5xx is retried up to the limit, other 4xx is not`() {
        Stub { 503 }.use { stub ->
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("conflict")))) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
                waitFor { stub.hits.size >= 3 }
                Thread.sleep(300)
            }
            assertEquals(3, stub.hits.size)
        }
        Stub { if (it == 1) 429 else 200 }.use { stub ->
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("conflict")))) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
                waitFor { stub.hits.size >= 2 }
                Thread.sleep(300)
            }
            assertEquals(2, stub.hits.size, "429 is retried, then the 200 ends delivery")
        }
        Stub { 404 }.use { stub ->
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("conflict")))) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
                waitFor { stub.hits.isNotEmpty() }
                Thread.sleep(300)
            }
            assertEquals(1, stub.hits.size)
        }
    }

    @Test
    fun `slack format sends a text body and an unreachable hook never throws`() {
        Stub().use { stub ->
            run(
                listOf(
                    SvodConfig.WebhookSettings("http://127.0.0.1:1/none", listOf("conflict")),
                    SvodConfig.WebhookSettings(stub.url, listOf("conflict"), format = "slack"),
                ),
            ) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md"); put("agentId", "scribe") }
                waitFor { stub.hits.isNotEmpty() }
            }
            val j = Json.parseToJsonElement(stub.hits.single().body).jsonObject
            assertTrue(j["text"]!!.jsonPrimitive.content.contains("conflict"))
            assertFalse("type" in j)
        }
    }

    @Test
    fun `a hook whose secret cannot be resolved is skipped`() {
        Stub().use { stub ->
            run(listOf(SvodConfig.WebhookSettings(stub.url, listOf("conflict"), secretRef = "env:SVOD_NO_SUCH_VAR_XYZ"))) { bus ->
                bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
                Thread.sleep(400)
            }
            assertEquals(0, stub.hits.size)
        }
    }
}
