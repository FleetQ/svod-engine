package dev.svod.engine.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** MCP resources `svod://rules` and `svod://note/{path}`, on both wire formats, with recall's visibility. */
class McpResourcesTest {

    private val searchOnly = AgentRegistry.AgentSpec(
        "searchonly-token", "searchonly", AgentRole.WRITE, name = "SearchOnly", email = "searchonly@agents.test",
        tools = listOf("search"),
    )
    private val readerGrant = AgentRegistry.AgentSpec(
        "readergrant-token", "readergrant", AgentRole.READ_ONLY, name = "ReaderGrant", email = "readergrant@agents.test",
        vaults = listOf("default"), grantRoles = mapOf("default" to GrantRole.READER),
    )
    private val ghostGrant = AgentRegistry.AgentSpec(
        "ghost-token", "ghost", AgentRole.WRITE, name = "Ghost", email = "ghost@agents.test",
        vaults = listOf("ghost"), grantRoles = mapOf("ghost" to GrantRole.READER),
    )
    private val allAgents = listOf(WRITE_AGENT, READ_AGENT, searchOnly, readerGrant, ghostGrant)

    private val meta = """"_meta":{"${McpProtocol.META_PROTOCOL_VERSION}":"${McpProtocol.V2026_07_28}",""" +
        """"${McpProtocol.META_CLIENT_INFO}":{"name":"resources-test","version":"1.0.0"},""" +
        """"${McpProtocol.META_CLIENT_CAPABILITIES}":{}}"""

    private suspend fun HttpClient.rpc(port: Int, token: String, method: String, params: String = ""): JsonObject {
        val res = post("http://127.0.0.1:$port/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            val p = if (params.isEmpty()) meta else "$params,$meta"
            setBody("""{"jsonrpc":"2.0","id":1,"method":"$method","params":{$p}}""")
        }
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject
    }

    private suspend fun HttpClient.uris(port: Int, token: String): List<String> =
        rpc(port, token, "resources/list")["result"]!!.jsonObject["resources"]!!.jsonArray
            .map { it.jsonObject["uri"]!!.jsonPrimitive.content }

