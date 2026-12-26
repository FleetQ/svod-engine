package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.Classification
import dev.svod.engine.memory.MemoryAdjudicator
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `remember` with `mayReplace = false` never changes an existing note. */
class RememberMayReplaceTest {

    private class Fixture(requireReview: Boolean = false) : AutoCloseable {
        val root = Files.createTempDirectory("svod-may-replace-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val write = AgentRegistry(listOf(WRITE_AGENT)).byAgentId("scribe")!!
        private val judge = object : MemoryAdjudicator {
            override fun adjudicate(incoming: String, candidate: String, type: String) =
                MemoryAdjudicator.Verdict(Classification.UPDATE, 0.9, "stub")
        }
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), judge, requireReview = requireReview,
        )

        init { engine.onCommit { index.onCommit(it) } }

        suspend fun remember(content: String, type: String = "fact", subject: String = "infra", mayReplace: Boolean = false, supersedes: String? = null) =
            tools.remember(write, content, type, subject, null, null, null, null, supersedes, mayReplace = mayReplace)
                .also { index.waitIdle() }

        suspend fun doc(path: String) = MarkdownChunker.parse(engine.read(path)!!.text)

        override fun close() { index.close(); engine.close() }
    }

    private val US = "Prod DB is in us-east-1."
    private val EU = "Prod DB is in eu-west-1."

    private fun ToolResult.s(k: String) = data[k]?.jsonPrimitive?.content

    @Test
    fun `a declared supersedes is refused and commits nothing`(): Unit = runBlocking {
        Fixture().use { fx ->
            val first = fx.remember(US)
            val head = fx.engine.head()
            val r = fx.remember("Something else entirely.", supersedes = first.s("path"))
            assertEquals("bad_request", r.status)
            assertEquals(head, fx.engine.head())
            // Refused before anything is read: a missing target is not reported as not_found.
            assertEquals("bad_request", fx.remember("Another.", supersedes = "memory/fact/nope.md").status)
        }
    }

    @Test
    fun `an UPDATE waits as provisional and the old note is untouched`(): Unit = runBlocking {
        Fixture().use { fx ->
            val oldPath = fx.remember(US).s("path")!!
            val before = fx.engine.read(oldPath)!!
            val r = fx.remember(EU)

            assertEquals("written", r.s("status"))
            assertEquals("UPDATE", r.s("classification"))
            assertEquals("provisional", r.s("memoryStatus"))
            assertEquals(oldPath, r.s("pendingSupersede"))
            assertNull(r.data["superseded"])
            assertEquals(before, fx.engine.read(oldPath))
            val doc = fx.doc(r.s("path")!!)
            assertEquals("provisional", doc.status)
            assertEquals(oldPath, doc.frontmatter["supersedes"])
            assertEquals(true, doc.frontmatter["supersede_on_approval"])
            val hits = fx.index.search(SearchQuery("Prod DB")).hits.map { it.path }.toSet()
            assertEquals(setOf(oldPath), hits, "the old note stays in recall and the new one waits")
        }
    }

    @Test
    fun `a procedure UPDATE waits without the marker`(): Unit = runBlocking {
        Fixture().use { fx ->
            val oldPath = fx.remember("1. Build\n2. Push", "procedure", "deploy").s("path")!!
            val before = fx.engine.read(oldPath)!!
            val r = fx.remember("1. Build\n2. Push\n3. Restart", "procedure", "deploy")
            assertEquals("provisional", r.s("memoryStatus"))
            assertEquals(oldPath, r.s("pendingSupersede"))
            assertEquals(before, fx.engine.read(oldPath))
            assertNull(fx.doc(r.s("path")!!).frontmatter["supersede_on_approval"])
        }
    }

    @Test
    fun `by default an UPDATE still revokes at once and writes no marker`(): Unit = runBlocking {
        Fixture().use { fx ->
            val oldPath = fx.remember(US, mayReplace = true).s("path")!!
            val r = fx.remember(EU, mayReplace = true)
            assertEquals(oldPath, r.s("superseded"))
            assertEquals("active", r.s("memoryStatus"))
            assertEquals("revoked", fx.doc(oldPath).status)
            assertNull(fx.doc(r.s("path")!!).frontmatter["supersede_on_approval"])
        }
    }

    @Test
    fun `a hand-edited note at the target path is a conflict, not overwritten`(): Unit = runBlocking {
        Fixture().use { fx ->
            val path = fx.remember(US).s("path")!!
            val current = fx.engine.read(path)!!
            fx.engine.write(path, current.text.replace("us-east-1", "ap-south-1"), current.revision, Author("ui", "ui@svod.local"))
            fx.index.waitIdle()
            val edited = fx.engine.read(path)!!
            val head = fx.engine.head()

            val r = fx.remember(US)
            assertEquals("conflict", r.status, r.data.toString())
            assertEquals(path, r.s("path"))
            assertTrue(r.s("message")!!.isNotBlank())
            assertEquals(edited, fx.engine.read(path))
            assertEquals(head, fx.engine.head())
        }
    }

    @Test
    fun `over MCP mayReplace reaches the tool and a non-boolean is refused`(): Unit = runBlocking {
        McpFixture().use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                HttpClient(ClientCIO).use { http ->
                    suspend fun call(args: String): String {
                        val meta = """"_meta":{"${McpProtocol.META_PROTOCOL_VERSION}":"${McpProtocol.V2026_07_28}",""" +
                            """"${McpProtocol.META_CLIENT_INFO}":{"name":"may-replace-test","version":"1.0.0"},""" +
                            """"${McpProtocol.META_CLIENT_CAPABILITIES}":{}}"""
                        val res = http.post("http://127.0.0.1:${server.port}/mcp") {
                            header(HttpHeaders.Authorization, "Bearer ${WRITE_AGENT.token}")
                            contentType(ContentType.Application.Json)
                            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"remember","arguments":$args,$meta}}""")
                        }
                        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!
                            .jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                    }
                    val refused = call("""{"content":"x","mayReplace":false,"supersedes":"memory/fact/a.md"}""")
                    assertTrue("\"status\":\"bad_request\"" in refused, refused)
                    for (bad in listOf("\"false\"", "\"no\"", "0", "[false]", "{}")) {
                        val r = call("""{"content":"y","mayReplace":$bad}""")
                        assertTrue("\"status\":\"bad_request\"" in r, "$bad: $r")
                    }
                    assertEquals(emptyList(), fx.engine.list())
                    val ok = call("""{"content":"z","mayReplace":false}""")
                    assertTrue("\"status\":\"written\"" in ok, ok)
                }
            } finally { server.stop() }
        }
    }
}
