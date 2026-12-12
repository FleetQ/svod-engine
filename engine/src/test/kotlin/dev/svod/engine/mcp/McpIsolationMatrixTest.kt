package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.SearchQuery
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The isolation matrix: an agent never reaches a vault it is not granted through any advertised tool,
 * prompt or resource, and `context_pack(graphExpand = true)` never pulls in a note recall would hide.
 *
 * NB: block bodies only, so JUnit collects these.
 */
class McpIsolationMatrixTest {

    private val personalToken = "PERSONAL_ONLY_7319"

    /** Required arguments for every advertised tool, each aimed at the ungranted personal vault. */
    private val calls: Map<String, Map<String, Any?>> = mapOf(
        "read" to mapOf("path" to "notes/secret.md"),
        "write" to mapOf("path" to "notes/new.md", "content" to "written from work"),
        "edit" to mapOf("path" to "notes/secret.md", "oldString" to personalToken, "newString" to "changed"),
        "delete" to mapOf("path" to "notes/secret.md"),
        "restore" to mapOf("trashPath" to ".trash/notes/secret.md"),
        "move" to mapOf("from" to "notes/secret.md", "to" to "notes/moved.md"),
        "promote" to mapOf("from" to "messy/draft.md", "to" to "notes/promoted.md"),
        "search" to mapOf("query" to personalToken),
        "context_pack" to mapOf("query" to personalToken),
        "remember" to mapOf("content" to "a fact for the wrong vault"),
        "extract_memories" to mapOf("transcript" to "user: hello\nassistant: hi"),
        "list" to emptyMap(),
        "tree" to emptyMap(),
        "grep" to mapOf("pattern" to personalToken),
        "history" to mapOf("path" to "notes/secret.md"),
        "recent_changes" to emptyMap(),
        "diff" to mapOf("path" to "notes/secret.md", "from" to "HEAD", "to" to "HEAD"),
        "get_revision" to mapOf("path" to "notes/secret.md", "revision" to "HEAD"),
        "blame" to mapOf("path" to "notes/secret.md"),
        "link" to mapOf("path" to "notes/secret.md"),
        "graph_query" to mapOf("path" to "notes/secret.md"),
        "graph_communities" to emptyMap(),
        "graph_community" to mapOf("id" to "0"),
        "graph_status" to emptyMap(),
    )

