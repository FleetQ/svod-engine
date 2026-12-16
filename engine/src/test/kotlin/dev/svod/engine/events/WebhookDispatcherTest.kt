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
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebhookDispatcherTest {

    private class Received(val headers: Map<String, String>, val body: String)

    private class Stub(private val statuses: (Int) -> Int = { 200 }) : AutoCloseable {
        val received = CopyOnWriteArrayList<Received>()
        private val calls = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                received += Received(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
                ex.sendResponseHeaders(statuses(calls.incrementAndGet()), -1)
                ex.close()
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}/hook?token=QUERYSECRET"
        override fun close() = server.stop(0)
    }

    private fun hook(url: String, events: List<String> = listOf("commit.created"), secretRef: String? = null, format: String = "json") =
        SvodConfig.WebhookSettings(url, events, secretRef, format)

    private fun <T> withDispatcher(hooks: List<SvodConfig.WebhookSettings>, block: suspend (EventBus) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bus = EventBus()
        val d = WebhookDispatcher(scope, bus, hooks, RemoteGuard.OFF, maxAttempts = 3, backoffMillis = 20)
        d.start()
        delay(150)
        try { block(bus) } finally { d.stop(); scope.cancel() }
    }

    private suspend fun waitFor(stub: Stub, n: Int) {
        repeat(100) { if (stub.received.size >= n) return; delay(50) }
    }

    @Test
    fun `a subscribed event is posted once as metadata json`() {
        Stub().use { stub ->
            withDispatcher(listOf(hook(stub.url))) { bus ->
                bus.publish(EventTypes.COMMIT_CREATED) {
                    put("commit", kotlinx.serialization.json.JsonPrimitive("abc123"))
                    put("path", kotlinx.serialization.json.JsonPrimitive("notes/a.md"))
                    put("agentId", kotlinx.serialization.json.JsonPrimitive("scribe"))
                    put("vault", kotlinx.serialization.json.JsonPrimitive("main"))
                    put("content", kotlinx.serialization.json.JsonPrimitive("NOTE_TEXT_SECRET"))
                }
                waitFor(stub, 1)
                delay(200)
            }
            assertEquals(1, stub.received.size)
            val r = stub.received.single()
            val o = Json.parseToJsonElement(r.body).jsonObject
            assertEquals("commit.created", o["type"]!!.jsonPrimitive.content)
            assertEquals("scribe", o["agent"]!!.jsonPrimitive.content)
            assertEquals("abc123", o["commit"]!!.jsonPrimitive.content)
            assertEquals("notes/a.md", o["path"]!!.jsonPrimitive.content)
            assertEquals("main", o["vault"]!!.jsonPrimitive.content)
            assertTrue(o.containsKey("ts"))
            assertTrue("NOTE_TEXT_SECRET" !in r.body, "no note content in the body")
            assertEquals("commit.created", r.headers["x-svod-event"])
            assertTrue(r.headers["x-svod-delivery"]!!.isNotBlank())
            assertNull(r.headers["x-svod-signature"])
        }
    }

    @Test
    fun `an event the hook did not ask for is not posted`() {
        Stub().use { stub ->
            withDispatcher(listOf(hook(stub.url))) { bus ->
                bus.publish(EventTypes.CONFLICT) { }
                delay(400)
            }
            assertTrue(stub.received.isEmpty())
        }
    }

    @Test
    fun `the body is signed with hmac sha256 when a secretRef is set`() {
        val secretFile = java.nio.file.Files.createTempFile("svod-hook-secret", ".txt")
        java.nio.file.Files.writeString(secretFile, "s3cr3t\n")
        try {
            Stub().use { stub ->
                withDispatcher(listOf(hook(stub.url, secretRef = "file:$secretFile"))) { bus ->
                    bus.publish(EventTypes.COMMIT_CREATED) { }
                    waitFor(stub, 1)
                }
                val r = stub.received.single()
                val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec("s3cr3t".toByteArray(), "HmacSHA256")) }
                val expected = "sha256=" + mac.doFinal(r.body.toByteArray()).joinToString("") { "%02x".format(it) }
                assertEquals(expected, r.headers["x-svod-signature"])
            }
        } finally {
            java.nio.file.Files.deleteIfExists(secretFile)
        }
    }

    @Test
    fun `a 5xx is retried and a 4xx is not`() {
        Stub { n -> if (n < 3) 503 else 200 }.use { stub ->
            withDispatcher(listOf(hook(stub.url))) { bus ->
                bus.publish(EventTypes.COMMIT_CREATED) { }
                waitFor(stub, 3)
                delay(200)
            }
            assertEquals(3, stub.received.size)
        }
        Stub { 400 }.use { stub ->
            withDispatcher(listOf(hook(stub.url))) { bus ->
                bus.publish(EventTypes.COMMIT_CREATED) { }
                waitFor(stub, 1)
                delay(400)
            }
            assertEquals(1, stub.received.size)
        }
    }

    @Test
    fun `slack text escapes mentions and agent falls back to the author`() {
        val d = WebhookDispatcher(CoroutineScope(Dispatchers.Default), EventBus(), emptyList(), RemoteGuard.OFF)
        val e = SvodEvent(
            EventTypes.COMMIT_CREATED, 1L,
            kotlinx.serialization.json.buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive("notes/<!channel>&.md"))
                put("author", kotlinx.serialization.json.JsonPrimitive("Jane Doe"))
            },
        )
        val text = Json.parseToJsonElement(d.body(hook("http://x", format = "slack"), e)).jsonObject["text"]!!.jsonPrimitive.content
        assertTrue("<!channel>" !in text && "&lt;!channel&gt;&amp;" in text, text)
        assertTrue(text.endsWith(" by Jane Doe"), text)
        assertEquals("Jane Doe", Json.parseToJsonElement(d.body(hook("http://x"), e)).jsonObject["agent"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an unreachable receiver never throws and the slack format sends text`() {
        withDispatcher(listOf(hook("http://127.0.0.1:1/x"))) { bus ->
            bus.publish(EventTypes.COMMIT_CREATED) { }
            delay(300)
        }
        Stub().use { stub ->
            withDispatcher(listOf(hook(stub.url, format = "slack"))) { bus ->
                bus.publish(EventTypes.COMMIT_CREATED) { }
                waitFor(stub, 1)
            }
            val o = Json.parseToJsonElement(stub.received.single().body).jsonObject
            assertTrue(o["text"]!!.jsonPrimitive.content.contains("commit.created"))
        }
    }
}
