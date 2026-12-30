package dev.svod.engine.lifecycle

import dev.svod.engine.mcp.AuditLog
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `memory.recallTrail`: on by default; false stops a running engine from recording deliveries. */
class RecallTrailConfigTest {

    private val http: HttpClient = HttpClient.newHttpClient()

    private fun config(vault: Path, memory: SvodConfig.MemorySettings) = SvodConfig(
        vaults = listOf(SvodConfig.VaultSettings("main", vault.toString())),
        defaultVault = "main",
        appApiPort = 0,
        mcpPort = 0,
        embedder = SvodConfig.EmbedderSettings(provider = "none"),
        reranker = SvodConfig.RerankerSettings(provider = "none"),
        memory = memory,
        agents = listOf(SvodConfig.AgentSettings("t", "scribe", "WRITE", vaults = listOf("main"))),
    )

    private fun call(node: SvodNode, tool: String, arguments: String): String {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool",""" +
            """"arguments":$arguments,"_meta":{""" +
            """"io.modelcontextprotocol/protocolVersion":"2026-07-28",""" +
            """"io.modelcontextprotocol/clientInfo":{"name":"t","version":"1"},""" +
            """"io.modelcontextprotocol/clientCapabilities":{}}}}"""
        return http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.mcpPort}/mcp"))
                .header("Authorization", "Bearer t").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        ).body()
    }

    /** Stores a memory, waits until context_pack returns it and gives back the trail's `recalled` lines. */
    private fun recalledLines(memory: SvodConfig.MemorySettings): Int {
        val vault = Files.createTempDirectory("svod-recall-cfg-")
        val node = SvodNode.start(config(vault, memory))
        try {
            call(node, "remember", """{"content":"Zebrafinch deploys happen on Tuesdays only."}""")
            val deadline = System.currentTimeMillis() + 20_000
            var answer: String
            do {
                answer = call(node, "context_pack", """{"query":"zebrafinch"}""")
            } while ("Tuesdays" !in answer && System.currentTimeMillis() < deadline)
            assertTrue("Tuesdays" in answer, "context_pack must deliver the note: $answer")
            return Files.readAllLines(AuditLog.fileFor(vault)).count { "\"recalled\"" in it }
        } finally {
            node.shutdown()
        }
    }

    @Test
    fun `recallTrail defaults to true and load reads false`() {
        assertEquals(true, SvodConfig.MemorySettings().recallTrail)
        val file = Files.createTempFile("svod-recall-cfg-", ".json")
        Files.writeString(file, """{"vaultPath":"x","memory":{"recallTrail":false}}""")
        assertEquals(false, SvodConfig.load(file).memory.recallTrail)
    }

    @Test
    fun `a node records deliveries by default and none with recallTrail false`() {
        assertTrue(recalledLines(SvodConfig.MemorySettings()) > 0)
        assertEquals(0, recalledLines(SvodConfig.MemorySettings(recallTrail = false)))
    }
}