    private suspend fun connect(port: Int, token: String): Pair<Client, HttpClient> {
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        val client = Client(Implementation(name = "svod-isolation-test", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        return client to http
    }

    private fun CallToolResult.text(): String =
        content.filterIsInstance<TextContent>().joinToString("\n") { it.text.orEmpty() }

    private fun filesOf(dir: Path): Map<String, String> = Files.walk(dir).use { s ->
        s.filter { Files.isRegularFile(it) && !dir.relativize(it).toString().startsWith(".") }
            .toList().associate { dir.relativize(it).toString() to Files.readString(it) }
    }

    /** Two vaults behind one server; friday is granted only work. Returns Unit for JUnit. */
    private fun withTwoVaults(block: suspend (port: Int, workDir: Path, personalDir: Path) -> Unit): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val workDir = Files.createTempDirectory("iso-work-")
        val personalDir = Files.createTempDirectory("iso-personal-")
        val workEngine = SvodEngine.open(workDir, scope)
        val personalEngine = SvodEngine.open(personalDir, scope)
        val workIndex = IndexService(workDir, workDir.resolve(".svod/index"), NoneEmbedder).start()
        val personalIndex = IndexService(personalDir, personalDir.resolve(".svod/index"), NoneEmbedder).start()
        val workTools = SvodTools(workEngine, workIndex, AuditLog(workDir.resolve(".svod/audit/a.log")), RateLimiter.default())
        val personalTools = SvodTools(personalEngine, personalIndex, AuditLog(personalDir.resolve(".svod/audit/a.log")), RateLimiter.default())
        val toolsByVault = mapOf("work" to workTools, "personal" to personalTools)
        val registry = AgentRegistry(listOf(
            AgentRegistry.AgentSpec("work-token", "friday", AgentRole.WRITE, name = "Friday", vaults = listOf("work")),
        ))
        val author = registry.byAgentId("friday")!!.author
        workEngine.write("notes/work.md", "# Work\nwork-only text", null, author)
        workEngine.write("memory/policy/wp.md", "---\ntype: policy\nstatus: active\n---\nWORK_POLICY review before merge", null, author)
        personalEngine.write("notes/secret.md", "# Secret\n$personalToken body", null, author)
        personalEngine.write("notes/personal-only.md", "# Personal\n$personalToken only here", null, author)
        personalEngine.write("memory/policy/pp.md", "---\ntype: policy\nstatus: active\n---\n$personalToken policy", null, author)
        personalEngine.write("messy/draft.md", "# Draft\n$personalToken draft", null, author)
        workIndex.reconcileNow()
        personalIndex.reconcileNow()
        val server = SvodMcpServer({ vid -> toolsByVault[vid] }, "work", registry).start(0)
        try {
            block(server.port, workDir, personalDir)
        } finally {
            server.stop()
            workIndex.close(); personalIndex.close(); workEngine.close(); personalEngine.close()
            scope.cancel()
        }
    }

    @Test
    fun `every advertised tool refuses a vault the agent is not granted`() = withTwoVaults { port, _, personalDir ->
        val before = filesOf(personalDir)
        val (client, http) = connect(port, "work-token")
        try {
            val advertised = client.listTools().tools.map { it.name }.toSet()
            assertEquals(calls.keys, advertised, "a new tool must be added to the isolation matrix")
            for ((name, args) in calls) {
                val result = client.callTool(name, args + ("vault" to "personal"))
                val text = result.text()
                assertEquals(true, result.isError, "$name must refuse the ungranted vault: $text")
                assertTrue("not granted" in text, "$name: $text")
                assertFalse(personalToken in text, "$name leaked personal content: $text")
            }
        } finally { client.close(); http.close() }
        assertEquals(before, filesOf(personalDir), "no tool may change the ungranted vault")
    }

    @Test
    fun `prompts and resources never reach an ungranted vault`() = withTwoVaults { port, _, _ ->
        val (client, http) = connect(port, "work-token")
        try {
            val uris = client.listResources().resources.map { it.uri }
            assertEquals("svod://rules", uris.first())
            assertTrue("svod://note/notes/work.md" in uris, uris.toString())
            val workUris = setOf("svod://rules", "svod://note/notes/work.md", "svod://note/memory/policy/wp.md")
            assertTrue(uris.all { it in workUris }, "only work notes may be listed: $uris")

            assertTrue(
                runCatching { client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri = "svod://note/notes/personal-only.md"))) }.isFailure,
                "a personal-only path must read as not found",
            )
            val rules = (client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri = "svod://rules")))
                .contents.single() as TextResourceContents).text
            assertTrue("WORK_POLICY" in rules, rules)
            assertFalse(personalToken in rules, rules)

            for (p in client.listPrompts().prompts) {
                val args = p.arguments.orEmpty().associate { it.name to personalToken.lowercase() }
                val rendered = client.getPrompt(GetPromptRequest(GetPromptRequestParams(name = p.name, arguments = args)))
                    .messages.joinToString("\n") { (it.content as? TextContent)?.text.orEmpty() }
                assertFalse(personalToken in rendered, "${p.name} leaked personal content: $rendered")
            }
        } finally { client.close(); http.close() }
    }

    // ---- graph expansion follows recall's visibility ----

    private fun blocks(result: ToolResult): List<JsonObject> =
        (result.data["blocks"]?.jsonArray ?: error("no blocks in $result")).map { it.jsonObject }

    private suspend fun McpFixture.expand(): List<JsonObject> {
        index.reconcileNow()
        return blocks(tools.contextPack(read, SearchQuery(text = "zebra quokka narwhal", limit = 50), tokenBudget = 8000, graphExpand = true))
    }

    @Test
    fun `graph expansion never pulls a private note into context_pack`() {
        McpFixture().use { fx ->
            runBlocking {
                val a = fx.write.author
                fx.engine.write("hub.md", "# Hub\nzebra quokka narwhal topic\n[[secret.md]] [[open.md]]", null, a)
                fx.engine.write("secret.md", "---\nprivate: true\n---\n# Secret\nPRIVATE_WHOLE_4411", null, a)
                fx.engine.write("open.md", "# Open\nan ordinary visible neighbour", null, a)
                val all = fx.expand()
                assertTrue(all.any { it["path"]!!.jsonPrimitive.content == "hub.md" }, "the hub must be found: $all")
                // Positive control: expansion actually ran, so the absence below is not vacuous.
                assertTrue(all.any { it["path"]!!.jsonPrimitive.content == "open.md" }, "visible neighbour missing: $all")
                assertFalse(all.any { it["path"]!!.jsonPrimitive.content == "secret.md" }, "private note pulled in: $all")
                assertFalse("PRIVATE_WHOLE_4411" in all.toString(), all.toString())
            }
        }
    }

    @Test
    fun `graph expansion never pulls a captured session, a messy draft or a hidden memory`() {
        McpFixture().use { fx ->
            runBlocking {
                val a = fx.write.author
                fx.engine.write("hub.md", "# Hub\nzebra quokka narwhal topic\n[[messy/sessions/s1.md]] [[messy/draft.md]] [[open.md]]", null, a)
                fx.engine.write("open.md", "# Open\nan ordinary visible neighbour", null, a)
                fx.engine.write("messy/sessions/s1.md", "# Session\nSESSION_TOKEN_5512", null, a)
                fx.engine.write("messy/draft.md", "# Draft\nDRAFT_TOKEN_6613", null, a)
                fx.engine.write("memory/fact/m1.md", "---\ntype: fact\nstatus: provisional\n---\nPROVISIONAL_TOKEN_7714 see [[hub.md]]", null, a)
                fx.engine.write("memory/fact/m2.md", "---\ntype: fact\nstatus: revoked\n---\nREVOKED_TOKEN_7715 see [[hub.md]]", null, a)
                val all = fx.expand()
                val text = all.toString()
                assertTrue(all.any { it["path"]!!.jsonPrimitive.content == "hub.md" }, "the hub must be found: $all")
                assertTrue(all.any { it["path"]!!.jsonPrimitive.content == "open.md" }, "visible neighbour missing: $all")
                assertFalse("SESSION_TOKEN_5512" in text, "captured session pulled in: $text")
                assertFalse("DRAFT_TOKEN_6613" in text, "messy draft pulled in: $text")
                assertFalse("PROVISIONAL_TOKEN_7714" in text, "provisional memory pulled in: $text")
                assertFalse("REVOKED_TOKEN_7715" in text, "revoked memory pulled in: $text")
            }
        }
    }

    @Test
    fun `graph expansion still strips private spans and keeps visible neighbours`() {
        McpFixture().use { fx ->
            runBlocking {
                val a = fx.write.author
                fx.engine.write("hub.md", "# Hub\nzebra quokka narwhal topic\n[[near.md]]", null, a)
                fx.engine.write("near.md", "# Near\nvisible gardening text <private>SPAN_TOKEN_8815</private> tail", null, a)
                val all = fx.expand()
                val near = assertNotNull(all.firstOrNull { it["path"]!!.jsonPrimitive.content == "near.md" }, "a visible neighbour must still be pulled in: $all")
                assertEquals(true, near["viaGraph"]?.jsonPrimitive?.boolean)
                assertFalse("SPAN_TOKEN_8815" in all.toString(), all.toString())
                assertTrue("visible gardening text" in near["content"]!!.jsonPrimitive.content, near.toString())
            }
        }
    }
}
