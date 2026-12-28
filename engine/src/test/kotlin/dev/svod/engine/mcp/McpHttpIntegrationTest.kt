package dev.svod.engine.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Proves the MCP tools work over the real streamable-HTTP wire with bearer auth + identity. */
class McpHttpIntegrationTest {

    private suspend fun connect(port: Int, token: String): Client {
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        val client = Client(Implementation(name = "svod-test-client", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        return client
    }

    private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolResult.text(): String =
        (content.firstOrNull { it is TextContent } as TextContent).text!!

    @Test
    fun `tools work over HTTP with bearer auth and identity flows to git`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val port = server.port

                // --- write agent ---
                val scribe = connect(port, "write-token")
                try {
                    val advertised = scribe.listTools().tools
                    assertEquals(24, advertised.size, "all 24 tools advertised")
                    assertTrue(advertised.any { it.name == "restore" }, "restore is advertised")
                    assertTrue(advertised.any { it.name == "blame" }, "blame is advertised")
                    assertTrue(advertised.any { it.name == "extract_memories" }, "extract_memories is advertised")

                    val w = scribe.callTool("write", mapOf("path" to "http/a.md", "content" to "# A\nwritten via mcp"))
                    val wJson = Json.parseToJsonElement(w.text()).jsonObject
                    assertEquals("ok", wJson["status"]!!.jsonPrimitive.content)

                    // the commit is authored by the authenticated agent
                    assertEquals("Scribe", fx.engine.history("http/a.md").first().authorName)

                    fx.index.waitIdle() // let the off-path indexer catch up before asserting search
                    val s = scribe.callTool("search", mapOf("query" to "mcp", "mode" to "keyword"))
                    assertTrue(s.text().contains("http/a.md"), "search over HTTP returns the note")
                } finally { scribe.close() }

                // --- read-only agent is not offered write, and calling it looks like an unknown tool ---
                val reader = connect(port, "read-token")
                try {
                    val names = reader.listTools().tools.map { it.name }
                    assertTrue("write" !in names, "read-only agent must not see write: $names")
                    assertTrue("read" in names)
                    assertEquals(reader.outcome("no_such_tool"), reader.outcome("write"), "hidden write fails like an unknown tool")
                    // and it can still read
                    val r = reader.callTool("read", mapOf("path" to "http/a.md"))
                    assertTrue(r.text().contains("written via mcp"))
                } finally { reader.close() }

                // audit trail captured the HTTP-driven actions
                assertTrue(fx.audit.entries().any { it.agentId == "scribe" && it.tool == "write" && it.outcome == "ok" })
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun `explicit null expectedRevision creates a new file, not a conflict`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val c = connect(server.port, "write-token")
                try {
                    val r = c.callTool("write", mapOf("path" to "n/fresh.md", "content" to "# Fresh", "expectedRevision" to null))
                    assertTrue(r.text().contains("\"status\":\"ok\""), "JSON null must mean create, got: ${r.text()}")
                } finally { c.close() }
            } finally { server.stop() }
        }
    }

    @Test
    fun `an unknown bearer token is rejected`() = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                var rejected = false
                try {
                    val c = connect(server.port, "bogus-token")
                    c.listTools()
                    c.close()
                } catch (_: Throwable) {
                    rejected = true
                }
                assertTrue(rejected, "connecting with an unknown token must fail")
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun `an emoji on the edge of a cut text does not fail a tool call`() = runBlocking {
        McpFixture().use { fx ->
            // Repeated runs, and one letter more or less in front: some cut of each tool falls inside an emoji.
            fx.engine.write("AGENTS.md", "x" + "😀".repeat(4000), null, dev.svod.engine.core.Author("ui", "ui@svod.local"))
            for (pad in listOf("", "x")) {
                val emoji = ("😀".repeat(400) + " ").repeat(4)
                fx.engine.write("e/hit$pad.md", "${pad}needle $emoji", null, dev.svod.engine.core.Author("ui", "ui@svod.local"))
                fx.engine.write("e/mid$pad.md", "$pad$emoji${pad}z haystack $emoji", null, dev.svod.engine.core.Author("ui", "ui@svod.local"))
            }
            fx.index.waitIdle()
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val c = connect(server.port, "write-token")
                try {
                    val failed = mutableListOf<String>()
                    for ((tool, args) in listOf(
                        "tree" to emptyMap(),
                        "search" to mapOf("query" to "needle", "mode" to "keyword"),
                        "search" to mapOf("query" to "haystack", "mode" to "keyword"),
                        "grep" to mapOf("pattern" to "needle"),
                        "grep" to mapOf("pattern" to "haystack"),
                    )) {
                        val text = runCatching { c.callTool(tool, args).text() }.getOrElse { failed += "$tool $args: ${it.message}"; continue }
                        assertTrue("😀" in text, "$tool $args: ${text.take(300)}")
                        if ('?' in text || '\uFFFD' in text) failed += "$tool $args"
                    }
                    // Errors repeat the start of a wrong argument.
                    val long = "x" + "😀".repeat(200)
                    for ((tool, args) in listOf(
                        "context_pack" to mapOf("query" to "needle", "file" to "$long/.."),
                        "context_pack" to mapOf("query" to "needle", "folder" to "../$long"),
                        "context_pack" to mapOf("query" to "needle", "folder" to ".../$long/.."),
                        "extract_memories" to mapOf("transcript" to "x", "format" to long),
                        "remember" to mapOf("content" to "x", "outcome" to long),
                        "remember" to mapOf("content" to "x", "outcome" to "failed", "type" to long),
                        "remember" to mapOf("content" to "x", "outcome" to "failed", "files" to listOf("$long/..")),
                    )) runCatching { c.callTool(tool, args).text() }.fold(
                        { if ("😀" !in it || '\uFFFD' in it) failed += "$tool $args: $it" },
                        { failed += "$tool $args: ${it.message}" },
                    )
                    assertEquals(emptyList(), failed, "calls with half an emoji")
                } finally { c.close() }
            } finally { server.stop() }
        }
    }
}

/** How a call to [tool] fails, with the tool name blanked so two names can be compared. */
internal suspend fun Client.outcome(tool: String): String = runCatching { callTool(tool, emptyMap<String, Any?>()) }.fold(
    { "result isError=${it.isError} ${(it.content.firstOrNull() as? TextContent)?.text?.replace(tool, "<tool>")}" },
    { "error ${it::class.simpleName} ${it.message?.replace(tool, "<tool>")}" },
)
