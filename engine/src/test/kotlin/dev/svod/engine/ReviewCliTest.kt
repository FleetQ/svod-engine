package dev.svod.engine

import com.sun.net.httpserver.HttpServer
import dev.svod.engine.api.ApiFixture
import dev.svod.engine.api.AppApiServer
import dev.svod.engine.api.SyncStatusDto
import dev.svod.engine.api.UserRegistry
import dev.svod.engine.api.VaultRouter
import dev.svod.engine.api.VaultView
import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `svod-engine review`: a terminal client of the running engine's Memory review API. */
class ReviewCliTest {

    private val bot = Author("Scribe", "scribe@agents.svod.local", agent = "scribe")
    private val path = "memory/fact/x.md"

    private fun note(body: String) = "---\ntype: fact\nstatus: provisional\n---\n$body"

    private fun review(port: Int, vararg args: String, key: String? = null): Pair<List<String>, Int> =
        reviewReport(listOf("c.json") + args, key) { SvodConfig(appApiPort = port) }

    private fun Pair<List<String>, Int>.text() = first.joinToString("\n")

    private fun ApiFixture.seed(text: String, at: String = path) = runBlocking {
        val o = engine.write(at, text, engine.read(at)?.revision, bot)
        assertTrue(o is WriteOutcome.Success, "$o")
        index.waitIdle()
    }

    private fun ApiFixture.doc(at: String = path) = runBlocking { MarkdownChunker.parse(engine.read(at)!!.text) }

    private fun ApiFixture.revision(at: String = path) = runBlocking { engine.read(at)!!.revision }

    /** A stand-in engine that records each request and always answers [status] with [body]. */
    private class Stub(var status: Int = 200, var body: String = "{}") : AutoCloseable {
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                requests += "${x.requestMethod} ${x.requestURI.toASCIIString()}"
                val bytes = body.toByteArray()
                x.sendResponseHeaders(status, bytes.size.toLong())
                x.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val port: Int get() = server.address.port
        override fun close() = server.stop(0)
    }

    @Test
    fun `list prints the total and one line per waiting note`() {
        ApiFixture().use { fx ->
            val empty = review(fx.port, "list")
            assertEquals(0, empty.second, empty.text())
            assertTrue("nothing awaits review" in empty.text(), empty.text())

            fx.seed(note("First fact."))
            fx.seed(note("Second fact."), "memory/fact/y.md")
            val r = review(fx.port, "list")
            assertEquals(0, r.second, r.text())
            assertTrue("2 awaiting review, 2 shown" in r.first.first(), r.text())
            for (p in listOf(path, "memory/fact/y.md")) {
                val line = r.first.single { p in it && "show" !in it }
                assertTrue("0d" in line && "scribe" in line && "fact" in line, line)
            }
            assertTrue(" show " in r.first.last(), r.text())
        }
    }

    @Test
    fun `show prints the whole note, its revision and commands holding it`() {
        ApiFixture().use { fx ->
            val body = "a".repeat(300) + "\nthe very end\napprove: not a real line\n"
            fx.seed(note(body))
            val r = review(fx.port, "show", path)
            assertEquals(0, r.second, r.text())
            val rev = fx.revision()
            assertTrue("revision: $rev" in r.first, r.text())
            for (line in listOf("| ---", "| type: fact", "| status: provisional", "| the very end", "| approve: not a real line")) {
                assertTrue(line in r.first, r.text())
            }
            assertTrue("| " + "a".repeat(300) in r.first, r.text())
            assertTrue("approve: svod-engine review 'c.json' approve '$path' --revision '$rev'" in r.first, r.text())
            assertTrue("decline: svod-engine review 'c.json' decline '$path' --revision '$rev'" in r.first, r.text())
        }
    }

    @Test
    fun `approve and decline with the shown revision change the status`() {
        ApiFixture().use { fx ->
            fx.seed(note("First fact."))
            fx.seed(note("Second fact."), "memory/fact/y.md")

            val ok = review(fx.port, "approve", path, "--revision", fx.revision())
            assertEquals(0, ok.second, ok.text())
            assertTrue("active" in ok.text() && "commit" in ok.text(), ok.text())
            assertEquals("active", fx.doc().status)

            val no = review(fx.port, "decline", "memory/fact/y.md", "--revision", fx.revision("memory/fact/y.md"), "--reason", "- out of date")
            assertEquals(0, no.second, no.text())
            assertEquals("revoked", fx.doc("memory/fact/y.md").status)
            assertEquals("- out of date", fx.doc("memory/fact/y.md").frontmatter["review_reason"])
        }
    }

