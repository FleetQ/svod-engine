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
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `svod-engine hook session-start|session-end`, against a real MCP server and a fake extraction model. */
class ClaudeCodeHookTest {

    private class FakeExtractor(
        override val isActive: Boolean = true,
        /** When set, [extract] answers only after it is counted down. */
        private val release: CountDownLatch? = null,
    ) : MemoryExtractor {
        var calls = 0
        var lastTranscript: String? = null
        override suspend fun extract(transcript: String, maxMemories: Int): List<ExtractedMemory> {
            calls++; lastTranscript = transcript
            release?.await(120, TimeUnit.SECONDS)
            return listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"))
        }
    }

    private class Fixture(val extractor: FakeExtractor = FakeExtractor()) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-hook-")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope, SecretScanner(enabled = false))
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        private val registry = AgentRegistry(listOf(WRITE_AGENT, READ_AGENT))
        private val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(),
            requireReview = false, extractor = extractor,
        )

        init { engine.onCommit { index.onCommit(it) } }

        private val server = SvodMcpServer(tools, registry, requireReview = false).start(0)
        val url = "http://127.0.0.1:${server.port}/mcp"

        fun note(path: String, type: String, body: String, status: String = "active") = runBlocking {
            engine.write(path, "---\ntype: $type\nstatus: $status\n---\n$body\n", null, Author("t", "t@example.test"))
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
        timeout: Duration = Duration.ofSeconds(30),
        block: ClaudeCodeHook.() -> Unit,
    ): Output {
        val out = StringWriter()
        val err = ByteArrayOutputStream()
        ClaudeCodeHook(url, token, input.byteInputStream(), out, PrintStream(err, true, "UTF-8"), timeout).block()
        return Output(out.toString(), err.toString("UTF-8"))
    }

    private fun json(s: String) = JsonPrimitive(s).toString()

    private fun user(text: String) = """{"type":"user","uuid":"u","message":{"role":"user","content":${json(text)}}}"""

    private fun assistant(text: String, id: String) =
        """{"type":"assistant","message":{"id":"$id","role":"assistant","content":[{"type":"text","text":${json(text)}}]}}"""

    private fun toolResult(output: String) =
        """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t","content":${json(output)}}]},"toolUseResult":${json(output)}}"""

    private fun hookInput(transcript: Path) = """{"session_id":"s","transcript_path":${json(transcript.toString())},"hook_event_name":"SessionEnd"}"""

    private fun transcriptFile(dir: Path, vararg lines: String): Path =
        Files.writeString(Files.createTempFile(dir, "session-", ".jsonl"), lines.joinToString("\n"))

    @Test
    fun `session-start prints the active rules without frontmatter, also for a read-only agent`() {
        Fixture().use { fx ->
            fx.note("memory/policy/a.md", "policy", "Deploy on Tuesdays only.")
            fx.note("memory/preference/b.md", "preference", "Prefer short answers.")
            fx.note("memory/procedure/c.md", "procedure", "Run the tests, then tag.")
            fx.note("memory/policy/p.md", "policy", "PROVISIONAL-RULE", status = "provisional")
            fx.note("memory/policy/r.md", "policy", "REVOKED-RULE", status = "revoked")
            for (token in listOf("write-token", "read-token")) {
                val r = run(fx.url, token) { sessionStart() }
                for (expected in listOf("Deploy on Tuesdays only.", "Prefer short answers.", "Run the tests, then tag.", "memory/policy/a.md", "procedure")) {
                    assertTrue(expected in r.out, "$expected missing: ${r.out} / ${r.err}")
                }
                assertFalse("status:" in r.out || "---" in r.out, r.out)
                assertFalse("PROVISIONAL-RULE" in r.out || "REVOKED-RULE" in r.out, r.out)
                assertFalse("approved" in r.out.lowercase(), r.out)
            }
        }
    }

    @Test
    fun `session-start prints nothing for an empty vault`() {
        Fixture().use { fx ->
            val r = run(fx.url) { sessionStart() }
            assertEquals("", r.out, r.err)
        }
    }

    @Test
    fun `session-start stays within the size cap and says what was left out`() {
        Fixture().use { fx ->
            for (i in 1..40) fx.note("memory/policy/n$i.md", "policy", "Rule number $i. " + "word ".repeat(80))
            val r = run(fx.url) { sessionStart() }
            assertTrue(r.out.length <= 6000, "${r.out.length}")
            assertTrue("left out" in r.out && "context_pack" in r.out, r.out)
        }
    }

    @Test
    fun `session-start cuts one rule larger than the cap`() {
        Fixture().use { fx ->
            fx.note("memory/policy/big.md", "policy", "BIG-START " + "word ".repeat(3000))
            val r = run(fx.url) { sessionStart() }
            assertTrue(r.out.length <= 6000, "${r.out.length}")
            assertTrue("BIG-START" in r.out && "cut" in r.out && "context_pack" in r.out, r.out)
        }
    }

    @Test
    fun `session-end stores provisional memories that stay out of search and session-start`() {
        Fixture().use { fx ->
            val file = transcriptFile(fx.root.resolve(".svod"), user("we deploy on Tuesdays only"), assistant("noted", "m1"))
            val r = run(fx.url, input = hookInput(file)) { sessionEnd() }
            assertEquals("", r.out)
            assertEquals(1, fx.extractor.calls, r.err)
            assertEquals("user: we deploy on Tuesdays only\nassistant: noted", fx.extractor.lastTranscript)
            val path = fx.memoryNotes().single()
            val doc = MarkdownChunker.parse(runBlocking { fx.engine.read(path) }!!.text)
            assertEquals("provisional", doc.status)
            assertEquals("claude-code", doc.frontmatter["source"])
            fx.index.waitIdle()
            assertTrue(fx.index.search(SearchQuery("Tuesdays")).hits.none { it.path == path })
            assertEquals("", run(fx.url) { sessionStart() }.out)
            assertTrue("1 memory" in r.err, r.err)
        }
    }

    /**
     * Runs `svod-engine` in its own JVM with [input] on stdin; the exit code, stdout and stderr. Both streams are
     * read to their end, so a background process that kept one open would fail the bounded wait.
     */
    private fun runCli(dir: Path, input: String, env: Map<String, String>, vararg args: String): Triple<Int, String, String> {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "dev.svod.engine.MainKt") + args).apply {
            environment()["CLASSPATH"] = System.getProperty("java.class.path")
            environment()["SVOD_LOG_DIR"] = dir.resolve("logs").toString()
            listOf("SVOD_TOKEN", "SVOD_AGENT_TOKEN", "SVOD_MCP_URL").forEach { environment().remove(it) }
            environment().putAll(env)
        }.start()
        try {
            val out = CompletableFuture.supplyAsync { process.inputStream.readBytes().decodeToString() }
            val err = CompletableFuture.supplyAsync { process.errorStream.readBytes().decodeToString() }
            process.outputStream.use { it.write(input.toByteArray()) }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "svod-engine ${args.joinToString(" ")} did not exit")
            return Triple(process.exitValue(), out.get(30, TimeUnit.SECONDS), err.get(30, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
        }
    }

    private fun waitForLog(log: Path, expected: String): String {
        val deadline = System.currentTimeMillis() + 60_000
        fun text() = if (Files.exists(log)) Files.readString(log) else ""
        while (expected !in text() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue(expected in text(), "expected '$expected' in the log: ${text()}")
        return text()
    }

    @Test
    fun `session-end --background returns while extraction runs and logs the result`() {
        val release = CountDownLatch(1)
        Fixture(FakeExtractor(release = release)).use { fx ->
            try {
                val dir = fx.root.resolve(".svod")
                val log = dir.resolve("new-folder").resolve("hook.log")
                val file = transcriptFile(dir, user("we deploy on Tuesdays only"), assistant("noted", "m1"))
                val env = mapOf("SVOD_TOKEN" to "write-token", "SVOD_HOOK_LOG" to log.toString())
                val (code, out, err) = runCli(dir, hookInput(file), env, "hook", "session-end", "--background", "--url", fx.url)
                assertEquals(0, code, err)
                assertEquals("", out)
                assertTrue(fx.memoryNotes().isEmpty(), "extraction should still be blocked")
                release.countDown()
                waitForLog(log, "1 memory candidate(s), 1 written")
                val path = fx.memoryNotes().single()
                assertEquals("provisional", MarkdownChunker.parse(runBlocking { fx.engine.read(path) }!!.text).status)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `session-end --background reports a missing token and a bad url in the log`() {
        val dir = Files.createTempDirectory("svod-hook-bg-")
        try {
            val log = dir.resolve("hook.log")
            val env = mapOf("SVOD_HOOK_LOG" to log.toString())
            val (code, out, err) = runCli(dir, "{}", env, "hook", "session-end", "--background")
            assertEquals(0, code, err)
            assertEquals("", out)
            waitForLog(log, "neither SVOD_TOKEN nor SVOD_AGENT_TOKEN is set")
            val (badCode, badOut, badErr) = runCli(dir, "{}", env, "hook", "session-end", "--url", "ftp://x", "--background")
            assertEquals(0, badCode, badErr)
            assertEquals("", badOut)
            waitForLog(log, "not an http(s) URL")
            // A log that cannot be opened does not stop the hook.
            val unwritable = mapOf("SVOD_HOOK_LOG" to "/dev/null/no/log")
            assertEquals(0, runCli(dir, "{}", unwritable, "hook", "session-end", "--background").first)
        } finally {
            Thread.sleep(500) // let the background process finish before its folder goes away
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `session-end does not send a session holding a secret`() {
        Fixture().use { fx ->
            val secret = "AKIA" + "IOSFODNN7EXAMPLE"
            val file = transcriptFile(fx.root.resolve(".svod"), user("the key is $secret"), assistant("noted", "m1"))
            val r = run(fx.url, input = hookInput(file)) { sessionEnd() }
            assertEquals(0, fx.extractor.calls)
            assertTrue(fx.memoryNotes().isEmpty())
            assertTrue("aws-access-key-id" in r.err, r.err)
            assertFalse(secret in r.err || secret in r.out, r.err)
        }
    }

    @Test
    fun `session-end sends only the newest whole messages of a large transcript, without tool output`() {
        Fixture().use { fx ->
            val lines = mutableListOf<String>()
            repeat(30) { lines += toolResult("TOOL-OUTPUT " + "z".repeat(50_000)) }
            repeat(5000) { lines += user("a") }
            lines += assistant("first chunk", "m1")
            lines += """{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","name":"Bash","input":{"command":"TOOL-INPUT"}}]}}"""
            lines += assistant("second chunk", "m1")
            lines += user("OVERSIZED " + "y".repeat(30_000))
            lines += """{"type":"user","isMeta":true,"message":{"role":"user","content":"META-LINE"}}"""
            lines += user("the newest message")
            lines += """{"type":"user","message":{"role":"us"""
            val file = transcriptFile(fx.root.resolve(".svod"), *lines.toTypedArray())
            assertTrue(Files.size(file) > 2_000_000)
            val r = run(fx.url, input = hookInput(file)) { sessionEnd() }
            assertEquals(1, fx.extractor.calls, r.err)
            val sent = fx.extractor.lastTranscript!!
            assertTrue(sent.length <= 20_000, "${sent.length}")
            assertTrue(sent.endsWith("assistant: first chunk\n  second chunk\nuser: the newest message"), sent.takeLast(200))
            assertTrue(sent.lines().first() == "user: a", sent.take(50))
            assertFalse(listOf("TOOL-OUTPUT", "TOOL-INPUT", "OVERSIZED", "META-LINE").any { it in sent })
            assertTrue("left out" in r.err, r.err)
        }
    }

    @Test
    fun `runtime failures print one stderr line and never throw`() {
        val closed = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val dead = "http://127.0.0.1:$closed/mcp"
        Fixture().use { fx ->
            fx.note("memory/policy/a.md", "policy", "Deploy on Tuesdays only.")
            val good = hookInput(transcriptFile(fx.root.resolve(".svod"), user("hello")))
            fun failed(r: Output, expected: String) {
                assertEquals("", r.out, r.err)
                assertEquals(1, r.err.trim().lines().size, r.err)
                assertTrue(expected in r.err, "expected '$expected' in: ${r.err}")
            }
            failed(run(dead) { sessionStart() }, "svod-engine hook")
            failed(run(dead, input = good) { sessionEnd() }, "svod-engine hook")
            failed(run(fx.url, "wrong-token") { sessionStart() }, "401")
            failed(run(fx.url, "read-token", good) { sessionEnd() }, "svod-engine hook")
            failed(run(fx.url, input = "not json") { sessionEnd() }, "hook input")
            failed(run(fx.url, input = """{"session_id":"s"}""") { sessionEnd() }, "transcript_path")
            failed(run(fx.url, input = hookInput(fx.root.resolve("missing.jsonl"))) { sessionEnd() }, "not a file")
            failed(run(fx.url, input = hookInput(fx.root)) { sessionEnd() }, "not a file")
            failed(run(fx.url, input = "x".repeat(2 * 1024 * 1024)) { sessionEnd() }, "hook input")
            assertEquals(0, fx.extractor.calls)
        }
    }

    @Test
    fun `extraction that is not configured is reported and saves nothing`() {
        Fixture(FakeExtractor(isActive = false)).use { fx ->
            val input = hookInput(transcriptFile(fx.root.resolve(".svod"), user("hello")))
            val r = run(fx.url, input = input) { sessionEnd() }
            assertTrue("memory.extractionProvider" in r.err && "nothing was saved" in r.err, r.err)
            assertTrue(fx.memoryNotes().isEmpty())
        }
    }

    @Test
    fun `an engine that never answers times out and gets no further calls`() {
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { silent ->
            var accepted = 0
            val open = mutableListOf<java.net.Socket>()
            val acceptor = Thread {
                runCatching { while (true) { open += silent.accept(); accepted++ } }
            }.apply { isDaemon = true; start() }
            val r = run("http://127.0.0.1:${silent.localPort}/mcp", timeout = Duration.ofSeconds(1)) { sessionStart() }
            assertEquals("", r.out)
            assertTrue("timed out" in r.err, r.err)
            assertEquals(1, r.err.trim().lines().size, r.err)
            silent.close()
            acceptor.join(5000)
            open.forEach { runCatching { it.close() } }
            assertEquals(1, accepted)
        }
    }
}
