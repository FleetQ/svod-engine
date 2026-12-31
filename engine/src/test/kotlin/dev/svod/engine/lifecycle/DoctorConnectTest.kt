package dev.svod.engine.lifecycle

import com.sun.net.httpserver.HttpServer
import dev.svod.engine.lifecycle.Doctor.Status
import dev.svod.engine.mcp.McpFixture
import dev.svod.engine.mcp.RateLimiter
import dev.svod.engine.mcp.SvodMcpServer
import dev.svod.engine.mcp.WRITE_AGENT
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.network.tls.certificates.saveToFile
import org.eclipse.jgit.api.Git
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DoctorConnectTest {

    @TempDir
    lateinit var tmp: Path

    private val cleanup = mutableListOf<() -> Unit>()

    @AfterTest
    fun tearDown() = cleanup.asReversed().forEach { runCatching(it) }

    private val now = Instant.parse("2027-01-01T00:00:00Z")
    private val token = "sva_connect-test-token-0123456789"

    private fun env() = Doctor.Env(
        env = emptyMap(),
        discoveryFile = tmp.resolve("discovery").resolve("engine.json"),
        modelCacheDir = tmp.resolve("model-cache"),
        now = now,
    )

    private fun agent(
        id: String = "scribe",
        role: String = "WRITE",
        token: String = this.token,
        vaults: List<String> = emptyList(),
    ) = SvodConfig.AgentSettings(token = token, agentId = id, role = role, vaults = vaults)

    private fun vault(id: String) = SvodConfig.VaultSettings(id, Files.createDirectories(tmp.resolve("vault-$id")).toString())

    private fun config(
        agents: List<SvodConfig.AgentSettings> = listOf(agent()),
        vaults: List<SvodConfig.VaultSettings> = listOf(vault("main")),
    ) = SvodConfig(
        vaults = vaults,
        appApiPort = 0,
        mcpPort = 0,
        embedder = SvodConfig.EmbedderSettings(provider = "none"),
        reranker = SvodConfig.RerankerSettings(provider = "none"),
        agents = agents,
    )

    /** Starts a real engine and returns it with the config as `doctor` would read it: the real MCP port. */
    private fun start(config: SvodConfig): Pair<SvodNode, SvodConfig> {
        val node = SvodNode.start(config)
        cleanup += { node.shutdown() }
        return node to config.copy(mcpPort = node.mcpPort)
    }

    private fun connect(
        config: SvodConfig,
        agentId: String? = null,
        sslContext: SSLContext? = null,
    ) = DoctorConnect.run(config, agentId, env(), sslContext)

    private fun List<Doctor.Check>.text() = Doctor.format(this).joinToString("\n")

    private fun List<Doctor.Check>.fail(): Doctor.Check {
        assertTrue(all { it.name == "connect" }, text())
        return filter { it.status == Status.FAIL }.also { assertEquals(1, it.size, text()) }.single()
    }

    private fun assertNoFail(checks: List<Doctor.Check>) {
        assertTrue(checks.isNotEmpty() && checks.all { it.name == "connect" }, checks.text())
        assertTrue(checks.none { it.status == Status.FAIL }, checks.text())
    }

    private fun assertNoSecret(checks: List<Doctor.Check>, secret: String = token) {
        assertFalse(secret in checks.text(), checks.text())
        assertFalse(secret in Doctor.formatJson(checks), Doctor.formatJson(checks))
    }

    private fun head(dir: String) = Git.open(java.io.File(dir)).use { it.repository.resolve("HEAD")?.name }

    @Test
    fun `a write agent is logged in and sees its tools, vault and review state`() {
        val (_, cfg) = start(config())
        val vaultDir = cfg.vaults.single().path
        val audit = dev.svod.engine.mcp.AuditLog.fileFor(Path.of(vaultDir))
        fun auditText() = if (Files.exists(audit)) Files.readString(audit) else ""
        val headBefore = head(vaultDir)
        val auditBefore = auditText()

        val checks = connect(cfg)

        assertNoFail(checks)
        val text = checks.text()
        assertTrue("logged in as 'scribe' at http://127.0.0.1:${cfg.mcpPort}/mcp" in text, text)
        assertTrue(Regex("""\d+ tools offered: """).containsMatchIn(text), text)
        listOf("read", "remember", "graph_status").forEach { assertTrue(it in text, text) }
        assertTrue("vault 'main': reached, read and write" in text, text)
        assertTrue("stored active" in text, text)
        assertNoSecret(checks)
        assertEquals(headBefore, head(vaultDir))
        assertEquals(auditBefore, auditText())
    }

    @Test
    fun `a read only agent is reported as read-only`() {
        val (_, cfg) = start(config(listOf(agent(role = "READ_ONLY"))))
        val checks = connect(cfg)
        assertNoFail(checks)
        val text = checks.text()
        assertTrue("vault 'main': reached, read-only" in text, text)
        assertFalse("read and write" in text, text)
        assertTrue("no writer tools" in text, text)
        assertFalse("wait for a person" in text, text)
    }

    @Test
    fun `a role edited since the engine started warns and is not reported as in force`() {
        val (_, writer) = start(config())
        val demoted = connect(writer.copy(agents = listOf(agent(role = "READ_ONLY"))))
        assertNoFail(demoted)
        assertTrue("offers writer tools" in demoted.single { it.status == Status.WARN }.message, demoted.text())
        assertTrue("vault 'main': reached, write access unknown" in demoted.text(), demoted.text())
        assertFalse("it is read-only" in demoted.text(), demoted.text())

        val (_, reader) = start(config(listOf(agent(role = "READ_ONLY")), listOf(vault("second"))))
        val promoted = connect(reader.copy(agents = listOf(agent())))
        assertNoFail(promoted)
        assertTrue("offers none" in promoted.single { it.status == Status.WARN }.message, promoted.text())
        assertTrue("vault 'second': reached, read-only" in promoted.text(), promoted.text())
    }

    @Test
    fun `review state comes from the running engine`() {
        val (_, cfg) = start(config(listOf(agent().copy(requireReview = true))))
        val waiting = "remembered facts, policies and procedures wait for a person; direct `write` and `edit` do not"
        assertTrue(waiting in connect(cfg).text(), connect(cfg).text())

        // The local file says otherwise than the running engine: the engine's answer is reported.
        val changed = connect(cfg.copy(agents = listOf(agent().copy(requireReview = false)))).text()
        assertTrue(waiting in changed, changed)
        assertFalse("from the config" in changed, changed)
    }

    @Test
    fun `an engine without review says remembered memories are stored active`() {
        val (_, cfg) = start(config(listOf(agent().copy(requireReview = false))))
        val text = connect(cfg.copy(memory = SvodConfig.MemorySettings(requireReview = true))).text()
        assertTrue("remembered facts, policies and procedures are stored active" in text, text)
    }

    @Test
    fun `a reader grant is read-only, another vault is writable and a missing vault fails`() {
        val bot = agent(vaults = listOf("main", "team")).copy(vaultRoles = mapOf("main" to "reader"))
        val (_, cfg) = start(config(listOf(bot), listOf(vault("main"), vault("team"))))
        val checks = connect(cfg)
        assertNoFail(checks)
        assertTrue("vault 'main': reached, read-only" in checks.text(), checks.text())
        assertTrue("vault 'team': reached, read and write" in checks.text(), checks.text())

        // The config names a vault the running engine does not have.
        val more = cfg.copy(vaults = cfg.vaults + vault("extra"), agents = listOf(bot.copy(vaults = listOf("main", "extra"))))
        val c = connect(more).fail()
        assertTrue("extra" in c.message && c.fix != null, c.message)
    }

    @Test
    fun `a write path limit from the config is named`() {
        val (_, cfg) = start(config(listOf(agent().copy(writePaths = listOf("projects/x")))))
        val text = connect(cfg).text()
        assertTrue("projects/x" in text, text)
    }

    @Test
    fun `a tool allowlist without graph_status reports the vault as not checked`() {
        val (_, cfg) = start(config(listOf(agent().copy(tools = listOf("read", "search")))))
        val checks = connect(cfg)
        assertNoFail(checks)
        val text = checks.text()
        assertTrue("granted in the config but not checked" in text, text)
        assertFalse("reached" in text, text)
    }

    @Test
    fun `a rate limited agent gets a warning and the engine audits only what it refused`() {
        // Capacity 0: every tool call is refused, while the login and the tool list still succeed.
        McpFixture(rateLimiter = RateLimiter(capacity = 0.0, refillPerSecond = 0.0)).use { fx ->
            val server = SvodMcpServer(fx.tools, fx.registry).start(0)
            try {
                val headBefore = head(fx.root.toString())
                val checks = connect(config(listOf(agent(token = WRITE_AGENT.token))).copy(mcpPort = server.port))

                assertNoFail(checks)
                val warning = checks.single { it.status == Status.WARN }
                assertTrue("vault 'main': not checked" in warning.message && "rate limited" in warning.message, warning.message)
                assertFalse("reached" in checks.text(), checks.text())
                assertNoSecret(checks, WRITE_AGENT.token)
                assertEquals(headBefore, head(fx.root.toString()))
                // `read` is the engine's own listing of the agent's resources at `initialize`.
                assertEquals(
                    listOf(Triple("scribe", "read", "rate_limited"), Triple("scribe", "graph_status", "rate_limited")),
                    fx.audit.entries().map { Triple(it.agentId, it.tool, it.outcome) },
                )
            } finally { server.stop() }
        }
    }

    @Test
    fun `a wrong token is a 401`() {
        val (_, cfg) = start(config())
        val wrong = "sva_wrong-token-value-abcdef"
        val checks = connect(cfg.copy(agents = listOf(agent(token = wrong))))
        val c = checks.fail()
        assertTrue("401" in c.message && "not accepted" in c.message, c.message)
        assertNoSecret(checks, wrong)
    }

    @Test
    fun `an expired token names the expiry instant`() {
        val (_, cfg) = start(config(listOf(agent().copy(expiresAt = "2020-01-01T00:00:00Z"))))
        val c = connect(cfg).fail()
        assertTrue("expired" in c.message && "2020-01-01T00:00:00Z" in c.message, c.message)
    }

    @Test
    fun `a stopped engine cannot be connected to and the start command is given`() {
        val port = ServerSocket(0).use { it.localPort }
        val c = connect(config().copy(mcpPort = port)).fail()
        assertTrue("cannot connect" in c.message, c.message)
        assertTrue("svod-engine " in c.fix!!, c.fix)
    }

    private fun fakeServer(status: Int, body: String): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        cleanup += { server.stop(0) }
        return server.address.port
    }

    @Test
    fun `a 404 path and a non-MCP answer are a wrong URL and another status names only the code`() {
        for ((status, body) in listOf(404 to "nothing here", 200 to "<html>hello</html>", 302 to "")) {
            val c = connect(config().copy(mcpPort = fakeServer(status, body))).fail()
            assertTrue("not the engine's MCP endpoint" in c.message, "$status: ${c.message}")
        }
        val c = connect(config().copy(mcpPort = fakeServer(503, "secret-server-body"))).fail()
        assertTrue("503" in c.message && "secret-server-body" !in c.message, c.message)
    }

    @Test
    fun `an answer whose body never ends is cut off`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write(' '.code)
            ex.responseBody.flush()
            release.await()
        }
        server.start()
        cleanup += { server.stop(0) }
        cleanup += { release.countDown() }
        val checks = org.junit.jupiter.api.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20)) {
            DoctorConnect.run(config().copy(mcpPort = server.address.port), null, env(), timeout = java.time.Duration.ofMillis(500))
        }
        assertTrue("no complete answer" in checks.fail().message, checks.text())
    }

    @Test
    fun `a port out of range is a failed check, not a crash`() {
        for (cfg in listOf(config().copy(mcpPort = 70000), config().copy(publicMcpUrl = "https://example.test:70000/mcp"))) {
            val c = connect(cfg).fail()
            assertTrue("70000" in c.message && "out of range" in c.message, c.message)
        }
    }

    @Test
    fun `a host that does not resolve is not reported as a stopped engine`() {
        // `.invalid` is reserved for names that never resolve (RFC 6761).
        val c = connect(config().copy(publicMcpUrl = "https://svod-doctor.invalid/mcp")).fail()
        assertTrue("does not resolve" in c.message, c.message)
    }

    @Test
    fun `an agent that only reads every vault gets no line about remembered memories`() {
        val bot = agent(vaults = listOf("main")).copy(vaultRoles = mapOf("main" to "reader"))
        val (_, cfg) = start(config(listOf(bot)))
        val checks = connect(cfg)
        assertNoFail(checks)
        val text = checks.text()
        assertTrue("write no vault" in text, text)
        assertFalse("remembered facts" in text, text)
    }

    @Test
    fun `port 0 without a running engine fails`() {
        val c = connect(config()).fail()
        assertTrue("mcpPort" in c.message, c.message)
    }

    @Test
    fun `an unresolvable token ref fails by the ref name`() {
        val cfg = config(listOf(agent(token = "env:SVOD_MISSING_TOKEN"), agent("other", token = "env:ALSO_MISSING")))
        val c = connect(cfg.copy(mcpPort = 1), "scribe").fail()
        assertTrue("env:SVOD_MISSING_TOKEN" in c.message && "ALSO_MISSING" !in c.message, c.message)
    }

    @Test
    fun `TLS with default trust fails and passes with a trusting context`() {
        val file = tmp.resolve("mcp.p12")
        val keyStore = buildKeyStore {
            certificate("svod") { password = "changeit"; domains = listOf("127.0.0.1", "localhost") }
        }
        keyStore.saveToFile(file.toFile(), "changeit")
        val tls = SvodConfig.TlsSettings(file.toString(), "changeit", "svod", "changeit")
        val (_, cfg) = start(config().copy(host = "localhost", mcpTls = tls))

        val refused = connect(cfg)
        val c = refused.fail()
        assertTrue("TLS" in c.message && "https://localhost:${cfg.mcpPort}/mcp" in c.message, c.message)
        assertTrue("javax.net.ssl.trustStore" in c.fix!! && "publicMcpUrl" in c.fix!!, c.fix)
        assertNoSecret(refused)

        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
        val context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val checks = connect(cfg, sslContext = context)
        assertNoFail(checks)
        assertTrue("logged in as 'scribe'" in checks.text(), checks.text())
    }

    @Test
    fun `plain http to another host is refused before the token is sent`() {
        val c = connect(config().copy(publicMcpUrl = "http://mcp.example.test/mcp")).fail()
        assertTrue("plain http" in c.message, c.message)
    }

    @Test
    fun `a URL with user info or another scheme is refused and not echoed`() {
        for (url in listOf("https://user:hunter2@example.test/mcp", "ftp://example.test/mcp", "https:///mcp")) {
            val checks = connect(config().copy(publicMcpUrl = url))
            checks.fail()
            assertFalse("hunter2" in checks.text(), checks.text())
        }
    }

    @Test
    fun `the query of the MCP address is sent but never printed`() {
        val (_, cfg) = start(config())
        val query = "?key=hunter2"
        val ok = connect(cfg.copy(publicMcpUrl = "http://127.0.0.1:${cfg.mcpPort}/mcp$query"))
        assertNoFail(ok)
        assertTrue("at http://127.0.0.1:${cfg.mcpPort}/mcp" in ok.text(), ok.text())
        val wrongPath = connect(cfg.copy(publicMcpUrl = "http://127.0.0.1:${cfg.mcpPort}/nope$query"))
        val plain = connect(cfg.copy(publicMcpUrl = "http://mcp.example.test/mcp$query"))
        listOf(wrongPath, plain).forEach { it.fail() }
        listOf(ok, wrongPath, plain).forEach { assertNoSecret(it, "hunter2") }
    }

    @Test
    fun `a token that is illegal in a header is not quoted`() {
        val bad = "sva_bad\ntoken-part"
        val checks = connect(config(listOf(agent(token = bad))).copy(mcpPort = 1))
        checks.fail()
        assertNoSecret(checks, "sva_bad")
        assertNoSecret(checks, "token-part")
    }

    @Test
    fun `the agent is chosen by id or is the only one`() {
        val two = config(listOf(agent("alpha"), agent("beta", token = "sva_beta-token-0123456789")))
        val several = connect(two).fail()
        assertTrue("alpha" in several.message && "beta" in several.message, several.message)
        val unknown = connect(two, "gamma").fail()
        assertTrue("gamma" in unknown.message && "alpha" in unknown.message, unknown.message)
        val none = connect(config(emptyList())).fail()
        assertTrue("no agents" in none.message, none.message)

        val (_, cfg) = start(two)
        val checks = connect(cfg, "beta")
        assertTrue("logged in as 'beta'" in checks.text(), checks.text())
    }
}
