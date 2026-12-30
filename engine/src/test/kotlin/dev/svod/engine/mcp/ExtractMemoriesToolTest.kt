package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.ExtractedMemory
import dev.svod.engine.memory.MemoryExtractor
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `extract_memories`: model-proposed memories through the `remember` gate, always provisional. */
class ExtractMemoriesToolTest {

    private class FakeExtractor(
        var result: List<ExtractedMemory>?,
        override val isActive: Boolean = true,
    ) : MemoryExtractor {
        var calls = 0
        var lastMax = -1
        var lastTranscript: String? = null
        override suspend fun extract(transcript: String, maxMemories: Int): List<ExtractedMemory>? {
            calls++; lastMax = maxMemories; lastTranscript = transcript
            return result
        }
    }

    private class Fixture(
        val extractor: MemoryExtractor, maxTranscriptChars: Int = 20_000, selfContainmentCheck: Boolean = false,
        viewer: String? = null, adjudicator: dev.svod.engine.memory.MemoryAdjudicator? = null,
    ) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-extract-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope, SecretScanner(enabled = true))
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT, READ_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(),
            requireReview = false, extractor = extractor, maxTranscriptChars = maxTranscriptChars,
            selfContainmentScanner = dev.svod.engine.memory.SelfContainmentScanner(selfContainmentCheck),
            reviewViewerUrl = { viewer }, adjudicator = adjudicator,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!
        val read: AgentIdentity get() = registry.byAgentId("reader")!!

        suspend fun memoryNotes() = engine.list().filter { it.startsWith("memory/") }

        override fun close() { index.close(); engine.close() }
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private val transcript = "user: we deploy on Tuesdays only\nassistant: noted\nuser: and I like short answers"

    @Test
    fun `candidates are written provisional with the default source, even with review off`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(
            ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"),
            ExtractedMemory("The user prefers short answers.", "preference"),
        ))
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.write, transcript, null)
            assertEquals("ok", str(r, "status"), r.data.toString())
            assertEquals(2, r.data["extracted"]!!.jsonPrimitive.int)
            val memories = r.data["memories"]!!.jsonArray
            assertEquals(2, memories.size)
            for (m in memories) {
                val o = m.jsonObject
                assertEquals("written", o["status"]!!.jsonPrimitive.content)
                assertEquals("provisional", o["memoryStatus"]!!.jsonPrimitive.content)
                val parsed = MarkdownChunker.parse(fx.engine.read(o["path"]!!.jsonPrimitive.content)!!.text)
                assertEquals("provisional", parsed.status)
                assertEquals("extract_memories", parsed.frontmatter["source"])
            }
            assertEquals(10, fake.lastMax, "default maxMemories")

            // Provisional memories stay out of recall.
            fx.index.waitIdle()
            val hits = fx.index.search(SearchQuery("Tuesdays")).hits
            assertTrue(hits.none { it.path.startsWith("memory/") }, hits.toString())
        }
    }

    @Test
    fun `each written entry has its own reviewUrl only when a viewer is served`(): Unit = runBlocking {
        val candidates = listOf(
            ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"),
            ExtractedMemory("The user prefers short answers.", "preference"),
        )
        val base = "http://127.0.0.1:7517/"
        for (viewer in listOf(base, null)) {
            Fixture(FakeExtractor(candidates), viewer = viewer).use { fx ->
                val memories = fx.tools.extractMemories(fx.write, transcript, null).data["memories"]!!.jsonArray
                assertEquals(2, memories.size)
                for (m in memories.map { it.jsonObject }) {
                    val expected = viewer?.let { "$it#review=${m["path"]!!.jsonPrimitive.content}" }
                    assertEquals(expected, m["reviewUrl"]?.jsonPrimitive?.content, m.toString())
                }
            }
        }
    }

    @Test
    fun `the caller's source is stored, maxMemories is clamped and a restatement dedups`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "fact")))
        Fixture(fake).use { fx ->
            val r1 = fx.tools.extractMemories(fx.write, transcript, "session-42", maxMemories = 99)
            assertEquals(20, fake.lastMax)
            val path = r1.data["memories"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content
            assertEquals("session-42", MarkdownChunker.parse(fx.engine.read(path)!!.text).frontmatter["source"])

            val r2 = fx.tools.extractMemories(fx.write, transcript, "session-42", maxMemories = 0)
            assertEquals(1, fake.lastMax)
            assertEquals("deduped", r2.data["memories"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
            assertEquals(1, fx.memoryNotes().size)
        }
    }

    @Test
    fun `an extracted procedure does not retire the approved procedure for its subject`(): Unit = runBlocking {
        val v1 = "1. Run the unit tests\n2. Build the docker image\n3. Push the image to the registry"
        val v2 = "1. Run the unit tests\n2. Build the docker image with cache\n3. Push the image to the registry\n4. Restart the api pods"
        val fake = FakeExtractor(listOf(ExtractedMemory(v2, "procedure", "deploy-api")))
        Fixture(fake).use { fx ->
            val first = fx.tools.remember(fx.write, v1, "procedure", "deploy-api", null, null, null, null, null)
            val firstPath = str(first, "path")!!
            assertEquals("active", str(first, "memoryStatus"))
            fx.index.waitIdle()

            val r = fx.tools.extractMemories(fx.write, transcript, null)
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("written", m["status"]!!.jsonPrimitive.content)
            assertEquals("provisional", m["memoryStatus"]!!.jsonPrimitive.content)
            assertTrue(m["superseded"] == null, m.toString())
            assertEquals(firstPath, m["pendingSupersede"]?.jsonPrimitive?.content, m.toString())
            val extracted = MarkdownChunker.parse(fx.engine.read(m["path"]!!.jsonPrimitive.content)!!.text)
            assertEquals(firstPath, extracted.frontmatter["supersedes"], "names the version it would replace")

            val old = MarkdownChunker.parse(fx.engine.read(firstPath)!!.text)
            assertEquals("active", old.status, "the approved procedure stays live")
            assertEquals(null, old.supersededBy)
        }
    }

    @Test
    fun `an extracted UPDATE retires the active fact only when a person approves it`(): Unit = runBlocking {
        val judge = object : dev.svod.engine.memory.MemoryAdjudicator {
            override fun adjudicate(incoming: String, candidate: String, type: String) =
                dev.svod.engine.memory.MemoryAdjudicator.Verdict(dev.svod.engine.memory.Classification.UPDATE, 0.9, "stub")
        }
        val fake = FakeExtractor(listOf(ExtractedMemory("Prod DB is in eu-west-1.", "fact", "infra")))
        for (action in listOf(dev.svod.engine.memory.MemoryReview.Action.APPROVE, dev.svod.engine.memory.MemoryReview.Action.DECLINE)) {
            Fixture(fake, adjudicator = judge).use { fx ->
                val first = fx.tools.remember(fx.write, "Prod DB is in us-east-1.", "fact", "infra", null, null, null, null, null)
                val firstPath = str(first, "path")!!
                fx.index.waitIdle()
                val before = fx.engine.read(firstPath)!!

                val m = fx.tools.extractMemories(fx.write, transcript, null).data["memories"]!!.jsonArray.single().jsonObject
                assertEquals(firstPath, m["pendingSupersede"]?.jsonPrimitive?.content, m.toString())
                assertTrue(m["superseded"] == null, m.toString())
                assertEquals(before, fx.engine.read(firstPath), "the active fact stays live")

                val path = m["path"]!!.jsonPrimitive.content
                dev.svod.engine.memory.MemoryReview.apply(fx.engine, path, action, null, dev.svod.engine.core.Author("ui", "ui@svod.local"))
                val old = MarkdownChunker.parse(fx.engine.read(firstPath)!!.text)
                if (action == dev.svod.engine.memory.MemoryReview.Action.APPROVE) {
                    assertEquals("revoked", old.status)
                    assertEquals(path, old.supersededBy)
                } else {
                    assertEquals(before, fx.engine.read(firstPath))
                }
            }
        }
    }

    @Test
    fun `an extracted near copy of a declined memory is not written`(): Unit = runBlocking {
        val declined = "The nightly backup job on the storage cluster writes its archive to the cold tier"
        val copy = "The nightly backup job on the storage cluster writes its encrypted archive to the cold tier"
        val fake = FakeExtractor(listOf(ExtractedMemory(copy, "fact")))
        Fixture(fake).use { fx ->
            val first = fx.tools.remember(fx.write, declined, "fact", null, null, null, null, null, null)
            val path = str(first, "path")!!
            fx.index.waitIdle()
            dev.svod.engine.memory.MemoryReview.apply(
                fx.engine, path, dev.svod.engine.memory.MemoryReview.Action.DECLINE, null, fx.write.author,
            )
            fx.index.waitIdle()

            val r = fx.tools.extractMemories(fx.write, transcript, null)
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("true", m["declined"]?.jsonPrimitive?.content, m.toString())
            assertEquals("deduped", m["status"]!!.jsonPrimitive.content)
            assertEquals(listOf(path), fx.memoryNotes())
        }
    }

    @Test
    fun `not configured is an error and writes nothing`(): Unit = runBlocking {
        Fixture(dev.svod.engine.memory.NoneMemoryExtractor).use { fx ->
            val r = fx.tools.extractMemories(fx.write, transcript, null)
            assertTrue(r.isError)
            assertTrue("not configured" in str(r, "message")!!, r.data.toString())
            assertEquals(emptyList(), fx.memoryNotes())
        }
    }

    @Test
    fun `model failure is an internal error and writes nothing`(): Unit = runBlocking {
        Fixture(FakeExtractor(null)).use { fx ->
            val r = fx.tools.extractMemories(fx.write, transcript, null)
            assertEquals("internal_error", r.status)
            assertEquals(emptyList(), fx.memoryNotes())
        }
    }

    @Test
    fun `blank, too long and secret transcripts are refused before the model is called`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        Fixture(fake, maxTranscriptChars = 100).use { fx ->
            assertEquals("bad_request", fx.tools.extractMemories(fx.write, "   ", null).status)
            assertEquals("bad_request", fx.tools.extractMemories(fx.write, "a".repeat(101), null).status)
            val secret = "user: here is the key\n-----BEGIN RSA PRIVATE KEY-----\nMIIabc\n-----END RSA PRIVATE KEY-----"
            assertEquals("blocked", fx.tools.extractMemories(fx.write, secret, null).status)
            assertEquals(0, fake.calls, "the model never saw a refused transcript")
            assertEquals(emptyList(), fx.memoryNotes())
        }
    }

    @Test
    fun `a LangSmith run export is converted before the model sees it`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy")))
        val export = """
            {"inputs": {"messages": [[{"type": "human", "content": "we deploy on Tuesdays only"}]]},
             "outputs": {"generations": [[{"text": "noted", "message": {"type": "ai", "content": "noted"}}]]}}
        """.trimIndent()
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.write, export, null, format = "langsmith")
            assertEquals("ok", str(r, "status"), r.data.toString())
            assertEquals("user: we deploy on Tuesdays only\nassistant: noted", fake.lastTranscript)
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("provisional", m["memoryStatus"]!!.jsonPrimitive.content)
            val parsed = MarkdownChunker.parse(fx.engine.read(m["path"]!!.jsonPrimitive.content)!!.text)
            assertEquals("provisional", parsed.status)
            assertEquals("langsmith", parsed.frontmatter["source"])
        }
    }

    @Test
    fun `a run export is refused when it has secrets, cannot be read or converts too long`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        Fixture(fake, maxTranscriptChars = 200).use { fx ->
            val secret = """{"input": [{"role": "user", "content": "the key\n-----BEGIN RSA PRIVATE KEY-----\nMIIabc\n-----END RSA PRIVATE KEY-----"}], "output": "ok"}"""
            assertEquals("blocked", fx.tools.extractMemories(fx.write, secret, null, format = "braintrust").status)
            assertEquals(0, fake.calls, "the model never saw the secret")

            val unknown = fx.tools.extractMemories(fx.write, """{"input": "hi"}""", null, format = "langfuse")
            assertEquals("bad_request", unknown.status)
            val unreadable = fx.tools.extractMemories(fx.write, "not { json", null, format = "langsmith")
            assertEquals("bad_request", unreadable.status)
            assertTrue("cannot read langsmith export" in str(unreadable, "message")!!, unreadable.data.toString())

            val long = """{"input": "${"a".repeat(300)}", "output": "ok"}"""
            assertEquals("bad_request", fx.tools.extractMemories(fx.write, long, null, format = "braintrust").status)
            val huge = """{"input": "${"a".repeat(2_100)}", "output": "ok"}"""
            assertEquals("bad_request", fx.tools.extractMemories(fx.write, huge, null, format = "braintrust").status)

            assertEquals(0, fake.calls)
            assertEquals(emptyList(), fx.memoryNotes())
        }
    }

    @Test
    fun `a GitHub PR export is converted and its memories stay provisional`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy")))
        val export = """
            {"number": 5, "title": "Deploy days", "author": {"login": "alice", "is_bot": false},
             "body": "We deploy on Tuesdays only.",
             "comments": [{"author": {"login": "bot[bot]"}, "body": "coverage 90%", "createdAt": "2026-01-01T00:00:00Z"}],
             "reviews": [{"author": {"login": "bob"}, "authorAssociation": "MEMBER", "body": "agreed",
                          "state": "APPROVED", "submittedAt": "2026-01-02T00:00:00Z"}]}
        """.trimIndent()
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.write, export, null, format = "github-pr")
            assertEquals("ok", str(r, "status"), r.data.toString())
            assertEquals(
                "pull request #5: Deploy days\ndescription by alice: We deploy on Tuesdays only.\n" +
                    "review APPROVED by bob (MEMBER): agreed",
                fake.lastTranscript,
            )
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("provisional", m["memoryStatus"]!!.jsonPrimitive.content)
            val parsed = MarkdownChunker.parse(fx.engine.read(m["path"]!!.jsonPrimitive.content)!!.text)
            assertEquals("provisional", parsed.status)
            assertEquals("github-pr", parsed.frontmatter["source"])

            val unknown = fx.tools.extractMemories(fx.write, export, null, format = "gitlab")
            assertTrue("use text, langsmith, braintrust, github-pr or claude-code" in str(unknown, "message")!!, unknown.data.toString())
        }
    }

    @Test
    fun `a Claude Code session is converted and its memories stay provisional`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy")))
        val session = listOf(
            """{"type": "summary", "summary": "Deploys"}""",
            """{"type": "user", "message": {"role": "user", "content": "we deploy on Tuesdays only"}}""",
            """{"type": "assistant", "message": {"id": "m1", "role": "assistant", "content": [{"type": "text", "text": "noted"}, {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]}}""",
            """{"type": "user", "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": "ok"}]}}""",
        ).joinToString("\n")
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.write, session, null, format = "claude-code")
            assertEquals("ok", str(r, "status"), r.data.toString())
            assertEquals("user: we deploy on Tuesdays only\nassistant: noted", fake.lastTranscript)
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("provisional", m["memoryStatus"]!!.jsonPrimitive.content)
            val parsed = MarkdownChunker.parse(fx.engine.read(m["path"]!!.jsonPrimitive.content)!!.text)
            assertEquals("provisional", parsed.status)
            assertEquals("claude-code", parsed.frontmatter["source"])
        }
    }

    @Test
    fun `a Claude Code session with a secret is refused before the model`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        val session = listOf(
            """{"type": "user", "message": {"role": "user", "content": "show the key"}}""",
            """{"type": "assistant", "message": {"id": "m1", "role": "assistant", "content": [{"type": "text", "text": "here it is\nthe id is ${"AKIA" + "EXAMPLEKEY000000"}"}]}}""",
        ).joinToString("\n")
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.write, session, null, format = "claude-code")
            assertEquals("blocked", r.status, r.data.toString())
            assertEquals(0, fake.calls, "the model never saw the secret")
            assertEquals(emptyList(), fx.memoryNotes())
        }
    }

    @Test
    fun `a read-only agent is denied`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        Fixture(fake).use { fx ->
            val r = fx.tools.extractMemories(fx.read, transcript, null)
            assertEquals("denied", r.status)
            assertEquals(0, fake.calls)
            assertFalse(fx.memoryNotes().isNotEmpty())
        }
    }

    @Test
    fun `an extracted memory that leans on its conversation is flagged by the self-containment check`(): Unit = runBlocking {
        val fake = FakeExtractor(listOf(ExtractedMemory("They moved the runner yesterday", "fact", "ci")))
        Fixture(fake, selfContainmentCheck = true).use { fx ->
            val r = fx.tools.extractMemories(fx.write, transcript, null)
            val m = r.data["memories"]!!.jsonArray.single().jsonObject
            assertEquals("true", m["needsReview"]?.jsonPrimitive?.content, m.toString())
            assertEquals(2, m["selfContainment"]!!.jsonArray.size, m.toString())
        }
    }
}