    @Test
    fun `a path with a leading slash is sent and printed in its vault form`() {
        ApiFixture().use { fx ->
            val old = "memory/procedure/v1.md"
            val new = "memory/procedure/v2.md"
            fx.seed("---\ntype: procedure\nstatus: active\n---\nOld steps.\n", old)
            fx.seed("---\ntype: procedure\nstatus: provisional\nsupersedes: $old\n---\nNew steps.\n", new)

            val shown = review(fx.port, "show", "/$new")
            assertEquals(0, shown.second, shown.text())
            assertTrue(shown.first.any { it.startsWith("approve: ") && " approve '$new' " in it }, shown.text())

            val ok = review(fx.port, "approve", "/$new", "--revision", fx.revision(new))
            assertEquals(0, ok.second, ok.text())
            assertEquals("active", fx.doc(new).status)
            assertEquals(new, fx.doc(old).supersededBy)

            assertEquals(2, review(fx.port, "show", "../outside.md").second)
        }
    }

    @Test
    fun `a note edited after show is not approved and its new text is not dumped`() {
        ApiFixture().use { fx ->
            fx.seed(note("First text."))
            val shown = fx.revision()
            assertEquals(0, review(fx.port, "show", path).second)
            fx.seed(note("Unseen replacement text."))

            val r = review(fx.port, "approve", path, "--revision", shown)
            assertEquals(1, r.second, r.text())
            assertTrue(path in r.text() && " show " in r.text() && "changed" in r.text(), r.text())
            assertFalse("Unseen replacement" in r.text(), r.text())
            assertEquals("provisional", fx.doc().status)
        }
    }

    @Test
    fun `approve or decline without a revision is a usage error that sends nothing`() {
        Stub().use { stub ->
            for (action in listOf("approve", "decline")) {
                val r = review(stub.port, action, path)
                assertEquals(2, r.second, r.text())
                assertTrue(" show " in r.text(), r.text())
            }
            val bad = listOf(
                arrayOf("approve", path, "--revision"),
                arrayOf("approve", path, "--revision", " "),
                arrayOf("approve", path, "--revision", "a", "--revision", "a"),
                arrayOf("list", "--reason", "x"),
                arrayOf("show", path, "--reason", "x"),
                arrayOf("list", "--revision", "a"),
                arrayOf("list", "--json"),
                arrayOf("list", "--vault", "--url"),
                arrayOf("reopen", path),
                arrayOf("show"),
                arrayOf(),
            )
            for (args in bad) assertEquals(2, review(stub.port, *args).second, args.joinToString(" "))
            assertEquals(emptyList(), stub.requests.toList())
        }
    }

    @Test
    fun `hidden and control characters are printed as visible escapes`() {
        val hidden = "\u001B\r\u009B\u202E\u200B\uFEFF\u2028\uDB40\uDC41"
        val escaped = "\\u001b\\u000d\\u009b\\u202e\\u200b\\ufeff\\u2028\\udb40\\udc41"
        val kept = "Привет 👩‍💻 می‌شود"
        fun json(s: String) = buildString {
            append('"')
            for (c in s) if (c.code in 32..126 && c != '"' && c != '\\') append(c) else append("\\u%04x".format(c.code))
            append('"')
        }
        Stub().use { stub ->
            stub.body = """{"total":1,"items":[{"path":${json("a\n$hidden.md")},"title":${json("t\t$hidden $kept")},""" +
                """"excerpt":"","agent":${json("bot\n$hidden")},"needsReview":true,"revision":"r","waitDays":1}]}"""
            val list = review(stub.port, "list")
            assertEquals(0, list.second, list.text())
            val row = list.first.single { "needs-review" in it }
            assertTrue("a\\u000a$escaped.md" in row && "t\\u0009$escaped $kept" in row && "bot\\u000a$escaped" in row, row)

            stub.body = """{"path":${json("p$hidden")},"revision":"r","content":${json("one\r\n\ttwo $hidden $kept\n")}}"""
            val show = review(stub.port, "show", "p")
            assertEquals(0, show.second, show.text())
            assertTrue("path: p$escaped" in show.first, show.text())
            assertTrue("| one" in show.first && "| \ttwo $escaped $kept" in show.first, show.text())
            assertTrue(show.first.none { '\n' in it || '\r' in it }, show.text())

            stub.status = 400
            stub.body = """{"error":"bad_request","message":${json("no\n$hidden")}}"""
            val error = review(stub.port, "show", "p")
            assertEquals(1, error.second)
            assertTrue("no\\u000a$escaped" in error.text(), error.text())

            stub.status = 502
            stub.body = "<html>\u001B</html>"
            val html = review(stub.port, "list")
            assertEquals(1, html.second)
            assertTrue("502" in html.text() && '\u001B' !in html.text(), html.text())
        }
    }

