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
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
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

/** MCP prompts `recall` and `save`, on both wire formats, filtered by the tools an agent is offered. */
class McpPromptsTest {

    private val reviewed = AgentRegistry.AgentSpec(
        "reviewed-token", "reviewed", AgentRole.WRITE, name = "Reviewed", email = "reviewed@agents.test", requireReview = true,
    )
    private val unreviewed = AgentRegistry.AgentSpec(
        "unreviewed-token", "unreviewed", AgentRole.WRITE, name = "Unreviewed", email = "unreviewed@agents.test", requireReview = false,
    )
    private val noFeed = AgentRegistry.AgentSpec(
        "nofeed-token", "nofeed", AgentRole.WRITE, name = "NoFeed", email = "nofeed@agents.test",
        tools = listOf("search", "context_pack", "remember"),
    )
    private val feedOnly = AgentRegistry.AgentSpec(
        "feedonly-token", "feedonly", AgentRole.WRITE, name = "FeedOnly", email = "feedonly@agents.test",
        tools = listOf("recent_changes", "context_pack"),
    )
    private val allAgents = listOf(WRITE_AGENT, READ_AGENT, reviewed, unreviewed, noFeed, feedOnly)

    private val meta = """"_meta":{"${McpProtocol.META_PROTOCOL_VERSION}":"${McpProtocol.V2026_07_28}",""" +
        """"${McpProtocol.META_CLIENT_INFO}":{"name":"prompts-test","version":"1.0.0"},""" +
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

