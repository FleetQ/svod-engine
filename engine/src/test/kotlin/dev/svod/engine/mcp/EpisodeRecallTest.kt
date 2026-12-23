package dev.svod.engine.mcp

import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An attempt recorded as an episode with an outcome and repo files, recalled by file path. */
class EpisodeRecallTest {

    private val text = "Caching the parser in a global map leaked memory in the long-running server."

    private suspend fun McpFixture.remember(
        content: String = text, type: String? = null, outcome: String? = null, files: List<String>? = null,
        supersedes: String? = null,
    ): ToolResult = tools.remember(
        write, content, type, subject = null, confidence = null, source = null, status = null, into = null,
        supersedes = supersedes, outcome = outcome, files = files,
    ).also { index.waitIdle() } // indexing is queued; recall and classification must see the note

    private suspend fun McpFixture.pack(file: String): ToolResult =
        tools.contextPack(read, SearchQuery("", SearchFilters(file = file), limit = 50), 2000)

    private fun ToolResult.str(key: String) = data[key]?.jsonPrimitive?.content

    private fun ToolResult.blocks() = data["blocks"]!!.jsonArray.map { it.jsonObject }

    private suspend fun McpFixture.frontmatter(path: String) = MarkdownChunker.parse(engine.read(path)!!.text).frontmatter

    @Test
    fun `a failed attempt is stored as an episode and recalled by file`() = runBlocking {
        McpFixture().use { fx ->
            val r = fx.remember(outcome = "failed", files = listOf("src\\Parser.kt", "./src/Cache.kt", "src/Parser.kt"))
            assertEquals("written", r.str("status"), r.data.toString())
            assertEquals("episode", r.str("type"))
            assertEquals("active", r.str("memoryStatus"))
            val path = r.str("path")!!
            val fm = fx.frontmatter(path)
            assertEquals("episode", fm["type"])
            assertEquals("failed", fm["outcome"])
            assertEquals(listOf("src/Cache.kt", "src/Parser.kt"), fm["files"])

            val block = fx.pack("src/Parser.kt").blocks().single()
            assertEquals(path, block["path"]!!.jsonPrimitive.content)
            assertTrue("outcome: failed" in block["content"]!!.jsonPrimitive.content)
            assertTrue(fx.pack("src/Other.kt").blocks().isEmpty())
        }
    }

    @Test
    fun `another file or outcome is a second note and an exact repeat is deduped`() = runBlocking {
        McpFixture().use { fx ->
            val first = fx.remember(outcome = "failed", files = listOf("src/A.kt"))
            val otherFile = fx.remember(outcome = "failed", files = listOf("src/B.kt"))
            val otherOutcome = fx.remember(outcome = "succeeded", files = listOf("src/A.kt"))
            val repeat = fx.remember(outcome = "failed", files = listOf("./src/A.kt"))
            assertEquals("written", otherFile.str("status"), otherFile.data.toString())
            assertEquals("written", otherOutcome.str("status"), otherOutcome.data.toString())
            assertEquals(3, setOf(first.str("path"), otherFile.str("path"), otherOutcome.str("path")).size)
            assertEquals("deduped", repeat.str("status"))
            assertEquals(first.str("path"), repeat.str("path"))
        }
    }

    @Test
    fun `without outcome and files the path hash is unchanged`() = runBlocking {
        McpFixture().use { fx ->
            val plain = fx.remember(type = "episode", files = emptyList())
            val hash = dev.svod.engine.index.sha256Hex("episode\n$text").take(12)
            assertEquals("memory/episode/$hash.md", plain.str("path"))
            assertNull(fx.frontmatter(plain.str("path")!!)["files"])
        }
    }

    @Test
    fun `invalid outcome and files are refused and nothing is written`() = runBlocking {
        McpFixture().use { fx ->
            val bad = listOf(
                fx.remember(outcome = "maybe"),
                fx.remember(type = "fact", outcome = "failed"),
                fx.remember(files = listOf("/etc/passwd")),
                fx.remember(files = listOf("C:\\x.kt")),
                fx.remember(files = listOf("src/../x.kt")),
                fx.remember(files = listOf("a".repeat(1001))),
                fx.remember(files = listOf("  ")),
                fx.remember(files = List(51) { "src/F$it.kt" }),
            )
            bad.forEach { assertEquals("bad_request", it.status, it.data.toString()) }
            assertTrue(fx.engine.list().none { it.startsWith("memory/") })
            assertEquals("bad_request", fx.pack("../x.kt").status)
            assertEquals("bad_request", fx.tools.search(fx.read, SearchQuery("x", SearchFilters(file = "/abs"))).status)
        }
    }

    @Test
    fun `superseding an episode revokes it and keeps its outcome and files`() = runBlocking {
        McpFixture().use { fx ->
            val old = fx.remember(outcome = "failed", files = listOf("src/A.kt")).str("path")!!
            val new = fx.remember("A bounded cache fixed the leak.", outcome = "succeeded", files = listOf("src/A.kt"), supersedes = old)
            assertEquals("written", new.str("status"), new.data.toString())
            assertNotEquals(old, new.str("path"))
            val fm = fx.frontmatter(old)
            assertEquals("revoked", fm["status"])
            assertEquals("failed", fm["outcome"])
            assertEquals(listOf("src/A.kt"), fm["files"])
        }
    }
}
