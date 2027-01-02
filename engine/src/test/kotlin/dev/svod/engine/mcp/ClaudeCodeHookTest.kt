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
import java.io.InputStream
import java.io.PrintStream
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `svod-engine hook session-start|session-end`, against a real MCP server and a fake extraction model. */
class ClaudeCodeHookTest {

    private class FakeExtractor(override val isActive: Boolean = true) : MemoryExtractor {
        var calls = 0
        var lastTranscript: String? = null
        override suspend fun extract(transcript: String, maxMemories: Int): List<ExtractedMemory> {
            calls++; lastTranscript = transcript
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

        fun note(path: String, type: String, body: String, status: String = "active", extra: String = "") = runBlocking {
            val more = if (extra.isEmpty()) "" else "$extra\n"
            engine.write(path, "---\ntype: $type\nstatus: $status\n$more---\n$body\n", null, Author("t", "t@example.test"))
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
        stdin: InputStream = input.byteInputStream(),
        block: ClaudeCodeHook.() -> Unit,
    ): Output {
        val out = StringWriter()
        val err = ByteArrayOutputStream()
        ClaudeCodeHook(url, token, stdin, out, PrintStream(err, true, "UTF-8"), timeout).block()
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

    private fun startInput(cwd: Path) =
        """{"session_id":"s","cwd":${json(cwd.toString())},"hook_event_name":"SessionStart"}"""

    private fun Output.headings() = out.lines().filter { it.startsWith("## ") }.map { it.substringAfter(": ") }

    private val longBody = "word ".repeat(200)

    /** A folder outside the test vault, which is itself a git repository. */
    private fun projectDir(name: String): Path =
        Files.createDirectory(Files.createTempDirectory("svod-cwd-").resolve(name))

    @Test
    fun `session-start puts the project's policy first although the type budget is exceeded`() {
        Fixture().use { fx ->
            for (i in 10..29) fx.note("memory/policy/n$i.md", "policy", "Rule number $i. $longBody")
            val own = "ZEPHYR-START " + "detail ".repeat(100) + "ZEPHYR-END"
            fx.note("memory/policy/z.md", "policy", own, extra = "subject: zephyr")
            val project = projectDir("zephyr")
            val r = run(fx.url, input = startInput(project)) { sessionStart() }
            assertEquals("memory/policy/z.md", r.headings().firstOrNull(), r.out + r.err)
            assertTrue(own.trim() in r.out, r.out)
            assertTrue(r.out.length <= 6000, "${r.out.length}")
            assertEquals("", r.err)
        }
    }

    @Test
    fun `session-start ranks the project's rules across types`() {
        Fixture().use { fx ->
            for (i in 10..29) fx.note("memory/policy/n$i.md", "policy", "Rule number $i. $longBody")
            fx.note("memory/preference/tagged.md", "preference", "Prefer short answers.", extra = "tags: [zephyr]")
            fx.note("memory/procedure/titled.md", "procedure", "Run the tests, then tag.", extra = "title: Releasing Zephyr")
            val project = projectDir("zephyr")
            val r = run(fx.url, input = startInput(project)) { sessionStart() }
            assertEquals(
                listOf("memory/preference/tagged.md", "memory/procedure/titled.md", "memory/policy/n10.md"),
                r.headings().take(3), r.out + r.err,
            )
            assertTrue(r.out.length <= 6000, "${r.out.length}")
        }
    }

    @Test
    fun `session-start names the project after the repository folder, else the cwd folder`() {
        val temp = Files.createTempDirectory("svod-cwd-")
        Fixture().use { fx ->
            fx.note("memory/policy/a.md", "policy", "Unrelated rule.")
            fx.note("memory/policy/b.md", "policy", "Rule of the subfolder.", extra = "subject: server")
            fx.note("memory/policy/c.md", "policy", "Rule of the repository.", extra = "subject: zephyr")
            fun first(cwd: Path) = run(fx.url, input = startInput(cwd)) { sessionStart() }.headings().firstOrNull()

            val repo = Files.createDirectories(temp.resolve("zephyr"))
            Files.createDirectory(repo.resolve(".git"))
            assertEquals("memory/policy/c.md", first(Files.createDirectories(repo.resolve("app").resolve("server"))))

            // A worktree has a .git file, not a folder.
            val worktree = Files.createDirectories(temp.resolve("server"))
            Files.writeString(worktree.resolve(".git"), "gitdir: elsewhere\n")
            assertEquals("memory/policy/b.md", first(Files.createDirectories(worktree.resolve("zephyr"))))

            assertEquals("memory/policy/b.md", first(Files.createDirectories(temp.resolve("plain").resolve("server"))))
        }
    }

    @Test
    fun `session-start without a usable cwd or a matching rule prints what it prints without input`() {
        Fixture().use { fx ->
            fx.note("memory/policy/a.md", "policy", "Unrelated rule.")
            fx.note("memory/policy/b.md", "policy", "Rule of the repository.", extra = "subject: zephyr")
            val plain = run(fx.url) { sessionStart() }.out
            val unknown = projectDir("quartz")
            val inputs = listOf(
                "not json",
                "[]",
                """{"cwd":"/tmp/zephyr","pad":"${"x".repeat(2 * 1024 * 1024)}"}""",
                """{"session_id":"s"}""",
                """{"cwd":7}""",
                """{"cwd":null}""",
                """{"cwd":{"path":"zephyr"}}""",
                """{"cwd":"   "}""",
                """{"cwd":"/"}""",
                """{"cwd":"\u0000zephyr"}""",
                startInput(unknown),
            )
            for (input in inputs) {
                val r = run(fx.url, input = input) { sessionStart() }
                assertEquals(plain, r.out, input.take(80))
                assertEquals("", r.err, input.take(80))
            }
        }
    }

    @Test
    fun `session-start does not wait for an input that never ends`() {
        Fixture().use { fx ->
            fx.note("memory/policy/a.md", "policy", "Deploy on Tuesdays only.")
            val release = CountDownLatch(1)
            val endless = object : InputStream() {
                override fun read(): Int {
                    release.await()
                    return -1
                }
            }
            try {
                val started = System.nanoTime()
                val r = run(fx.url, stdin = endless) { sessionStart() }
                val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                assertTrue("Deploy on Tuesdays only." in r.out, r.out + r.err)
                assertEquals("", r.err)
                assertTrue(seconds < 20, "$seconds s")
            } finally {
                release.countDown()
            }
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
