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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A vault listed in the server's read-only set refuses non-reader tools for every agent, over real MCP HTTP. */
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
        content.filterIsInstance<TextContent>().firstOrNull()?.text ?: "<no text content>"

    private val agents = listOf(
        AgentRegistry.AgentSpec("bare", "bare", AgentRole.WRITE, name = "Bare", email = "bare@agents.test", vaults = listOf("personal", "refs")),
        AgentRegistry.AgentSpec(
            "maint", "maint", AgentRole.WRITE, name = "Maint", email = "maint@agents.test", vaults = listOf("personal", "refs"),
            grantRoles = mapOf("personal" to GrantRole.MAINTAINER, "refs" to GrantRole.MAINTAINER),
        ),
    )

    private val ui = Author("Ui", "ui@example.test")

    @Test
    fun `non-reader tools are refused on a read-only vault for every agent, readers still work`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dirs = listOf("personal", "refs").associateWith { Files.createTempDirectory("ro-$it-") }
        val engines = dirs.mapValues { SvodEngine.open(it.value, scope) }
        val indexes = dirs.mapValues { IndexService(it.value, it.value.resolve(".svod/index"), NoneEmbedder).start() }
        val tools = dirs.keys.associateWith {
            SvodTools(engines[it]!!, indexes[it]!!, AuditLog(AuditLog.fileFor(dirs[it]!!)), RateLimiter.default(), vaultId = it)
        }
        val server = SvodMcpServer({ tools[it] }, "personal", AgentRegistry(agents), readOnlyVaults = { setOf("refs") }).start(0)
        try {
            val refs = engines["refs"]!!
            val personal = engines["personal"]!!
            assertTrue(refs.write("a.md", "# A\nbody", null, ui) is WriteOutcome.Success)
            assertTrue(personal.write("p.md", "# P\nbody", null, ui) is WriteOutcome.Success)
            val head = refs.head()
            val rev = refs.read("a.md")!!.revision
            val pRev = personal.read("p.md")!!.revision

            for (agent in listOf("bare", "maint")) {
                val c = connect(server.port, agent)
                try {
                    val calls = listOf(
                        "write" to mapOf("vault" to "refs", "path" to "b.md", "content" to "x"),
                        "edit" to mapOf("vault" to "refs", "path" to "a.md", "oldString" to "body", "newString" to "x", "expectedRevision" to rev),
                        "delete" to mapOf("vault" to "refs", "path" to "a.md", "expectedRevision" to rev),
                        "move" to mapOf("vault" to "refs", "from" to "a.md", "to" to "c.md", "expectedRevision" to rev),
                        "move" to mapOf("vault" to "personal", "toVault" to "refs", "from" to "p.md", "to" to "p.md", "expectedRevision" to pRev),
                        "promote" to mapOf("vault" to "refs", "from" to "a.md", "to" to "b.md", "expectedRevision" to rev),
                        "restore" to mapOf("vault" to "refs", "trashPath" to ".trash/a.md"),
                        "remember" to mapOf("vault" to "refs", "content" to "a fact"),
                    )
                    for ((tool, args) in calls) {
                        val r = c.callTool(tool, args)
                        assertEquals(true, r.isError, "$agent $tool: ${r.text()}")
                        assertTrue(r.text().contains("published read-only"), "$agent $tool: ${r.text()}")
                    }
                    val read = c.callTool("read", mapOf("vault" to "refs", "path" to "a.md"))
                    assertTrue(read.isError != true, read.text())
                    assertTrue(read.text().contains("body"), read.text())
                } finally { c.close() }
            }

            assertEquals(head, refs.head())
            assertEquals("# P\nbody", personal.read("p.md")!!.text)
            assertNull(refs.read("b.md"))

            // the other vault stays writable
            val w = connect(server.port, "bare")
            try {
                val ok = w.callTool("write", mapOf("vault" to "personal", "path" to "q.md", "content" to "# Q"))
                assertTrue(ok.isError != true, ok.text())
            } finally { w.close() }
        } finally {
            server.stop()
            indexes.values.forEach { it.close() }
            engines.values.forEach { it.close() }
            scope.cancel()
        }
    }
}
