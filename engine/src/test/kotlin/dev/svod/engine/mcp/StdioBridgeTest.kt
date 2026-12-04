package dev.svod.engine.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringReader
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `svod-engine stdio`: JSON-RPC lines in, one answer line per request out, against a real MCP server. */
class StdioBridgeTest {

    private val initialize =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"${McpProtocol.V2025_11_25}",""" +
            """"capabilities":{},"clientInfo":{"name":"stdio-test","version":"1.0"}}}"""
    private val initialized = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
    private val toolsList = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
    private val writeCall =
        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"write",""" +
            """"arguments":{"path":"bridge/a.md","content":"# A\nwritten through the stdio bridge"}}}"""

    private class Run(val bridge: StdioBridge, val lines: List<JsonObject>, val err: String)

    private fun bridge(url: String, token: String, input: List<String>, timeout: Duration = Duration.ofSeconds(30)): Pair<StdioBridge, () -> Run> {
        val out = StringWriter()
        val errBytes = ByteArrayOutputStream()
        val b = StdioBridge(url, token, BufferedReader(StringReader(input.joinToString("\n") + "\n")), out, PrintStream(errBytes, true), timeout)
        return b to {
            b.run()
            val lines = out.toString().lines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
            Run(b, lines, errBytes.toString())
        }
    }

    private fun JsonObject.id(): Int = this["id"]!!.jsonPrimitive.int

    private fun assertBridgeError(line: JsonObject, id: Int) {
        assertEquals(id, line.id(), line.toString())
        val error = assertNotNull(line["error"]?.jsonObject, line.toString())
        assertEquals(-32001, error["code"]!!.jsonPrimitive.int, line.toString())
        assertTrue(error["message"]!!.jsonPrimitive.content.startsWith("svod-bridge: "), line.toString())
    }

    @Test
    fun `initialize, tools list and a write go through the bridge as one line each`() {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val (_, start) = bridge("http://127.0.0.1:${server.port}/mcp", "write-token", listOf(initialize, initialized, "", toolsList, writeCall))
                val run = start()
                assertEquals(listOf(1, 2, 3), run.lines.map { it.id() }, run.lines.toString())
                assertNotNull(run.lines[0]["result"]?.jsonObject?.get("serverInfo"), run.lines[0].toString())
                val tools = run.lines[1]["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
                assertTrue("write" in tools && "search" in tools, tools.toString())
                val text = run.lines[2]["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                assertEquals("ok", Json.parseToJsonElement(text).jsonObject["status"]!!.jsonPrimitive.content, text)
                assertEquals("Scribe", kotlinx.coroutines.runBlocking { fx.engine.history("bridge/a.md") }.first().authorName)
                assertNotNull(run.bridge.sessionId, "the bridge keeps the engine's session id")
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun `a session the engine does not know is re-initialized once and the call retried`() {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val (b, start) = bridge("http://127.0.0.1:${server.port}/mcp", "write-token", listOf(toolsList))
                b.sessionId = "made-up-session-id"
                val run = start()
                val line = run.lines.single()
                assertEquals(2, line.id(), line.toString())
                assertNotNull(line["result"]?.jsonObject?.get("tools"), line.toString())
                assertNotEquals("made-up-session-id", run.bridge.sessionId)
                assertNotNull(run.bridge.sessionId)
                assertTrue("re-initializ" in run.err, run.err)
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun `a bad token becomes a JSON-RPC error, not silence`() {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val (_, start) = bridge("http://127.0.0.1:${server.port}/mcp", "no-such-token", listOf(initialize, toolsList))
                val run = start()
                assertEquals(2, run.lines.size, run.lines.toString())
                assertBridgeError(run.lines[0], 1)
                assertBridgeError(run.lines[1], 2)
                assertTrue("401" in run.lines[1]["error"]!!.jsonObject["message"]!!.jsonPrimitive.content, run.lines[1].toString())
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun `an engine that is not running gives an error per request and bad input is dropped`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val (_, start) = bridge("http://127.0.0.1:$port/mcp", "write-token", listOf("not json", initialized, toolsList))
        val run = start()
        assertBridgeError(run.lines.single(), 2)
        assertTrue("unparseable input dropped" in run.err, run.err)
    }

    @Test
    fun `an engine that never answers times out with an error`() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { silent ->
            val accepted = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
            val acceptor = Thread {
                runCatching { while (true) accepted += silent.accept() }
            }.apply { isDaemon = true; start() }
            try {
                val started = System.nanoTime()
                val (_, start) = bridge("http://127.0.0.1:${silent.localPort}/mcp", "write-token", listOf(toolsList), Duration.ofMillis(500))
                val run = start()
                assertBridgeError(run.lines.single(), 2)
                assertTrue("timed out" in run.lines.single()["error"]!!.jsonObject["message"]!!.jsonPrimitive.content, run.lines.toString())
                assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(20), "the bridge must not hang")
            } finally {
                silent.close()
                acceptor.join(1000)
                accepted.forEach { runCatching { it.close() } }
            }
        }
    }
}
