package dev.svod.engine.mcp

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * MCP refuses a browser page from another origin (DNS rebinding, cross-origin) with 403, before
 * authentication. Requests go over a raw socket because `Host` must be set freely.
 */
class McpOriginGuardTest {

    private val meta =
        """"_meta":{"${McpProtocol.META_PROTOCOL_VERSION}":"${McpProtocol.V2026_07_28}",""" +
            """"${McpProtocol.META_CLIENT_INFO}":{"name":"origin-test","version":"1.0.0"},""" +
            """"${McpProtocol.META_CLIENT_CAPABILITIES}":{}}"""

    private val toolsList = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{$meta}}"""

    private val initialize =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",""" +
            """"capabilities":{},"clientInfo":{"name":"origin-test","version":"1.0.0"}}}"""

    private class Mcp(val port: Int) {
        val loopback = "127.0.0.1:$port"

        fun status(
            origin: String?,
            host: String = loopback,
            method: String = "POST",
            body: String? = null,
            token: String? = WRITE_AGENT.token,
        ): Int = java.net.Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 10_000
            val bytes = body?.toByteArray()
            val lines = mutableListOf("$method /mcp HTTP/1.1", "Host: $host")
            if (token != null) lines += "Authorization: Bearer $token"
            if (origin != null) lines += "Origin: $origin"
            lines += "Accept: application/json, text/event-stream"
            if (bytes != null) {
                lines += "Content-Type: application/json"
                lines += "Content-Length: ${bytes.size}"
            }
            lines += "Connection: close"
            val out = sock.getOutputStream()
            out.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())
            if (bytes != null) out.write(bytes)
            out.flush()
            val status = sock.getInputStream().bufferedReader().readLine() ?: ""
            status.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        }
    }

    private fun withServer(publicMcpUrl: String? = null, block: Mcp.() -> Unit) {
        McpFixture().use { fx ->
            val server = SvodMcpServer({ _ -> fx.tools }, "default", fx.registry, publicMcpUrl = publicMcpUrl).start(0)
            try {
                Mcp(server.port).block()
            } finally { server.stop() }
        }
    }

    @Test
    fun `a foreign Origin is refused even with a valid token`(): Unit = withServer {
        listOf("https://evil.example", "null", "http://127.0.0.1:9999", "http://127.0.0.2:$port").forEach {
            assertEquals(403, status(origin = it, body = toolsList), "Origin $it")
        }
        val rebound = "evil.example:$port"
        assertEquals(403, status(origin = "http://$rebound", host = rebound, body = toolsList), "a rebound page")
    }

    @Test
    fun `both wire formats and every method are guarded, before authentication`(): Unit = withServer {
        val evil = "https://evil.example"
        assertEquals(403, status(origin = evil, body = initialize), "legacy initialize")
        assertEquals(403, status(origin = evil, method = "GET"), "GET")
        assertEquals(403, status(origin = evil, method = "DELETE"), "DELETE")
        assertEquals(403, status(origin = evil, body = toolsList, token = null), "403, not 401, without a token")
    }

    @Test
    fun `native clients, the engine's own origin and a proxy's Host are still served`(): Unit = withServer {
        assertEquals(200, status(origin = null, body = toolsList), "no Origin")
        assertEquals(200, status(origin = "http://$loopback", body = toolsList))
        assertEquals(200, status(origin = "http://localhost:$port", host = "localhost:$port", body = toolsList))
        assertEquals(200, status(origin = null, host = "svod.example.com", body = toolsList), "behind a proxy")
        assertEquals(200, status(origin = null, body = initialize), "legacy initialize")
        assertEquals(401, status(origin = null, host = "evil.example", body = toolsList, token = null))
    }

    @Test
    fun `the origin of publicMcpUrl is accepted, compared by scheme, host and port`(): Unit =
        withServer(publicMcpUrl = "https://svod.example.com/t/acme/mcp") {
            val host = "svod.example.com"
            listOf("https://svod.example.com", "https://svod.example.com:443", "HTTPS://SVOD.example.com").forEach {
                assertEquals(200, status(origin = it, host = host, body = toolsList), "Origin $it")
            }
            listOf(
                "http://svod.example.com",
                "https://svod.example.com:8443",
                "https://svod.example.com.evil.example",
                "null",
            ).forEach {
                assertEquals(403, status(origin = it, host = host, body = toolsList), "Origin $it")
            }
        }

    @Test
    fun `an unparseable publicMcpUrl accepts no foreign Origin`(): Unit = withServer(publicMcpUrl = "not a url") {
        assertEquals(403, status(origin = "https://svod.example.com", body = toolsList))
        assertEquals(200, status(origin = null, body = toolsList))
    }
}
