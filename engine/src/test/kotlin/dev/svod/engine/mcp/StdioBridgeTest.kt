package dev.svod.engine.mcp

import kotlinx.coroutines.runBlocking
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
import java.net.ServerSocket
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `svod-engine stdio`: newline-delimited JSON-RPC on stdin/stdout bridged to the engine's streamable-HTTP /mcp. */
class StdioBridgeTest {

    private val init = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
        """"capabilities":{},"clientInfo":{"name":"stdio-test","version":"1.0.0"}}}"""
    private val initialized = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

    private class Run(val bridge: StdioBridge, val out: StringWriter, val err: ByteArrayOutputStream)

    private fun bridge(url: String, token: String, timeout: Duration = Duration.ofSeconds(30), vararg lines: String): Run {
        val out = StringWriter()
        val err = ByteArrayOutputStream()
        val input = BufferedReader(StringReader(lines.joinToString("\n", postfix = "\n")))
        val b = StdioBridge(url, token, input, out, PrintStream(err, true), timeout)
        return Run(b, out, err)
    }

    private fun Run.responses(): List<JsonObject> =
        out.toString().lines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun `initialize, tools list and a write go through the bridge, notifications get no answer`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val run = bridge(
                    "http://127.0.0.1:${server.port}/mcp", "write-token", Duration.ofSeconds(30),
                    init,
                    initialized,
                    """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                    "",
                    """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"write",""" +
                        """"arguments":{"path":"bridge/a.md","content":"# A\nvia stdio"}}}""",
                )
                run.bridge.run()
                val rs = run.responses()
                assertEquals(listOf(1, 2, 3), rs.map { it["id"]!!.jsonPrimitive.int }, run.out.toString())
                assertNotNull(run.bridge.sessionId, "the session id from initialize is kept")
                assertTrue("serverInfo" in rs[0]["result"]!!.jsonObject, rs[0].toString())
                val names = rs[1]["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
                assertTrue("write" in names, names.toString())
                val text = rs[2]["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                assertTrue("\"status\":\"ok\"" in text, text)
                assertEquals("Scribe", fx.engine.history("bridge/a.md").first().authorName)
            } finally {
                server.stop()
            }
        }
        Unit
    }

    @Test
    fun `a lost session is re-initialized once and the request retried`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val run = bridge(
                    "http://127.0.0.1:${server.port}/mcp", "write-token", Duration.ofSeconds(30),
                    """{"jsonrpc":"2.0","id":7,"method":"tools/list"}""",
                )
                run.bridge.sessionId = "stale-session-from-before-a-restart"
                run.bridge.run()
                val r = run.responses().single()
                assertEquals(7, r["id"]!!.jsonPrimitive.int)
                assertTrue("result" in r, r.toString())
                assertTrue(r["result"]!!.jsonObject["tools"]!!.jsonArray.isNotEmpty(), r.toString())
                assertNotNull(run.bridge.sessionId)
                assertNotEquals("stale-session-from-before-a-restart", run.bridge.sessionId)
            } finally {
                server.stop()
            }
        }
        Unit
    }

    @Test
    fun `an unreachable engine gives a JSON-RPC error instead of hanging`() {
        val port = ServerSocket(0).use { it.localPort }
        val run = bridge(
            "http://127.0.0.1:$port/mcp", "write-token", Duration.ofSeconds(5),
            "this is not json",
            initialized,
            """{"jsonrpc":"2.0","id":"a-1","method":"tools/list"}""",
        )
        run.bridge.run()
        val r = run.responses().single()
        assertEquals("a-1", r["id"]!!.jsonPrimitive.content)
        val error = r["error"]!!.jsonObject
        assertEquals(-32001, error["code"]!!.jsonPrimitive.int)
        assertTrue(error["message"]!!.jsonPrimitive.content.startsWith("svod-bridge: "), error.toString())
        assertTrue(run.err.toString().isNotBlank(), "diagnostics go to stderr")
    }

    @Test
    fun `a rejected token gives a JSON-RPC error`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val run = bridge("http://127.0.0.1:${server.port}/mcp", "bogus-token", Duration.ofSeconds(30), init)
                run.bridge.run()
                val r = run.responses().single()
                assertEquals(1, r["id"]!!.jsonPrimitive.int)
                assertEquals(-32001, r["error"]!!.jsonObject["code"]!!.jsonPrimitive.int, r.toString())
            } finally {
                server.stop()
            }
        }
        Unit
    }
}
