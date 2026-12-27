package dev.svod.engine.lifecycle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A running engine puts the port its App API really bound into `reviewUrl`, for the default vault only. */
class ReviewUrlNodeTest {

    private val http: HttpClient = HttpClient.newHttpClient()

    private fun config(webViewer: Boolean? = null) = SvodConfig(
        vaults = listOf(
            SvodConfig.VaultSettings("personal", Files.createTempDirectory("svod-url-a").toString()),
            SvodConfig.VaultSettings("work", Files.createTempDirectory("svod-url-b").toString()),
        ),
        defaultVault = "personal",
        appApiPort = 0,
        mcpPort = 0,
        embedder = SvodConfig.EmbedderSettings(provider = "none"),
        reranker = SvodConfig.RerankerSettings(provider = "none"),
        memory = SvodConfig.MemorySettings(requireReview = true),
        webViewer = webViewer,
        agents = listOf(SvodConfig.AgentSettings("t", "scribe", "WRITE", vaults = listOf("personal", "work"))),
    )

    private fun remember(node: SvodNode, content: String, vault: String? = null): Map<String, String> {
        val v = vault?.let { ""","vault":"$it"""" }.orEmpty()
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"remember",""" +
            """"arguments":{"content":"$content"$v},"_meta":{""" +
            """"io.modelcontextprotocol/protocolVersion":"2026-07-28",""" +
            """"io.modelcontextprotocol/clientInfo":{"name":"t","version":"1"},""" +
            """"io.modelcontextprotocol/clientCapabilities":{}}}}"""
        val res = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.mcpPort}/mcp"))
                .header("Authorization", "Bearer t").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val text = Json.parseToJsonElement(res.body()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray
            .first().jsonObject["text"]!!.jsonPrimitive.content
        return Json.parseToJsonElement(text).jsonObject
            .filterValues { it is kotlinx.serialization.json.JsonPrimitive }
            .mapValues { it.value.jsonPrimitive.content }
    }

    @Test
    fun `reviewUrl opens the served viewer on the bound port, for the default vault only`() {
        val node = SvodNode.start(config())
        try {
            val r = remember(node, "Deploys happen on Tuesdays only.")
            assertEquals("provisional", r["memoryStatus"], r.toString())
            val url = r["reviewUrl"]
            assertEquals("http://127.0.0.1:${node.appApiPort}/#review=${r["path"]}", url)

            val page = http.send(
                HttpRequest.newBuilder(URI.create(url!!.substringBefore('#'))).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, page.statusCode())
            assertTrue("Memory review" in page.body())

            val other = remember(node, "The office is closed on Fridays.", vault = "work")
            assertEquals("provisional", other["memoryStatus"], other.toString())
            assertNull(other["reviewUrl"])
        } finally {
            node.shutdown()
        }
    }

    @Test
    fun `no reviewUrl when no viewer is served`() {
        val node = SvodNode.start(config(webViewer = false))
        try {
            val r = remember(node, "Deploys happen on Tuesdays only.")
            assertEquals("provisional", r["memoryStatus"], r.toString())
            assertNull(r["reviewUrl"])
        } finally {
            node.shutdown()
        }
    }
}