    private suspend fun HttpClient.readText(port: Int, token: String, uri: String): String {
        val res = rpc(port, token, "resources/read", """"uri":"$uri"""")
        val contents = res["result"]?.jsonObject?.get("contents")?.jsonArray
        assertNotNull(contents, "read $uri: $res")
        val c = contents.single().jsonObject
        assertEquals(uri, c["uri"]!!.jsonPrimitive.content)
        assertEquals("text/markdown", c["mimeType"]!!.jsonPrimitive.content)
        return c["text"]!!.jsonPrimitive.content
    }

    private suspend fun HttpClient.readError(port: Int, token: String, uri: String): Int {
        val res = rpc(port, token, "resources/read", """"uri":"$uri"""")
        val error = res["error"]
        assertNotNull(error, "read $uri must fail: $res")
        return error.jsonObject["code"]!!.jsonPrimitive.int
    }

    /** Returns Unit whatever [block] ends with: JUnit skips a test method that returns a value. */
    private fun withServer(
        toolsByVault: ((McpFixture) -> (String) -> SvodTools?)? = null,
        block: suspend (fx: McpFixture, port: Int, http: HttpClient) -> Unit,
    ): Unit = runBlocking {
        McpFixture(agents = allAgents).use { fx ->
            seed(fx)
            val mcp = if (toolsByVault == null) SvodMcpServer(fx.tools, fx.registry)
            else SvodMcpServer(toolsByVault(fx), "default", fx.registry)
            val server = mcp.start(0)
            try {
                HttpClient(ClientCIO).use { http -> block(fx, server.port, http) }
            } finally { server.stop() }
        }
    }

    private suspend fun seed(fx: McpFixture) {
        val a = fx.write.author
        fx.engine.write("notes/pub.md", "# Pub\nvisible text <private>LEAK_SPAN_XYZ</private> tail", null, a)
        fx.engine.write("notes/whole.md", "---\nprivate: true\n---\n# Whole\nLEAK_WHOLE_ABC", null, a)
        fx.engine.write("messy/sessions/s1.md", "# Session\nSESSION_TRANSCRIPT", null, a)
        fx.engine.write("memory/policy/p1.md", "---\ntype: policy\nstatus: active\n---\nPOLICY_DEPLOY_FRIDAY never deploy on Friday", null, a)
        fx.engine.write("memory/preference/pr1.md", "---\ntype: preference\nstatus: active\n---\nPREF_TABS use tabs", null, a)
        fx.engine.write("memory/fact/f1.md", "---\ntype: fact\nstatus: active\n---\nFACT_SKY the sky is blue", null, a)
        fx.engine.write("memory/policy/prov.md", "---\ntype: policy\nstatus: provisional\n---\nPROV_POLICY pending", null, a)
        fx.engine.write("memory/policy/rev.md", "---\ntype: policy\nstatus: revoked\n---\nREVOKED_POLICY old", null, a)
        fx.index.waitIdle()
    }

    @Test
    fun `server discover advertises resources`() = withServer { _, port, http ->
        val caps = http.rpc(port, WRITE_AGENT.token, "server/discover")["result"]!!.jsonObject["capabilities"]!!.jsonObject
        val res = caps["resources"]!!.jsonObject
        assertEquals(false, res["subscribe"]!!.jsonPrimitive.boolean)
        assertEquals(false, res["listChanged"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `resources list offers the rule book and visible notes as markdown`() = withServer { _, port, http ->
        val result = http.rpc(port, WRITE_AGENT.token, "resources/list")["result"]!!.jsonObject
        val resources = result["resources"]!!.jsonArray.map { it.jsonObject }
        val uris = resources.map { it["uri"]!!.jsonPrimitive.content }
        assertEquals("svod://rules", uris.first())
        assertTrue("svod://note/notes/pub.md" in uris, uris.toString())
        assertTrue("svod://note/memory/policy/p1.md" in uris, uris.toString())
        resources.forEach { assertEquals("text/markdown", it["mimeType"]!!.jsonPrimitive.content) }
        assertFalse(result.containsKey("nextCursor"))
    }

    @Test
    fun `read strips private spans and the rule book holds policies and preferences only`() = withServer { _, port, http ->
        val note = http.readText(port, WRITE_AGENT.token, "svod://note/notes/pub.md")
        assertTrue("visible text" in note && "tail" in note, note)
        assertFalse("LEAK_SPAN_XYZ" in note, note)
        assertFalse("<private>" in note, note)

        val rules = http.readText(port, WRITE_AGENT.token, "svod://rules")
        assertTrue("POLICY_DEPLOY_FRIDAY" in rules, rules)
        assertTrue("PREF_TABS" in rules, rules)
        assertTrue("## memory/policy/p1.md" in rules, rules)
        assertFalse("FACT_SKY" in rules, rules)
        assertFalse("PROV_POLICY" in rules, rules)
        assertFalse("REVOKED_POLICY" in rules, rules)
    }

    @Test
    fun `sessions, private notes and hidden memories are neither listed nor readable`() = withServer { _, port, http ->
        val uris = http.uris(port, WRITE_AGENT.token)
        val hidden = listOf("messy/sessions/s1.md", "notes/whole.md", "memory/policy/prov.md", "memory/policy/rev.md")
        val missing = http.readError(port, WRITE_AGENT.token, "svod://note/notes/no-such-note.md")
        assertEquals(-32002, missing)
        hidden.forEach { p ->
            assertFalse("svod://note/$p" in uris, "$p listed: $uris")
            assertEquals(missing, http.readError(port, WRITE_AGENT.token, "svod://note/$p"), p)
        }
        // the `read` tool itself is unchanged and still returns the session note
        assertTrue(http.rpc(port, WRITE_AGENT.token, "tools/call", """"name":"read","arguments":{"path":"messy/sessions/s1.md"}""").toString().contains("SESSION_TRANSCRIPT"))
    }

    @Test
    fun `an agent without read gets nothing`() = withServer { _, port, http ->
        assertEquals(emptyList(), http.uris(port, searchOnly.token))
        assertEquals(-32002, http.readError(port, searchOnly.token, "svod://note/notes/pub.md"))
        assertEquals(-32002, http.readError(port, searchOnly.token, "svod://rules"))
    }

    @Test
    fun `a reader grant sees resources`() = withServer { _, port, http ->
        assertTrue("svod://note/notes/pub.md" in http.uris(port, readerGrant.token))
        assertTrue("POLICY_DEPLOY_FRIDAY" in http.readText(port, readerGrant.token, "svod://rules"))
        assertTrue("svod://note/notes/pub.md" in http.uris(port, READ_AGENT.token))
    }

    @Test
    fun `a grant whose main vault cannot be read is refused`() = withServer(
        toolsByVault = { fx -> { id: String -> if (id == "default") fx.tools else null } },
    ) { _, port, http ->
        assertEquals(emptyList(), http.uris(port, ghostGrant.token))
        assertEquals(-32002, http.readError(port, ghostGrant.token, "svod://note/notes/pub.md"))
        assertTrue("svod://note/notes/pub.md" in http.uris(port, WRITE_AGENT.token))
    }

    @Test
    fun `cursor paging carries on without duplicates and a bad cursor is invalid params`() = withServer { fx, port, http ->
        val access = assertNotNull(ResourceAccess.of(fx.write, "default", fx.tools))
        val seen = ArrayList<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = access.list(cursor, pageSize = 2)
            seen += page["resources"]!!.jsonArray.map { it.jsonObject["uri"]!!.jsonPrimitive.content }
            cursor = page["nextCursor"]?.jsonPrimitive?.content
            pages++
        } while (cursor != null && pages < 50)
        assertTrue(pages > 1, "expected several pages, got $pages")
        assertEquals(seen.distinct(), seen)
        assertEquals(http.uris(port, WRITE_AGENT.token), seen)

        val bad = http.rpc(port, WRITE_AGENT.token, "resources/list", """"cursor":"!!not-a-cursor!!"""")
        assertEquals(-32602, bad["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun `templates list the note template and bad uris fail`() = withServer { _, port, http ->
        val templates = http.rpc(port, WRITE_AGENT.token, "resources/templates/list")["result"]!!.jsonObject["resourceTemplates"]!!.jsonArray
        assertEquals("svod://note/{path}", templates.single().jsonObject["uriTemplate"]!!.jsonPrimitive.content)

        assertNotNull(http.rpc(port, WRITE_AGENT.token, "resources/read", """"uri":"file:///etc/passwd"""")["error"])
        assertNotNull(http.rpc(port, WRITE_AGENT.token, "resources/read", """"uri":"svod://note/../secret.md"""")["error"])
        assertNotNull(http.rpc(port, WRITE_AGENT.token, "resources/read", """"uri":"svod://note/notes/../notes/pub.md"""")["error"])
        assertNotNull(http.rpc(port, WRITE_AGENT.token, "resources/read", """"uri":"svod://note/"""")["error"])
    }

    @Test
    fun `the session path serves the same resources`() = withServer { _, port, _ ->
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer ${WRITE_AGENT.token}") }
        }
        val client = Client(Implementation(name = "resources-test", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        try {
            assertNotNull(client.serverCapabilities?.resources, "session capabilities include resources")
            val uris = client.listResources().resources.map { it.uri }
            assertTrue("svod://rules" in uris, uris.toString())
            assertTrue("svod://note/notes/pub.md" in uris, uris.toString())
            assertFalse("svod://note/messy/sessions/s1.md" in uris, uris.toString())
            val read = client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri = "svod://note/notes/pub.md")))
            val text = (read.contents.single() as TextResourceContents).text
            assertTrue("visible text" in text && "LEAK_SPAN_XYZ" !in text, text)
        } finally {
            client.close()
            http.close()
        }
    }
}