    private suspend fun HttpClient.promptNames(port: Int, token: String): List<String> =
        rpc(port, token, "prompts/list")["result"]!!.jsonObject["prompts"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private suspend fun HttpClient.promptText(port: Int, token: String, name: String, args: String = "{}"): String {
        val result = rpc(port, token, "prompts/get", """"name":"$name","arguments":$args""")["result"]!!.jsonObject
        val messages = result["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        val m = messages.first().jsonObject
        assertEquals("user", m["role"]!!.jsonPrimitive.content)
        val content = m["content"]!!.jsonObject
        assertEquals("text", content["type"]!!.jsonPrimitive.content)
        return content["text"]!!.jsonPrimitive.content
    }

    /** The JSON-RPC error of a prompts/get, with the prompt name replaced by a placeholder. */
    private suspend fun HttpClient.getError(port: Int, token: String, name: String): String {
        val error = rpc(port, token, "prompts/get", """"name":"$name"""")["error"]
        assertNotNull(error, "prompts/get $name must fail")
        return "${error.jsonObject["code"]!!.jsonPrimitive.int} ${error.jsonObject["message"]!!.jsonPrimitive.content.replace(name, "<prompt>")}"
    }

    private fun <T> withServer(block: suspend (port: Int, http: HttpClient) -> T): T = runBlocking {
        McpFixture(agents = allAgents).use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                HttpClient(ClientCIO).use { http -> block(server.port, http) }
            } finally { server.stop() }
        }
    }

    private suspend fun connect(port: Int, token: String): Client {
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        val client = Client(Implementation(name = "prompts-test", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        return client
    }

    @Test
    fun `server discover advertises the prompts capability`() = withServer { port, http ->
        val caps = http.rpc(port, WRITE_AGENT.token, "server/discover")["result"]!!.jsonObject["capabilities"]!!.jsonObject
        assertTrue(caps.containsKey("tools"))
        assertEquals(false, caps["prompts"]!!.jsonObject["listChanged"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `prompts list offers recall and save with optional since and topic`() = withServer { port, http ->
        val result = http.rpc(port, WRITE_AGENT.token, "prompts/list")["result"]!!.jsonObject
        // the list differs per agent (role, allowlist), so a cached copy must never be shared across tokens
        assertEquals(McpProtocol.TOOLS_CACHE_SCOPE, result["cacheScope"]!!.jsonPrimitive.content)
        val prompts = result["prompts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("recall", "save"), prompts.map { it["name"]!!.jsonPrimitive.content })
        prompts.forEach { p ->
            assertTrue(p["description"]!!.jsonPrimitive.content.isNotBlank())
            val args = p["arguments"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("since", "topic"), args.map { it["name"]!!.jsonPrimitive.content })
            args.forEach { assertFalse(it["required"]!!.jsonPrimitive.boolean) }
        }
    }

    @Test
    fun `recall text names the feed, the rule book and the topic`() = withServer { port, http ->
        val text = http.promptText(port, WRITE_AGENT.token, "recall", """{"since":"abc1234","topic":"deploy"}""")
        assertTrue("recent_changes" in text, text)
        assertTrue("abc1234" in text, text)
        assertTrue("enumerate=true" in text && "type=policy" in text && "type=preference" in text, text)
        assertTrue("deploy" in text, text)

        val bare = http.promptText(port, WRITE_AGENT.token, "recall")
        assertFalse("null" in bare, bare)
        assertFalse("query=" in bare, "no topic, no topic step: $bare")
        assertTrue("recent_changes" in bare, bare)
    }

    @Test
    fun `recall text tells the agent to act on review decisions`() = withServer { port, http ->
        for (args in listOf("{}", """{"since":"abc1234"}""")) {
            val text = http.promptText(port, WRITE_AGENT.token, "recall", args)
            assertTrue("decision" in text && "reason" in text && "yourProposal" in text, text)
            assertTrue("do not propose the same thing again unchanged" in text, text)
            assertTrue("only the newest counts" in text && "unless a later change retired it" in text, text)
        }
    }

    @Test
    fun `argument values are cleaned and capped`() = withServer { port, http ->
        val long = "x".repeat(500)
        val text = http.promptText(port, WRITE_AGENT.token, "recall", """{"since":"  abc\nde  ","topic":"$long"}""")
        assertTrue("\"abc de\"" in text, text)
        assertTrue("x".repeat(200) in text && "x".repeat(201) !in text, text)

        // tabs and Unicode line separators collapse too; a quote stays inside the quoted value
        val quoted = http.promptText(port, WRITE_AGENT.token, "recall", """{"since":"a\tb c","topic":"say \"hi\""}""")
        assertTrue("since=\"a b c\"" in quoted, quoted)
        assertTrue("query=\"say \\\"hi\\\"\"" in quoted, quoted)

        // the cap never leaves half of a surrogate pair behind
        val emoji = http.promptText(port, WRITE_AGENT.token, "recall", """{"topic":"${"x".repeat(199)}😀"}""")
        assertFalse(emoji.any { it.isSurrogate() }, emoji)
        assertTrue("x".repeat(199) + "\"" in emoji, emoji)
    }

    @Test
    fun `save text follows the agent's review setting`() = withServer { port, http ->
        val reviewedText = http.promptText(port, reviewed.token, "save", """{"topic":"billing"}""")
        assertTrue("remember" in reviewedText, reviewedText)
        assertTrue("provisional" in reviewedText, reviewedText)
        assertTrue("Do not pass status='active'" in reviewedText, reviewedText)
        assertTrue("billing" in reviewedText, reviewedText)

        val unreviewedText = http.promptText(port, unreviewed.token, "save", """{"topic":"billing"}""")
        assertTrue("remember" in unreviewedText, unreviewedText)
        assertTrue("stored 'active'" in unreviewedText, unreviewedText)
        assertFalse("Do not pass status='active'" in unreviewedText, unreviewedText)
        assertTrue("billing" in unreviewedText, unreviewedText)
    }

    @Test
    fun `a read-only agent is offered recall only and save fails like an unknown prompt`() = withServer { port, http ->
        assertEquals(listOf("recall"), http.promptNames(port, READ_AGENT.token))
        val unknown = http.getError(port, READ_AGENT.token, "no_such_prompt")
        assertEquals(unknown, http.getError(port, READ_AGENT.token, "save"))
        assertTrue(unknown.startsWith("-32602 "), unknown)
    }

    @Test
    fun `the tools allowlist hides prompts that name a tool it leaves out`() = withServer { port, http ->
        assertEquals(listOf("save"), http.promptNames(port, noFeed.token))
        assertEquals(http.getError(port, noFeed.token, "no_such_prompt"), http.getError(port, noFeed.token, "recall"))
        assertEquals(listOf("recall"), http.promptNames(port, feedOnly.token))
        assertEquals(http.getError(port, feedOnly.token, "no_such_prompt"), http.getError(port, feedOnly.token, "save"))
    }

    @Test
    fun `prompts get without a name is invalid params`() = withServer { port, http ->
        val error = http.rpc(port, WRITE_AGENT.token, "prompts/get", """"arguments":{}""")["error"]!!.jsonObject
        assertEquals(-32602, error["code"]!!.jsonPrimitive.int)
        assertEquals("Invalid params: no prompt name", error["message"]!!.jsonPrimitive.content)
    }

    private suspend fun Client.getOutcome(name: String): String = runCatching {
        getPrompt(GetPromptRequest(GetPromptRequestParams(name = name, arguments = emptyMap())))
    }.fold(
        { "result ${it.messages.size}" },
        { "error ${it::class.simpleName} ${it.message?.replace(name, "<prompt>")}" },
    )

    @Test
    fun `the session path serves the same prompts`() = withServer { port, http ->
        val c = connect(port, WRITE_AGENT.token)
        try {
            assertNotNull(c.serverCapabilities?.prompts, "session capabilities include prompts")
            assertEquals(listOf("recall", "save"), c.listPrompts().prompts.map { it.name })
            val result = c.getPrompt(GetPromptRequest(GetPromptRequestParams(name = "recall", arguments = mapOf("since" to "abc1234"))))
            val text = (result.messages.single().content as TextContent).text
            assertEquals(http.promptText(port, WRITE_AGENT.token, "recall", """{"since":"abc1234"}"""), text)
        } finally { c.close() }

        val r = connect(port, READ_AGENT.token)
        try {
            assertEquals(listOf("recall"), r.listPrompts().prompts.map { it.name })
            assertEquals(r.getOutcome("no_such_prompt"), r.getOutcome("save"), "hidden save fails like an unknown prompt")
            assertTrue(r.getOutcome("save").startsWith("error"))
        } finally { r.close() }
    }
}