    @Test
    fun `printed commands single-quote every value, and a control character gets none`() {
        Stub().use { stub ->
            val odd = "a b/it's;\$(id).md"
            stub.body = """{"path":"a b/it's;${'$'}(id).md","revision":"r1","content":"x"}"""
            val url = "http://127.0.0.1:${stub.port}/"
            val r = review(stub.port, "show", odd, "--vault", "v 1", "--url", url)
            assertEquals(0, r.second, r.text())
            val expected = "approve: svod-engine review 'c.json' approve 'a b/it'\\''s;\$(id).md' --revision 'r1' --vault 'v 1' --url '$url'"
            assertTrue(expected in r.first, r.text())

            stub.body = """{"path":"a\nb.md","revision":"r1","content":"x"}"""
            val control = review(stub.port, "show", "a\nb.md")
            assertEquals(0, control.second, control.text())
            assertTrue(control.first.none { it.startsWith("approve:") || it.startsWith("decline:") }, control.text())
            assertTrue("no ready command" in control.text(), control.text())
        }
    }

    @Test
    fun `a shared engine needs SVOD_API_KEY and commits as that person`() {
        SharedEngine().use { fx ->
            for (key in listOf(null, "  ", "wrong-key")) {
                val r = fx.review(key, "list")
                assertEquals(1, r.second, r.text())
                assertTrue("SVOD_API_KEY" in r.text() && "wrong-key" !in r.text(), r.text())
            }
            val unsendable = fx.review("secret\nkey", "list")
            assertTrue(unsendable.second != 0 && "secret" !in unsendable.text(), unsendable.text())

            fx.put(path, Author("Мария", "maria@co", agent = "maria-bot"))
            val revision = fx.revision(path)
            val own = fx.review("k-maria", "approve", path, "--revision", revision)
            assertEquals(1, own.second, own.text())
            assertTrue("another person" in own.text(), own.text())

            val ok = fx.review(" k-ivan\n", "approve", path, "--revision", revision)
            assertEquals(0, ok.second, ok.text())
            assertFalse("k-ivan" in ok.text(), ok.text())
            assertEquals("ivan@co", runBlocking { fx.engine.history(path) }.first().authorEmail)
        }
    }

    @Test
    fun `vault, unreachable engine and plain http to another host`() {
        Stub(404, """{"error":"not_found","message":"vault"}""").use { stub ->
            val r = review(stub.port, "list", "--vault", "no such&x=1")
            assertEquals(1, r.second, r.text())
            assertEquals("GET /api/v1/memory/review?limit=500&vault=no+such%26x%3D1", stub.requests.single())
        }
        ApiFixture().use { fx ->
            val unknown = review(fx.port, "list", "--vault", "nope")
            assertEquals(1, unknown.second, unknown.text())
            assertTrue("vault" in unknown.text(), unknown.text())
        }
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val down = review(closed, "list")
        assertEquals(1, down.second, down.text())
        assertTrue("http://127.0.0.1:$closed" in down.text() && "start" in down.text(), down.text())

        for (url in listOf("http://example.com:7517", "http://127.0.0.1.example.com", "ftp://localhost", "https://u@localhost", "https://localhost?a=1", "https://localhost#f", "localhost:1", "http://localhost:99999", "http://localhost:0")) {
            val refused = review(closed, "list", "--url", url)
            assertEquals(2, refused.second, "$url: ${refused.text()}")
        }
    }

