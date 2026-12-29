package dev.svod.engine

import com.sun.net.httpserver.HttpServer
import dev.svod.engine.api.ApiFixture
import dev.svod.engine.api.AppApiServer
import dev.svod.engine.api.SyncStatusDto
import dev.svod.engine.api.UserRegistry
import dev.svod.engine.api.VaultRouter
import dev.svod.engine.api.VaultView
import dev.svod.engine.core.Author
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.lifecycle.SvodConfig
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `svod-engine review`: the terminal client of the App API's Memory review queue. */
class ReviewCliTest {

    private val path = "memory/fact/x.md"
    private val bot = Author("Scribe", "scribe@agents.svod.local", agent = "scribe")

    private fun note(text: String, type: String = "fact") = "---\ntype: $type\nstatus: provisional\n---\n$text\n"

    private fun configFile(): String {
        val dir = Files.createTempDirectory("svod-review-cli-")
        val config = dir.resolve("config.json")
        Files.writeString(config, """{"vaultPath":"${dir.resolve("vault")}","embedder":{"provider":"none"}}""")
        return config.toString()
    }

    private val config by lazy { configFile() }

    private fun run(url: String, vararg args: String, apiKey: String? = null): Pair<String, Int> {
        val (lines, code) = reviewReport(listOf(config) + args + listOf("--url", url), apiKey)
        return lines.joinToString("\n") to code
    }

    private fun ApiFixture.url() = "http://127.0.0.1:$port"

    private fun ApiFixture.propose(at: String, text: String, author: Author = bot) = runBlocking {
        engine.write(at, text, null, author)
        index.waitIdle()
    }

    private fun ApiFixture.doc(at: String = path) = runBlocking { MarkdownChunker.parse(engine.read(at)!!.text) }

    private fun ApiFixture.revision(at: String = path) = runBlocking { engine.read(at)!!.revision }

