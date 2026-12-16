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
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A vault published read-only refuses every non-reader MCP tool for every agent, over real MCP HTTP. */
class McpReadOnlyVaultTest {
    private class Vault(val root: Path, val engine: SvodEngine, val index: IndexService, val tools: SvodTools)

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
        AgentRegistry.AgentSpec("bare", "bare", AgentRole.WRITE, name = "Bare", email = "bare@agents.test", vaults = listOf("personal", "refs")),
        AgentRegistry.AgentSpec(
            "maint", "maint", AgentRole.WRITE, name = "Maint", email = "maint@agents.test", vaults = listOf("personal", "refs"),
            grantRoles = mapOf("personal" to GrantRole.MAINTAINER, "refs" to GrantRole.MAINTAINER),
        ),
    )

    private fun run(body: suspend (port: Int, personal: Vault, refs: Vault) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fun vault(id: String): Vault {
            val dir = Files.createTempDirectory("readonly-$id-")
            val engine = SvodEngine.open(dir, scope)
            val index = IndexService(dir, dir.resolve(".svod/index"), NoneEmbedder).start()
            val audit = AuditLog(AuditLog.fileFor(dir))
            return Vault(dir, engine, index, SvodTools(engine, index, audit, RateLimiter.default(), vaultId = id))
        }
        val personal = vault("personal")
        val refs = vault("refs")
        val byId = mapOf("personal" to personal.tools, "refs" to refs.tools)
        val server = SvodMcpServer({ byId[it] }, "personal", AgentRegistry(agents), readOnlyVaults = { setOf("refs") }).start(0)
        try { body(server.port, personal, refs) } finally {
            server.stop()
            listOf(personal, refs).forEach { it.index.close(); it.engine.close() }
        }
    }

    private val ui = Author("Ui", "ui@example.test")

    @Test
    fun `write agents cannot change a read-only vault but can still read it`() = run { port, personal, refs ->
        assertTrue(refs.engine.write("a.md", "# A\nalpha", null, ui) is WriteOutcome.Success)
        assertTrue(personal.engine.write("p.md", "# P\npersonal", null, ui) is WriteOutcome.Success)
        val revA = refs.engine.read("a.md")!!.revision
        val revP = personal.engine.read("p.md")!!.revision
        for (token in listOf("bare", "maint")) {
            val c = connect(port, token)
            try {
                val calls = listOf(
                    "write" to mapOf("vault" to "refs", "path" to "new.md", "content" to "x"),
                    "edit" to mapOf("vault" to "refs", "path" to "a.md", "oldString" to "alpha", "newString" to "beta", "expectedRevision" to revA),
                    "delete" to mapOf("vault" to "refs", "path" to "a.md", "expectedRevision" to revA),
                    "move" to mapOf("vault" to "refs", "from" to "a.md", "to" to "b.md", "expectedRevision" to revA),
                    "move" to mapOf("vault" to "personal", "toVault" to "refs", "from" to "p.md", "to" to "in/p.md", "expectedRevision" to revP),
                    "restore" to mapOf("vault" to "refs", "trashPath" to ".trash/a.md"),
                    "remember" to mapOf("vault" to "refs", "content" to "a durable fact"),
                    "extract_memories" to mapOf("vault" to "refs", "transcript" to "user: hi"),
                    "promote" to mapOf("vault" to "refs", "from" to "messy/d.md", "to" to "d.md"),
                )
                for ((tool, args) in calls) {
                    val r = c.callTool(tool, args)
                    assertEquals(true, r.isError, "$token $tool: ${r.text()}")
                    assertTrue(r.text().contains("read-only"), "$token $tool: ${r.text()}")
                }
                val read = c.callTool("read", mapOf("vault" to "refs", "path" to "a.md"))
                assertTrue(read.isError != true, read.text())
                assertTrue(read.text().contains("alpha"), read.text())
                // the other vault is unaffected
                val w = c.callTool("write", mapOf("vault" to "personal", "path" to "$token.md", "content" to "ok"))
                assertTrue(w.isError != true, w.text())
            } finally { c.close() }
        }
        assertNull(refs.engine.read("new.md"))
        assertNull(refs.engine.read("b.md"))
        assertNull(refs.engine.read("in/p.md"))
        assertNotNull(refs.engine.read("a.md"))
        assertNotNull(personal.engine.read("p.md"))
    }
}
