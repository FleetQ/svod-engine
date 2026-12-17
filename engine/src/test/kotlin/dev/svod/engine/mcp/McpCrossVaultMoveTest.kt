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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `move` with `toVault` over real MCP HTTP: added in the target, trashed in the source, both audited. */
class McpCrossVaultMoveTest {
    private class Vault(val id: String, val root: Path, val engine: SvodEngine, val index: IndexService, val audit: AuditLog, val tools: SvodTools)

    private suspend fun connect(port: Int, token: String): Client {
        val http = HttpClient(ClientCIO) {
            install(SSE)
            install(DefaultRequest) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        val client = Client(Implementation(name = "svod-xvault-test", version = "1.0.0"))
        client.connect(StreamableHttpClientTransport(client = http, url = "http://127.0.0.1:$port/mcp"))
        return client
    }

    private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolResult.text(): String =
        (content.firstOrNull { it is TextContent } as TextContent).text!!

    private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    private val agents = listOf(
        AgentRegistry.AgentSpec("limited", "limited", AgentRole.WRITE, vaults = listOf("personal", "work"), writePaths = listOf("projects/x")),
        AgentRegistry.AgentSpec("both", "both", AgentRole.WRITE, name = "Both", email = "both@agents.test", vaults = listOf("personal", "work")),
        AgentRegistry.AgentSpec("solo", "solo", AgentRole.WRITE, vaults = listOf("personal")),
        AgentRegistry.AgentSpec("rdwork", "rdwork", AgentRole.WRITE, vaults = listOf("personal", "work"), grantRoles = mapOf("work" to GrantRole.READER)),
        AgentRegistry.AgentSpec("rdsrc", "rdsrc", AgentRole.WRITE, vaults = listOf("personal", "work"), grantRoles = mapOf("personal" to GrantRole.READER)),
        AgentRegistry.AgentSpec("ghost", "ghost", AgentRole.WRITE, vaults = listOf("personal", "work", "nowhere")),
    )

    private fun run(body: suspend (port: Int, personal: Vault, work: Vault) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fun vault(id: String): Vault {
            val dir = Files.createTempDirectory("xvault-$id-")
            val engine = SvodEngine.open(dir, scope)
            val index = IndexService(dir, dir.resolve(".svod/index"), NoneEmbedder).start()
            val audit = AuditLog(AuditLog.fileFor(dir))
            return Vault(id, dir, engine, index, audit, SvodTools(engine, index, audit, RateLimiter.default(), vaultId = id))
        }
        val personal = vault("personal")
        val work = vault("work")
        val byId = mapOf("personal" to personal.tools, "work" to work.tools)
        val server = SvodMcpServer({ byId[it] }, "personal", AgentRegistry(agents)).start(0)
        try { body(server.port, personal, work) } finally {
            server.stop()
            listOf(personal, work).forEach { it.index.close(); it.engine.close() }
        }
    }

    private val ui = Author("Ui", "ui@example.test")

    private suspend fun seed(v: Vault): String {
        assertTrue(v.engine.write("notes/n.md", "# N\nbody", null, ui) is WriteOutcome.Success)
        assertTrue(v.engine.write("ref.md", "see [[n]]", null, ui) is WriteOutcome.Success)
        return v.engine.read("notes/n.md")!!.revision
    }

    @Test
    fun `writer on both vaults moves a note across`() = run { port, personal, work ->
        val rev = seed(personal)
        val c = connect(port, "both")
        val r = c.callTool("move", mapOf("vault" to "personal", "toVault" to "work", "from" to "notes/n.md", "to" to "in/n.md", "expectedRevision" to rev))
        assertTrue(r.isError != true, r.text())
        val o = json(r.text())
        assertEquals("ok", o["status"]!!.jsonPrimitive.content)
        assertEquals("work", o["toVault"]!!.jsonPrimitive.content)
        assertEquals("in/n.md", o["path"]!!.jsonPrimitive.content)
        assertEquals(work.engine.read("in/n.md")!!.revision, o["revision"]!!.jsonPrimitive.content)
        assertEquals(".trash/notes/n.md", o["sourceTrashPath"]!!.jsonPrimitive.content)
        assertEquals(listOf("ref.md"), o["rewrittenBacklinks"]!!.jsonArray.map { it.jsonPrimitive.content })

        assertEquals("# N\nbody", work.engine.read("in/n.md")!!.text)
        assertNull(personal.engine.read("notes/n.md"))
        assertEquals("see [[work:in/n]]", personal.engine.read("ref.md")!!.text)

        // attributed commits in both vaults
        assertEquals("Both", work.engine.history("in/n.md", 1).single().authorName)
        assertEquals("Both", personal.engine.history("ref.md", 1).single().authorName)

        // a move entry in each vault's audit log
        val src = personal.audit.entries().last()
        assertEquals("move" to "ok", src.tool to src.outcome)
        assertEquals("notes/n.md", src.path); assertEquals("work:in/n.md", src.target)
        val dst = work.audit.entries().last()
        assertEquals("move" to "ok", dst.tool to dst.outcome)
        assertEquals("in/n.md", dst.path)
        assertTrue(dst.detail!!.contains("personal:notes/n.md"), dst.detail)
    }

    @Test
    fun `writePaths denies a cross-vault move out of the allowed folder`() = run { port, personal, work ->
        assertTrue(personal.engine.write("projects/x/a.md", "# A", null, ui) is WriteOutcome.Success)
        val rev = personal.engine.read("projects/x/a.md")!!.revision
        val r = connect(port, "limited").callTool("move", mapOf("vault" to "personal", "toVault" to "work", "from" to "projects/x/a.md", "to" to "archive/a.md", "expectedRevision" to rev))
        assertEquals(true, r.isError, r.text())
        assertTrue(r.text().contains("denied"), r.text())
        assertEquals("# A", personal.engine.read("projects/x/a.md")!!.text)
        assertNull(work.engine.read("archive/a.md"))
    }

    @Test
    fun `missing grants, unknown target and stale revision change nothing`() = run { port, personal, work ->
        val rev = seed(personal)
        val pHead = personal.engine.head(); val wHead = work.engine.head()
        val args = mapOf("vault" to "personal", "toVault" to "work", "from" to "notes/n.md", "to" to "n.md", "expectedRevision" to rev)

        for (agent in listOf("solo", "rdwork", "rdsrc")) {
            val r = connect(port, agent).callTool("move", args)
            assertEquals(true, r.isError, "$agent: ${r.text()}")
            assertTrue(r.text().contains("denied"), "$agent: ${r.text()}")
        }
        val unknown = connect(port, "ghost").callTool("move", args + ("toVault" to "nowhere"))
        assertTrue(unknown.text().contains("not_found"), unknown.text())

        val both = connect(port, "both")
        val stale = both.callTool("move", args + ("expectedRevision" to "0000000000000000000000000000000000000000"))
        assertTrue(stale.text().contains("conflict"), stale.text())
        val missing = both.callTool("move", args - "expectedRevision")
        assertTrue(missing.text().contains("conflict"), missing.text())

        assertEquals(pHead, personal.engine.head())
        assertEquals(wHead, work.engine.head())
        assertEquals("# N\nbody", personal.engine.read("notes/n.md")!!.text)
        assertNull(work.engine.read("n.md"))
    }

    @Test
    fun `a binary attachment moves byte for byte`() = run { port, personal, work ->
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x00, 0xFF.toByte(), 0x80.toByte())
        assertTrue(personal.engine.writeBytes("img.png", png, null, ui) is WriteOutcome.Success)
        val rev = personal.engine.blobId(png)
        val r = connect(port, "both").callTool("move", mapOf("vault" to "personal", "toVault" to "work", "from" to "img.png", "to" to "img.png", "expectedRevision" to rev))
        assertTrue(r.isError != true, r.text())
        assertTrue(png.contentEquals(work.engine.readBytes("img.png")!!))
        assertEquals(rev, json(r.text())["revision"]!!.jsonPrimitive.content)
        assertNull(personal.engine.readBytes("img.png"))
    }

    @Test
    fun `toVault equal to the source is a plain move`() = run { port, personal, _ ->
        val rev = seed(personal)
        val r = connect(port, "both").callTool("move", mapOf("vault" to "personal", "toVault" to "personal", "from" to "notes/n.md", "to" to "notes/m.md", "expectedRevision" to rev))
        assertTrue(r.isError != true, r.text())
        assertNull(json(r.text())["toVault"])
        assertEquals("see [[m]]", personal.engine.read("ref.md")!!.text)
    }
}