    /** A server that records every request and answers each with [status] and [body]. */
    private class Fake(val status: Int = 200, val body: String = "{}") : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { exchange ->
                requests += "${exchange.requestMethod} ${exchange.requestURI}"
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private fun json(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()

    @Test
    fun `list prints the total and one line per waiting note`() = ApiFixture().use { fx ->
        fx.propose(path, note("# Staging reset\nStaging is reset on Mondays."))
        fx.propose("memory/policy/y.md", note("# Deploy rule\nDeploy on weekdays.", "policy"), Author("Maria", "maria@co"))
        val (out, code) = run(fx.url(), "list")
        assertEquals(0, code, out)
        assertTrue("2 awaiting review" in out, out)
        val x = out.lines().single { path in it }
        assertTrue("0d" in x && "scribe" in x && "fact" in x && "Staging reset" in x, x)
        val y = out.lines().single { "memory/policy/y.md" in it }
        assertTrue("Maria" in y && "policy" in y, y)
        assertFalse("reset on Mondays" in out, out)
        assertTrue("show" in out.lines().last(), out)
    }

    @Test
    fun `an empty queue says nothing awaits review`() = ApiFixture().use { fx ->
        val (out, code) = run(fx.url(), "list")
        assertEquals(0, code, out)
        assertTrue("nothing awaits review" in out, out)
    }

    @Test
    fun `show prints the whole note, its revision and the commands holding it`() = ApiFixture().use { fx ->
        val tail = "the last words after a long text"
        fx.propose(path, note("# Staging reset\n" + "Staging is reset. ".repeat(40) + "\n$tail"))
        val (out, code) = run(fx.url(), "show", path)
        assertEquals(0, code, out)
        val revision = fx.revision()
        assertTrue("revision: $revision" in out, out)
        assertTrue("| status: provisional" in out.lines(), out)
        assertTrue("| $tail" in out.lines(), out)
        for (action in listOf("approve", "decline")) {
            val line = out.lines().single { "svod-engine review" in it && " $action " in it }
            assertTrue("'$config' $action '$path' --revision '$revision' --url '${fx.url()}'" in line, line)
        }
    }

    @Test
    fun `approve and decline with the shown revision change the status`() = ApiFixture().use { fx ->
        fx.propose(path, note("first"))
        fx.propose("memory/fact/y.md", note("second"))
        val (approved, approveCode) = run(fx.url(), "approve", path, "--revision", fx.revision())
        assertEquals(0, approveCode, approved)
        assertTrue("active" in approved && "commit" in approved, approved)
        assertEquals("active", fx.doc().status)

        val (declined, declineCode) = run(
            fx.url(), "decline", "memory/fact/y.md", "--revision", fx.revision("memory/fact/y.md"), "--reason", "Not true",
        )
        assertEquals(0, declineCode, declined)
        assertEquals("revoked", fx.doc("memory/fact/y.md").status)
        assertEquals("Not true", fx.doc("memory/fact/y.md").frontmatter["review_reason"])
    }

    @Test
    fun `a note edited after show is not approved`() = ApiFixture().use { fx ->
        fx.propose(path, note("first"))
        val shown = fx.revision()
        assertEquals(0, run(fx.url(), "show", path).second)
        runBlocking { fx.engine.write(path, note("sneaked in later"), shown, bot) }
        val (out, code) = run(fx.url(), "approve", path, "--revision", shown)
        assertEquals(1, code, out)
        assertTrue("changed" in out && "show" in out && path in out, out)
        assertFalse("sneaked in later" in out, out)
        assertEquals("provisional", fx.doc().status)
    }

    @Test
    fun `approve and decline without --revision are usage errors that send nothing`() = Fake().use { fake ->
        for (action in listOf("approve", "decline")) {
            val (out, code) = run(fake.url, action, path)
            assertEquals(2, code, out)
            assertTrue("--revision" in out && "show" in out, out)
        }
        assertEquals(emptyList(), fake.requests.toList())
    }

    @Test
    fun `bad arguments are usage errors that send nothing`() = Fake().use { fake ->
        val bad = listOf(
            listOf("list", "--bogus", "x"),
            listOf("list", "--reason", "why"),
            listOf("show", path, "--reason", "why"),
            listOf("show"),
            listOf("list", "--vault", "a", "--vault", "a"),
            listOf("reopen", path),
        )
        for (args in bad) {
            val (out, code) = run(fake.url, *args.toTypedArray())
            assertEquals(2, code, "$args: $out")
        }
        assertEquals(2, reviewReport(listOf(config, "list", "--vault")).second)
        assertEquals(emptyList(), fake.requests.toList())
    }

    private val hidden = "\u001b\r\u0085\u202e\u200b"
    private val escaped = "\\u001b\\u000d\\u0085\\u202e\\u200b"
    private val kept = "Здравей 👩\u200d💻"

    @Test
    fun `hidden characters in a note come out as visible escapes`() {
        val body = "one${hidden}two\n\tindented $kept\r\nlast"
        Fake(body = """{"path":${json(path)},"revision":"abc","content":${json(body)}}""").use { fake ->
            val (out, code) = run(fake.url, "show", path)
            assertEquals(0, code, out)
            assertTrue("| one${escaped}two" in out.lines(), out)
            assertTrue("| \tindented $kept" in out.lines(), out)
            assertTrue("| last" in out.lines(), out)
            for (c in hidden) assertFalse(c in out, out)
        }
    }

    @Test
    fun `invisible characters that are not format characters are escaped and emoji selectors stay`() {
        // U+E0148 is a supplementary variation selector, U+3164 the Hangul filler.
        val body = "ok\uDB40\uDD48\u3164 \u2764\uFE0F"
        Fake(body = """{"path":${json(path)},"revision":"abc","content":${json(body)}}""").use { fake ->
            val (out, code) = run(fake.url, "show", path)
            assertEquals(0, code, out)
            assertTrue("| ok\\udb40\\udd48\\u3164 \u2764\uFE0F" in out.lines(), out)
        }
    }

    @Test
    fun `an argument the locale could not decode is refused and sends nothing`() = Fake().use { fake ->
        val (out, code) = run(fake.url, "decline", path, "--revision", "r", "--reason", "\uFFFD\uFFFD")
        assertEquals(2, code, out)
        assertTrue("LC_ALL" in out, out)
        assertEquals(emptyList(), fake.requests.toList())
    }

    @Test
    fun `a list row and a server message stay on one line with escapes`() {
        val item = """{"path":${json("a\nb.md")},"title":${json("t$hidden\n$kept")},"excerpt":"","needsReview":true,""" +
            """"revision":"r","agent":${json("bot\tx\u2028\uFEFF")}}"""
        Fake(body = """{"total":1,"items":[$item]}""").use { fake ->
            val (out, code) = run(fake.url, "list")
            assertEquals(0, code, out)
            val row = out.lines().single { "needs-review" in it }
            assertTrue("a\\u000ab.md" in row, row)
            assertTrue("t$escaped\\u000a$kept" in row, row)
            assertTrue("bot\\u0009x\\u2028\\ufeff" in row, row)
        }
        Fake(status = 422, body = """{"error":"blocked","message":${json("no$hidden\nway \uDB40\uDC41")}}""").use { fake ->
            val (out, code) = run(fake.url, "approve", path, "--revision", "r")
            assertEquals(1, code, out)
            assertTrue("no$escaped\\u000away \\udb40\\udc41" in out, out)
            assertEquals(1, out.lines().size, out)
        }
    }

    @Test
    fun `paths with shell characters are single-quoted in the printed commands`() = ApiFixture().use { fx ->
        val odd = "memory/fact/it's a \"b\"; \$(x).md"
        fx.propose(odd, note("odd"))
        val (out, code) = run(fx.url(), "show", odd)
        assertEquals(0, code, out)
        val quoted = "'memory/fact/it'\\''s a \"b\"; \$(x).md'"
        assertTrue("approve $quoted --revision" in out, out)
        assertTrue("decline $quoted --revision" in out, out)
    }

    @Test
    fun `a path with a control character gets no ready command`() {
        Fake(body = """{"path":${json("a\nb.md")},"revision":"abc","content":"x"}""").use { fake ->
            val (out, code) = run(fake.url, "show", "a\nb.md")
            assertEquals(0, code, out)
            assertTrue("path: a\\u000ab.md" in out, out)
            assertFalse("--revision" in out, out)
        }
    }

    @Test
    fun `a shared engine needs a personal key and records its person`() = ApiFixture().use { fx ->
        val secrets = Files.createTempDirectory("svod-review-keys-")
        fun user(id: String, email: String): SvodConfig.UserSettings {
            val f = secrets.resolve("$id.key")
            Files.writeString(f, "k-$id")
            return SvodConfig.UserSettings(id, id, email, "file:$f", false, listOf(SvodConfig.VaultGrant("a", "EDITOR")))
        }
        val view = object : VaultView {
            override val id = "a"
            override val name = "a"
            override val engine = fx.engine
            override val index = fx.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        val router = object : VaultRouter {
            override fun ids() = listOf("a")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null || id == "a") view else null
            override fun all() = listOf<VaultView>(view)
        }
        val users = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("a", fx.root.toString())),
            users = listOf(user("maria", "maria@co"), user("ivan", "ivan@co")),
        )
        val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false, memorySeparateReviewer = true),
            users = UserRegistry(users.toUserSpecs()),
        ).start(0)
        try {
            val url = "http://127.0.0.1:${running.port}"
            fx.propose(path, note("shared"), Author("maria", "maria@co", agent = "maria-bot"))
            val revision = fx.revision()
            for (key in listOf(null, "  ", "wrong-key", "bad\nkey")) {
                val (out, code) = run(url, "approve", path, "--revision", revision, apiKey = key)
                assertEquals(1, code, out)
                assertTrue("SVOD_API_KEY" in out, out)
                assertFalse("wrong-key" in out || "bad" in out, out)
            }
            val (own, ownCode) = run(url, "approve", path, "--revision", revision, apiKey = "k-maria")
            assertEquals(1, ownCode, own)
            assertTrue("another person must approve it" in own, own)

            val (out, code) = run(url, "approve", path, "--revision", revision, apiKey = " k-ivan\n")
            assertEquals(0, code, out)
            assertFalse("k-ivan" in out, out)
            val commit = runBlocking { fx.engine.latestCommits(listOf(path)) }[path]!!
            assertEquals("ivan@co", commit.authorEmail)
        } finally {
            running.stop()
            secrets.toFile().deleteRecursively()
        }
    }

    @Test
    fun `--vault reaches the request encoded and an unknown vault is refused`() {
        Fake(body = """{"total":0,"items":[]}""").use { fake ->
            assertEquals(0, run("${fake.url}/", "list", "--vault", "a b&c").second)
            assertEquals(listOf("GET /api/v1/memory/review?limit=500&vault=a+b%26c"), fake.requests.toList())
        }
        ApiFixture().use { fx ->
            val (out, code) = run(fx.url(), "list", "--vault", "nope")
            assertEquals(1, code, out)
            assertTrue("vault" in out, out)
        }
    }

    @Test
    fun `a superseded answer shows its message and a non-JSON body is handled`() {
        Fake(status = 409, body = """{"error":"superseded","message":"a is superseded by b"}""").use { fake ->
            val (out, code) = run(fake.url, "approve", path, "--revision", "r")
            assertEquals(1, code, out)
            assertTrue("a is superseded by b" in out, out)
        }
        Fake(status = 502, body = "<html>bad gateway</html>").use { fake ->
            val (out, code) = run(fake.url, "list")
            assertEquals(1, code, out)
            assertTrue("502" in out, out)
        }
        Fake(body = "<html>not the engine</html>").use { fake ->
            assertEquals(1, run(fake.url, "list").second)
        }
    }

    @Test
    fun `an unreachable engine says to start it and plain http off this machine is refused`() {
        val free = ServerSocket(0).use { it.localPort }
        val (down, downCode) = run("http://127.0.0.1:$free", "list")
        assertEquals(1, downCode, down)
        assertTrue("http://127.0.0.1:$free" in down && "start" in down, down)

        val bad = listOf(
            "http://192.0.2.1:7517", "http://example.com", "ftp://localhost", "http://u@localhost:1",
            "http://localhost:1?x=1", "http://localhost:1#f", "not a url",
        )
        for (url in bad) {
            val (out, code) = run(url, "list")
            assertEquals(2, code, "$url: $out")
        }
    }

    @Test
    fun `the default URL follows the config`() {
        val tls = SvodConfig.TlsSettings("keystore", "env:P", "alias", "env:P")
        fun url(host: String, secure: Boolean = false) =
            reviewBaseUrl(SvodConfig(host = host, appApiPort = 7517, appApiTls = tls.takeIf { secure }))
        assertEquals("http://127.0.0.1:7517", url("127.0.0.1"))
        assertEquals("http://127.0.0.1:7517", url("0.0.0.0"))
        assertEquals("http://127.0.0.1:7517", url("::"))
        assertEquals("http://[::1]:7517", url("::1"))
        assertEquals("https://localhost:7517", url("127.0.0.1", secure = true))
        assertEquals("https://localhost:7517", url("0.0.0.0", secure = true))
        assertEquals("https://localhost:7517", url("::", secure = true))
        assertEquals("https://[2001:db8::1]:7517", url("2001:db8::1", secure = true))
    }

    @Test
    fun `with --url the config file is not read, so a reviewer without access to it can work`() {
        val missing = Files.createTempDirectory("svod-review-noconfig-").resolve("config.json").toString()
        Fake(body = """{"total":0,"items":[]}""").use { fake ->
            val (lines, code) = reviewReport(listOf(missing, "list", "--url", fake.url))
            assertEquals(0, code, lines.joinToString("\n"))
        }
        assertEquals(2, reviewReport(listOf(missing, "list")).second)
    }

    @Test
    fun `a broken config is a usage error that quotes none of it`() {
        val broken = Files.createTempDirectory("svod-review-broken-").resolve("config.json")
        Files.writeString(broken, """{"agents":[{"token":"sva_secretvalue" """)
        val (lines, code) = reviewReport(listOf(broken.toString(), "list"))
        assertEquals(2, code)
        assertNull(lines.firstOrNull { "secretvalue" in it })
    }
}