    @Test
    fun `an untrusted certificate is named as such, not as a wrong host name`() {
        val ks = io.ktor.network.tls.certificates.buildKeyStore {
            certificate("t") { password = "changeit"; domains = listOf("localhost") }
        }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(ks, "changeit".toCharArray()) }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val server = com.sun.net.httpserver.HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(ctx)
        server.start()
        try {
            val r = review(server.address.port, "list", "--url", "https://localhost:${server.address.port}")
            assertEquals(1, r.second, r.text())
            assertTrue("not trusted" in r.text() && "trustStore" in r.text(), r.text())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `variation selectors and blank fillers that could carry hidden text are escaped, emoji ones stay`() {
        assertEquals("a\\udb40\\udd00b\\ufe00c\\u3164d\\u034f", printable("a\uDB40\uDD00b\uFE00c\u3164d\u034F"))
        assertEquals("a\\u180bb\\u180fc\\u17b4d\\u2800e\\ufff0", printable("a\u180Bb\u180Fc\u17B4d\u2800e\uFFF0"))
        assertEquals("❤\uFE0F", printable("❤\uFE0F"))
    }

    @Test
    fun `an argument the locale could not decode is refused and sends nothing`() {
        Stub().use { stub ->
            val r = review(stub.port, "decline", path, "--revision", "a", "--reason", "\uFFFD\uFFFD")
            assertEquals(2, r.second, r.text())
            assertTrue("LC_ALL" in r.text(), r.text())
            assertEquals(2, review(stub.port, "show", "memory/\uFFFD.md").second)
            assertEquals(emptyList(), stub.requests.toList())
        }
    }

    @Test
    fun `the default URL follows the config`() {
        val tls = SvodConfig.TlsSettings("k.p12", "p", "svod", "p")
        fun url(host: String, secure: Boolean = false) =
            reviewBaseUrl(SvodConfig(host = host, appApiTls = tls.takeIf { secure }), null)
        assertEquals("http://127.0.0.1:7517", url("127.0.0.1"))
        assertEquals("https://localhost:7517", url("127.0.0.1", secure = true))
        for (wildcard in listOf("0.0.0.0", "::")) {
            assertEquals("http://127.0.0.1:7517", url(wildcard))
            assertEquals("https://localhost:7517", url(wildcard, secure = true))
        }
        assertEquals("http://[::1]:7517", url("::1"))
        // Java resolves localhost to 127.0.0.1 first, where an engine bound to ::1 does not listen.
        assertEquals("https://[::1]:7517", url("::1", secure = true))
        assertEquals("https://[2001:db8::1]:7517", url("2001:db8::1", secure = true))
        assertEquals("https://svod.example.com:7517", url("svod.example.com", secure = true))
        assertEquals("https://example.com/svod", reviewBaseUrl(SvodConfig(), "https://example.com/svod/"))
    }

    /** One vault behind `localAdmin=false` with two people and `separateReviewer`. */
    private inner class SharedEngine : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val root = Files.createTempDirectory("svod-review-cli-")
        private val secrets = Files.createTempDirectory("svod-review-cli-secrets-")
        val engine: SvodEngine = SvodEngine.open(root, scope)
        private val index = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        private val view = object : VaultView {
            override val id = "a"
            override val name = "a"
            override val engine = this@SharedEngine.engine
            override val index = this@SharedEngine.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        private val router = object : VaultRouter {
            override fun ids() = listOf("a")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null || id == "a") view else null
            override fun all() = listOf<VaultView>(view)
        }

        private fun user(id: String): SvodConfig.UserSettings {
            val f = secrets.resolve("$id.key")
            Files.writeString(f, "k-$id")
            return SvodConfig.UserSettings(id, id, "$id@co", "file:$f", false, listOf(SvodConfig.VaultGrant("a", "EDITOR")))
        }

        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false, memorySeparateReviewer = true),
            users = UserRegistry(SvodConfig(users = listOf(user("maria"), user("ivan"))).toUserSpecs()),
        ).start(0)

        init {
            engine.onCommit { index.onCommit(it) }
        }

        fun review(key: String?, vararg args: String) = review(running.port, *args, key = key)

        fun put(at: String, author: Author) = runBlocking {
            val o = engine.write(at, note("From the bot."), null, author)
            assertTrue(o is WriteOutcome.Success, "$o")
            index.waitIdle()
        }

        fun revision(at: String) = runBlocking { engine.read(at)!!.revision }

        override fun close() {
            running.stop()
            index.close()
            engine.close()
            scope.cancel()
            root.toFile().deleteRecursively()
            secrets.toFile().deleteRecursively()
        }
    }
}
