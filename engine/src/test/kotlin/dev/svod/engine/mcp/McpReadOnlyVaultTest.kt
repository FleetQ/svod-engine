package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A vault published read-only refuses every non-reader MCP tool for every agent, over real MCP HTTP. */
class McpReadOnlyVaultTest {
    private suspend fun connect(port: Int, token: String): Client {
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        val client = Client(Implementation(name = "svod-readonly-test", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        return client
    }

    private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolResult.text(): String =
        (content.firstOrNull { it is TextContent } as TextContent).text!!

    private val agents = listOf(
        AgentRegistry.AgentSpec("bare", "bare", AgentRole.WRITE, vaults = listOf("personal", "refs")),
        AgentRegistry.AgentSpec(
            "maint", "maint", AgentRole.WRITE, vaults = listOf("personal", "refs"),
            grantRoles = mapOf("personal" to GrantRole.MAINTAINER, "refs" to GrantRole.MAINTAINER),
        ),
    )

    private val ui = Author("Ui", "ui@example.test")

    private fun run(body: suspend (port: Int, personal: SvodEngine, refs: SvodEngine) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val opened = listOf("personal", "refs").map { id ->
            val dir = Files.createTempDirectory("readonly-$id-")
            val engine = SvodEngine.open(dir, scope)
            val index = IndexService(dir, dir.resolve(".svod/index"), NoneEmbedder).start()
            val audit = AuditLog(AuditLog.fileFor(dir))
            Triple(id, engine, index) to SvodTools(engine, index, audit, RateLimiter.default(), vaultId = id)
        }
        val byId = opened.associate { (v, t) -> v.first to t }
        val server = SvodMcpServer({ byId[it] }, "personal", AgentRegistry(agents), readOnlyVaults = { setOf("refs") }).start(0)
        try {
            body(server.port, opened[0].first.second, opened[1].first.second)
        } finally {
            server.stop()
            opened.forEach { (v, _) -> v.third.close(); v.second.close() }
        }
    }

    @Test
    fun `writers and maintainers are refused on the read-only vault but can read it`() = run { port, personal, refs ->
        assertTrue(refs.write("a.md", "# A\nhello", null, ui) is WriteOutcome.Success)
        val rev = refs.read("a.md")!!.revision
        val head = refs.head()
        for (agent in listOf("bare", "maint")) {
            val c = connect(port, agent)
            val calls = listOf(
                "write" to mapOf("vault" to "refs", "path" to "b.md", "content" to "x"),
                "edit" to mapOf("vault" to "refs", "path" to "a.md", "oldString" to "hello", "newString" to "bye", "expectedRevision" to rev),
                "delete" to mapOf("vault" to "refs", "path" to "a.md", "expectedRevision" to rev),
                "move" to mapOf("vault" to "refs", "from" to "a.md", "to" to "c.md", "expectedRevision" to rev),
                "restore" to mapOf("vault" to "refs", "trashPath" to ".trash/a.md"),
                "remember" to mapOf("vault" to "refs", "content" to "fact"),
                "promote" to mapOf("vault" to "refs", "from" to "messy/a.md", "to" to "a2.md"),
            )
            // An unknown tool never reaches the vault checks over MCP; GrantResolverTest covers denyReadOnly for it.
            for ((tool, args) in calls) {
                val r = c.callTool(tool, args)
                assertEquals(true, r.isError, "$agent $tool: ${r.text()}")
                assertTrue(r.text().contains("read-only"), "$agent $tool: ${r.text()}")
            }
            val read = c.callTool("read", mapOf("vault" to "refs", "path" to "a.md"))
            assertTrue(read.isError != true, read.text())
            assertTrue(read.text().contains("hello"), read.text())
        }
        assertEquals(head, refs.head())
        assertNull(refs.read("b.md"))
        assertNotNull(refs.read("a.md"))

        // writing to the other vault still works
        val w = connect(port, "bare").callTool("write", mapOf("vault" to "personal", "path" to "p.md", "content" to "# P"))
        assertTrue(w.isError != true, w.text())
        assertNotNull(personal.read("p.md"))
    }

    @Test
    fun `a cross-vault move into the read-only vault is refused`() = run { port, personal, refs ->
        assertTrue(personal.write("n.md", "# N", null, ui) is WriteOutcome.Success)
        val rev = personal.read("n.md")!!.revision
        val refsHead = refs.head()
        val r = connect(port, "maint").callTool(
            "move", mapOf("vault" to "personal", "toVault" to "refs", "from" to "n.md", "to" to "n.md", "expectedRevision" to rev),
        )
        assertEquals(true, r.isError, r.text())
        assertTrue(r.text().contains("read-only"), r.text())
        assertEquals(refsHead, refs.head())
        assertNotNull(personal.read("n.md"))
    }
}
