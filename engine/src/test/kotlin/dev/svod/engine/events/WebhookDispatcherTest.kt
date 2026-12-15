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
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebhookDispatcherTest {

    private class Hit(val headers: Map<String, String>, val body: String)

    private class Stub(private val statuses: List<Int> = listOf(200)) : AutoCloseable {
        val hits = CopyOnWriteArrayList<Hit>()
        private val n = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { ex ->
                val body = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
                hits += Hit(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
                val code = statuses[minOf(n.getAndIncrement(), statuses.size - 1)]
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}/hook"
        override fun close() = server.stop(0)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun dispatcher(bus: EventBus, vararg hooks: SvodConfig.WebhookSettings, guard: RemoteGuard = RemoteGuard(false)) =
        WebhookDispatcher(scope, bus, hooks.toList(), guard, backoffMillis = 20).also { it.start() }

    private fun waitFor(what: String, cond: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!cond()) delay(20) }
    }

    @Test
    fun `a subscribed event is posted once as metadata-only json`() {
        Stub().use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created")))
            bus.publish(EventTypes.COMMIT_CREATED) {
                put("commit", "abc123"); put("path", "notes/a.md"); put("agentId", "scribe"); put("author", "Someone"); put("vault", "v1")
                put("text", "NOTE BODY MUST NOT LEAK")
            }
            bus.publish(EventTypes.CONFLICT) { put("path", "notes/b.md") }
            waitFor("post") { stub.hits.size >= 1 }
            runBlocking { delay(200) }
            assertEquals(1, stub.hits.size)
            val hit = stub.hits.single()
            val j = Json.parseToJsonElement(hit.body).jsonObject
            assertEquals("commit.created", j["type"]!!.jsonPrimitive.content)
            assertNotNull(j["ts"])
            assertEquals("v1", j["vault"]!!.jsonPrimitive.content)
            assertEquals("notes/a.md", j["path"]!!.jsonPrimitive.content)
            assertEquals("scribe", j["agent"]!!.jsonPrimitive.content)
            assertEquals("abc123", j["commit"]!!.jsonPrimitive.content)
            assertFalse(hit.body.contains("LEAK"))
            assertEquals("commit.created", hit.headers["x-svod-event"])
            assertNotNull(hit.headers["x-svod-delivery"])
            assertNull(hit.headers["x-svod-signature"], "unsigned without a secretRef")
        }
    }

    @Test
    fun `a secretRef signs the body with HMAC-SHA256`() {
        Stub().use { stub ->
            val bus = EventBus()
            val ref = "file:" + java.nio.file.Files.createTempFile("svod-hook-", ".key").also { java.nio.file.Files.writeString(it, "s3cret\n") }
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("commit.created"), secretRef = ref))
            bus.publish(EventTypes.COMMIT_CREATED) { put("commit", "c1"); put("path", "p.md") }
            waitFor("post") { stub.hits.isNotEmpty() }
            val hit = stub.hits.first()
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec("s3cret".toByteArray(), "HmacSHA256")) }
            val expected = "sha256=" + mac.doFinal(hit.body.toByteArray()).joinToString("") { "%02x".format(it) }
            assertEquals(expected, hit.headers["x-svod-signature"])
        }
    }

    @Test
    fun `slack format sends a text body`() {
        Stub().use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("memory.review_pending"), format = "slack"))
            bus.publish(EventTypes.MEMORY_REVIEW_PENDING) { put("path", "memory/fact/x<!channel>.md"); put("agentId", "scribe") }
            waitFor("post") { stub.hits.isNotEmpty() }
            val text = Json.parseToJsonElement(stub.hits.first().body).jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(text.contains("memory/fact/x&lt;!channel&gt;.md"), text)
            assertFalse(text.contains("<!channel>"), "an agent-chosen path must not become Slack markup")
        }
    }

    @Test
    fun `5xx is retried up to the limit and 4xx is not`() {
        Stub(listOf(500, 500, 500, 500)).use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("conflict")))
            bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
            waitFor("3 attempts") { stub.hits.size >= 3 }
            runBlocking { delay(300) }
            assertEquals(3, stub.hits.size, "gives up after maxAttempts")
        }
        Stub(listOf(500, 200)).use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("conflict")))
            bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
            waitFor("2 attempts") { stub.hits.size >= 2 }
            runBlocking { delay(200) }
            assertEquals(2, stub.hits.size, "stops after a success")
        }
        Stub(listOf(404)).use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("conflict")))
            bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
            waitFor("1 attempt") { stub.hits.isNotEmpty() }
            runBlocking { delay(300) }
            assertEquals(1, stub.hits.size, "4xx is not retried")
        }
    }

    @Test
    fun `an unreachable hook never blocks publishing`() {
        val bus = EventBus()
        dispatcher(bus, SvodConfig.WebhookSettings("http://127.0.0.1:1/hook", listOf("conflict")))
        val start = System.nanoTime()
        repeat(1_000) { bus.publish(EventTypes.CONFLICT) { put("path", "a.md") } }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000, "publish stays non-blocking")
    }

    @Test
    fun `denyPrivateRemotes refuses a hook whose https host resolves to loopback`() {
        // An https URL passes the scheme check; the injected resolver makes the address check the one that refuses.
        val url = "https://hooks.example.test/hook"
        val lookups = CopyOnWriteArrayList<String>()
        val guard = RemoteGuard(true) { host -> lookups += host; listOf(InetAddress.getByName("127.0.0.1")) }
        assertFailsWith<RemoteGuard.Refused> { guard.check(url) }
        lookups.clear()
        val bus = EventBus()
        dispatcher(bus, SvodConfig.WebhookSettings(url, listOf("conflict")), guard = guard)
        bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
        waitFor("address check") { lookups.isNotEmpty() }
        runBlocking { delay(400) }
        // One lookup: the refusal is final (not retried like an I/O error), so no request was attempted.
        assertEquals(listOf("hooks.example.test"), lookups.toList())
    }

    @Test
    fun `a hook whose secretRef cannot be resolved is skipped`() {
        Stub().use { stub ->
            val bus = EventBus()
            dispatcher(bus, SvodConfig.WebhookSettings(stub.url, listOf("conflict"), secretRef = "env:SVOD_TEST_NO_SUCH_VAR_XYZ"))
            bus.publish(EventTypes.CONFLICT) { put("path", "a.md") }
            runBlocking { delay(400) }
            assertTrue(stub.hits.isEmpty())
        }
    }
}
