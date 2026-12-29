package dev.svod.engine.mcp

import dev.svod.engine.core.Author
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
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `svod-engine hook session-start|session-end`: the Claude Code hooks, against a real MCP server. */
class ClaudeCodeHookTest {

    private class FakeExtractor(
        var result: List<ExtractedMemory>? = emptyList(),
        override val isActive: Boolean = true,
    ) : MemoryExtractor {
        var calls = 0
        var lastTranscript: String? = null
        override suspend fun extract(transcript: String, maxMemories: Int): List<ExtractedMemory>? {
            calls++; lastTranscript = transcript
            return result
        }
    }

    private class Fixture(val extractor: FakeExtractor = FakeExtractor(), scanSecrets: Boolean = true) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-hook-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope, SecretScanner(enabled = scanSecrets))
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT, READ_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(),
            requireReview = false, extractor = extractor,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val server = SvodMcpServer(tools, registry).start(0)
        val url get() = "http://127.0.0.1:${server.port}/mcp"

        fun seed(vararg notes: Pair<String, String>) = runBlocking {
            val files = notes.toMap()
            engine.writeGuarded(files, files.keys.associateWith { null }, Author("ui", "ui@svod.local"), "seed")
            index.waitIdle()
        }

        fun memoryNotes() = runBlocking { engine.list().filter { it.startsWith("memory/") } }

        override fun close() { server.stop(); index.close(); engine.close() }
    }

    private class Output(val out: String, val err: String)

    private fun run(
        url: String,
        token: String = "write-token",
        input: String = "",
        timeout: Duration? = Duration.ofSeconds(30),
        limits: ClaudeCodeHook.Limits = ClaudeCodeHook.Limits(),
        event: ClaudeCodeHook.() -> Unit,
    ): Output {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        ClaudeCodeHook(
            url, token, ByteArrayInputStream(input.toByteArray()),
            PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), timeout, limits,
        ).event()
        return Output(out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun rule(type: String, body: String, status: String? = null) =
        "---\ntype: $type\n" + (status?.let { "status: $it\n" } ?: "") + "subject: s\n---\n$body\n"

    private fun line(type: String, text: String, id: String? = null) = buildJsonObject {
        put("type", type)
        put("uuid", "u")
        putJsonObject("message") {
            if (id != null) put("id", id)
            put("role", type)
            putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
        }
    }.toString()

    private fun toolResult(text: String) = buildJsonObject {
        put("type", "user")
        putJsonObject("message") {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject { put("type", "tool_result"); put("content", text) }
            }
        }
        put("toolUseResult", text)
    }.toString()

    private fun session(vararg lines: String): Path =
        Files.createTempFile("svod-session-", ".jsonl").also { Files.writeString(it, lines.joinToString("\n") + "\n") }

    private fun hookInput(transcript: Path) = buildJsonObject {
        put("session_id", "abc")
        put("transcript_path", transcript.toString())
        put("hook_event_name", "SessionEnd")
    }.toString()

    private val simpleSession get() = session(line("user", "we deploy on Tuesdays only"), line("assistant", "noted"))

    // ---- session-start ----

    @Test
    fun `session-start prints active rule bodies without frontmatter, also for a read-only agent`() {
        Fixture().use { fx ->
            fx.seed(
                "rules/p.md" to rule("policy", "Deploy on Tuesdays only."),
                "rules/pref.md" to rule("preference", "Answer briefly."),
                "rules/proc.md" to rule("procedure", "Run the tests first."),
                "rules/prov.md" to rule("policy", "PROVISIONAL-RULE", "provisional"),
                "rules/rev.md" to rule("policy", "REVOKED-RULE", "revoked"),
                "rules/fact.md" to rule("fact", "A-FACT"),
            )
            for (token in listOf("write-token", "read-token")) {
                val r = run(fx.url, token) { sessionStart() }
                for (expected in listOf("Deploy on Tuesdays only.", "Answer briefly.", "Run the tests first.", "rules/p.md",
                    "policy", "preference", "procedure", "active")) {
                    assertTrue(expected in r.out, "$expected missing: ${r.out} / ${r.err}")
                }
                for (hidden in listOf("PROVISIONAL-RULE", "REVOKED-RULE", "A-FACT", "subject: s", "---")) {
                    assertFalse(hidden in r.out, "$hidden printed: ${r.out}")
                }
            }
        }
    }

    @Test
    fun `session-start prints nothing for a vault without rules`() {
        Fixture().use { fx ->
            val r = run(fx.url) { sessionStart() }
            assertEquals("", r.out, r.err)
        }
    }

    @Test
    fun `session-start keeps to the size cap with many rules`() {
        Fixture().use { fx ->
            fx.seed(*(1..40).map { "rules/p$it.md" to rule("policy", "Rule $it. " + "word ".repeat(80)) }.toTypedArray())
            val r = run(fx.url) { sessionStart() }
            assertTrue(r.out.length <= 6000, "${r.out.length}")
            assertTrue("Rule " in r.out, r.out)
            assertTrue("left out" in r.out && "context_pack" in r.out, r.out)
        }
    }

    @Test
    fun `session-start cuts one rule larger than the cap`() {
        Fixture().use { fx ->
            fx.seed("rules/big.md" to rule("policy", "BEGINNING " + "word ".repeat(5000)))
            val r = run(fx.url) { sessionStart() }
            assertTrue(r.out.length <= 6000, "${r.out.length}")
            assertTrue("BEGINNING" in r.out, r.out)
            assertTrue("cut" in r.out && "context_pack" in r.out, r.out)
        }
    }

    // ---- session-end ----

    @Test
    fun `session-end stores provisional memories that recall and the next session do not see`() {
        val fake = FakeExtractor(listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy")))
        Fixture(fake).use { fx ->
            val r = run(fx.url, input = hookInput(simpleSession)) { sessionEnd() }
            assertEquals("", r.out)
            assertEquals(1, fake.calls, r.err)
            assertEquals("user: we deploy on Tuesdays only\nassistant: noted", fake.lastTranscript)
            val note = runBlocking { MarkdownChunker.parse(fx.engine.read(fx.memoryNotes().single())!!.text) }
            assertEquals("provisional", note.status)
            assertEquals("claude-code", note.frontmatter["source"])
            assertTrue("1 written" in r.err, r.err)

            runBlocking {
                fx.index.waitIdle()
                assertTrue(fx.index.search(SearchQuery("Tuesdays")).hits.none { it.path.startsWith("memory/") })
            }
            val next = run(fx.url) { sessionStart() }
            assertFalse("Tuesdays" in next.out, next.out)
        }
    }

    @Test
    fun `a session holding a secret is not sent even when the engine does not scan`() {
        val secret = "AKIA" + "ABCDEFGHIJKLMNOP"
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        Fixture(fake, scanSecrets = false).use { fx ->
            val r = run(fx.url, input = hookInput(session(line("user", "the key is $secret")))) { sessionEnd() }
            assertEquals(0, fake.calls)
            assertTrue(fx.memoryNotes().isEmpty())
            assertTrue("aws-access-key-id" in r.err, r.err)
            assertFalse(secret in r.err, r.err)
        }
    }

    @Test
    fun `a large session is cut to the newest whole messages without tool output`() {
        val fake = FakeExtractor()
        Fixture(fake).use { fx ->
            val lines = ArrayList<String>()
            repeat(20) { lines += toolResult("TOOL-OUTPUT " + "x".repeat(200_000)) }
            repeat(5000) { lines += line("user", "short $it") }
            lines += line("assistant", "OVERSIZED " + "y".repeat(30_000))
            lines += line("assistant", "first chunk", "m1")
            lines += toolResult("TOOL-OUTPUT")
            lines += line("assistant", "second chunk", "m1")
            lines += line("user", "<bash-stdout>TOOL-OUTPUT</bash-stdout>")
            lines += line("user", "newest question")
            lines += """{"type":"user","message":{"role":"user","cont"""
            val r = run(fx.url, input = hookInput(session(*lines.toTypedArray()))) { sessionEnd() }
            assertEquals(1, fake.calls, r.err)
            val sent = fake.lastTranscript!!
            assertTrue(sent.length <= 20_000, "${sent.length}")
            assertTrue(sent.endsWith("user: short 4999\nassistant: first chunk\n  second chunk\nuser: newest question"), sent.takeLast(200))
            assertTrue(sent.startsWith("user: short "), sent.take(100))
            assertFalse("TOOL-OUTPUT" in sent || "OVERSIZED" in sent)
            assertTrue("left out" in r.err, r.err)
        }
    }

    @Test
    fun `the transcript limit can be lowered`() {
        val fake = FakeExtractor()
        Fixture(fake).use { fx ->
            val input = hookInput(session(line("user", "a".repeat(80)), line("user", "b".repeat(80))))
            val r = run(fx.url, input = input, limits = ClaudeCodeHook.Limits(maxTranscriptChars = 100)) { sessionEnd() }
            assertEquals("user: " + "b".repeat(80), fake.lastTranscript, r.err)
        }
    }

    // ---- failures ----

    private fun assertFailure(r: Output, expected: String) {
        assertEquals("", r.out)
        assertEquals(1, r.err.trim().lines().size, r.err)
        assertTrue(expected in r.err, r.err)
    }

    @Test
    fun `an unreachable engine is reported on stderr`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val url = "http://127.0.0.1:$port/mcp"
        assertFailure(run(url) { sessionStart() }, "svod-engine hook session-start")
        assertFailure(run(url, input = hookInput(simpleSession)) { sessionEnd() }, "svod-engine hook session-end")
    }

    @Test
    fun `an engine that never answers times out and is not called again`() {
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { silent ->
            val accepted = CopyOnWriteArrayList<Socket>()
            thread(isDaemon = true) { runCatching { while (true) accepted += silent.accept() } }
            val r = run("http://127.0.0.1:${silent.localPort}/mcp", timeout = Duration.ofMillis(300)) { sessionStart() }
            assertFailure(r, "timed out")
            Thread.sleep(300)
            assertEquals(1, accepted.size)
            accepted.forEach { it.close() }
        }
    }

    @Test
    fun `refusals are reported on stderr`() {
        val fake = FakeExtractor(listOf(ExtractedMemory("x", "fact")))
        Fixture(fake).use { fx ->
            assertFailure(run(fx.url, "wrong-token") { sessionStart() }, "401")
            assertFailure(run(fx.url, "wrong-token", hookInput(simpleSession)) { sessionEnd() }, "401")
            assertFailure(run(fx.url, "read-token", hookInput(simpleSession)) { sessionEnd() }, "extract_memories")
            assertEquals(0, fake.calls)
        }
        Fixture(FakeExtractor(isActive = false)).use { fx ->
            val r = run(fx.url, input = hookInput(simpleSession)) { sessionEnd() }
            assertFailure(r, "memory.extractionProvider")
            assertTrue("nothing was saved" in r.err, r.err)
        }
    }

    @Test
    fun `bad hook input is reported on stderr`() {
        val fake = FakeExtractor()
        Fixture(fake).use { fx ->
            for (input in listOf("", "not json PRIVATE-TEXT", "[]", "{}", """{"transcript_path":"/no/such/file"}""",
                """{"transcript_path":"${fx.root}"}""", " ".repeat((1 shl 20) + 1))) {
                val r = run(fx.url, input = input) { sessionEnd() }
                assertFailure(r, "svod-engine hook session-end")
                assertFalse("PRIVATE-TEXT" in r.err, r.err)
            }
            val empty = run(fx.url, input = hookInput(session(toolResult("x")))) { sessionEnd() }
            assertFailure(empty, "nothing to send")
            assertEquals(0, fake.calls)
        }
    }

    @Test
    fun `a token the HTTP client refuses is not echoed`() {
        val r = run("http://127.0.0.1:1/mcp", token = "bad\ntoken-value") { sessionStart() }
        assertEquals("", r.out)
        assertFalse("token-value" in r.err, r.err)
        assertTrue("svod-engine hook session-start" in r.err, r.err)
    }
}
