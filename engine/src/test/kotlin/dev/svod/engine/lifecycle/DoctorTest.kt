package dev.svod.engine.lifecycle

import dev.svod.engine.index.ModelManager
import dev.svod.engine.lifecycle.Doctor.Status
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DoctorTest {

    @TempDir
    lateinit var tmp: Path

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun env(
        env: Map<String, String> = emptyMap(),
        modelCache: Path = tmp.resolve("model-cache"),
    ) = Doctor.Env(
        env = env,
        discoveryFile = tmp.resolve("discovery").resolve("engine.json"),
        modelCacheDir = modelCache,
    )

    private fun validConfig(): SvodConfig {
        val vault = Files.createDirectories(tmp.resolve("vault"))
        Files.createDirectories(vault.resolve(".git"))
        val app = freePort()
        var mcp = freePort()
        while (mcp == app) mcp = freePort()
        return SvodConfig(
            vaultPath = vault.toString(),
            appApiPort = app,
            mcpPort = mcp,
            embedder = SvodConfig.EmbedderSettings(provider = "none"),
            agents = listOf(SvodConfig.AgentSettings(token = "literal-token-value", agentId = "friday", role = "WRITE")),
        )
    }

    private fun List<Doctor.Check>.fails() = filter { it.status == Status.FAIL }
    private fun List<Doctor.Check>.warns() = filter { it.status == Status.WARN }
    private fun List<Doctor.Check>.text() = Doctor.format(this).joinToString("\n")

    @Test
    fun `expectRunning leaves out the engine and ports checks`() {
        val config = validConfig()
        ServerSocket().use { busy ->
            busy.bind(InetSocketAddress(InetAddress.getByName(config.host), config.mcpPort))
            val names = Doctor.run(config, env()).map { it.name }
            assertTrue("ports" in names, "$names")
            val running = Doctor.run(config, env(), expectRunning = true)
            assertTrue(running.none { it.name == "ports" || it.name == "engine" }, running.text())
            assertTrue(running.any { it.name == "config" }, running.text())
        }
    }

    private val expiryNow = java.time.Instant.parse("2027-01-01T00:00:00Z")
    private fun expiryChecks(expiresAt: String?, host: String = "127.0.0.1") =
        Doctor.run(
            validConfig().let { c -> c.copy(host = host, agents = listOf(c.agents.single().copy(expiresAt = expiresAt))) },
            Doctor.Env(
                env = emptyMap(),
                discoveryFile = tmp.resolve("discovery").resolve("engine.json"),
                modelCacheDir = tmp.resolve("model-cache"),
                now = expiryNow,
            ),
        ).filter { it.name == "expiry" }

    @Test
    fun `expiry warns for an expired agent and names the instant`() {
        val c = expiryChecks("2026-12-01T00:00:00Z").single()
        assertEquals(Status.WARN, c.status)
        assertTrue("friday" in c.message && "2026-12-01T00:00:00Z" in c.message, c.message)
    }

    @Test
    fun `expiry warns within 7 days and is ok later`() {
        assertEquals(Status.WARN, expiryChecks("2027-01-05T00:00:00Z").single().status)
        assertEquals(Status.OK, expiryChecks("2027-06-01T00:00:00Z").single().status)
    }

    @Test
    fun `no expiresAt warns on a shared host only`() {
        assertTrue(expiryChecks(null).isEmpty())
        assertEquals(Status.WARN, expiryChecks(null, host = "0.0.0.0").single().status)
    }

    private fun person(id: String, vararg grants: Pair<String, String>, email: String? = null, admin: Boolean = false) =
        SvodConfig.UserSettings(id, id, email, "env:K_$id", admin, grants.map { SvodConfig.VaultGrant(it.first, it.second) })

    private fun reviewerChecks(
        users: List<SvodConfig.UserSettings>,
        on: Boolean = true,
        localAdmin: Boolean = false,
        vaults: List<SvodConfig.VaultSettings> = emptyList(),
    ) = Doctor.run(
        validConfig().copy(
            users = users, localAdmin = localAdmin, vaults = vaults,
            memory = SvodConfig.MemorySettings(separateReviewer = on),
        ),
        env(),
    ).filter { it.name == "separateReviewer" }

    @Test
    fun `separateReviewer is silent when off and ok with two writers`() {
        val two = listOf(person("a", "default" to "EDITOR"), person("boss", admin = true))
        assertTrue(reviewerChecks(emptyList(), on = false, localAdmin = true).isEmpty())
        assertEquals(Status.OK, reviewerChecks(two).single().status)
    }

    @Test
    fun `separateReviewer warns about the keyless local admin`() {
        val two = listOf(person("a", "default" to "EDITOR"), person("b", "default" to "editor"))
        val c = reviewerChecks(two, localAdmin = true).single()
        assertEquals(Status.WARN, c.status)
        assertTrue("localAdmin" in c.message && c.fix != null, "$c")
    }

    @Test
    fun `separateReviewer warns per vault with fewer than two distinct writers`() {
        val vaults = listOf("a", "b", "ro").map {
            SvodConfig.VaultSettings(it, tmp.resolve("v-$it").toString(), readOnly = it == "ro")
        }
        val users = listOf(
            person("one", "a" to "EDITOR", "b" to "EDITOR"),
            person("two", "a" to "EDITOR", "b" to "READER"),
        )
        val warns = reviewerChecks(users, vaults = vaults).warns()
        assertEquals(1, warns.size, warns.text())
        assertTrue("'b'" in warns.single().message && warns.single().fix != null, warns.text())

        val sameEmail = listOf(
            person("one", "default" to "EDITOR", email = "M@co"),
            person("two", "default" to "EDITOR", email = " m@co "),
        )
        assertEquals(Status.WARN, reviewerChecks(sameEmail).single().status)
    }

    @Test
    fun `an Obsidian vault warns that its settings changes are committed as external`() {
        val config = validConfig()
        val obs = Files.createDirectories(tmp.resolve("vault").resolve(".obsidian"))
        Files.writeString(obs.resolve("workspace.json"), "{}")
        val checks = Doctor.run(config, env())
        val found = checks.filter { it.name == "obsidian" }
        assertEquals(1, found.size, checks.text())
        assertEquals(Status.WARN, found.single().status)
        assertTrue("external" in found.single().message, checks.text())
        assertTrue("docs/obsidian.md" in (found.single().fix ?: ""), checks.text())
        assertTrue(checks.fails().isEmpty(), checks.text())
        assertEquals(0, Doctor.exitCode(checks))
    }

    @Test
    fun `only a dot-obsidian folder marks a vault as an Obsidian vault`() {
        val config = validConfig()
        assertTrue(Doctor.obsidian(config).isEmpty())
        Files.writeString(tmp.resolve("vault").resolve(".obsidian"), "not a folder")
        assertTrue(Doctor.obsidian(config).isEmpty())
        Files.delete(tmp.resolve("vault").resolve(".obsidian"))
        Files.createDirectories(tmp.resolve("vault").resolve(".obsidian"))
        assertEquals(1, Doctor.obsidian(config).size)
    }

    @Test
    fun `a valid config has no failures and exits 0`() {
        val checks = Doctor.run(validConfig(), env())
        assertTrue(checks.fails().isEmpty(), checks.text())
        assertEquals(0, Doctor.exitCode(checks))
        assertFalse("literal-token-value" in checks.text(), checks.text())
        assertTrue(Doctor.format(checks).last().matches(Regex("""\d+ ok, \d+ warn, 0 fail""")), checks.text())
    }

    @Test
    fun `an unset env token fails naming the agent and the variable, never a value`() {
        val config = validConfig().let { c -> c.copy(agents = listOf(c.agents.single().copy(token = "env:SVOD_MISSING_TOKEN"))) }
        val checks = Doctor.run(config, env(env = mapOf("OTHER" to "other-secret-value")))
        val fail = checks.fails().single()
        assertTrue("friday" in fail.message && "SVOD_MISSING_TOKEN" in fail.message, fail.toString())
        val fix = fail.fix ?: ""
        assertTrue("set" in fix && "SVOD_MISSING_TOKEN" in fix, fail.toString())
        assertEquals(1, Doctor.exitCode(checks))
        assertFalse("other-secret-value" in checks.text(), checks.text())
    }

    @Test
    fun `a resolved env token is ok and its value is never printed`() {
        val config = validConfig().let { c -> c.copy(agents = listOf(c.agents.single().copy(token = "env:SVOD_TOKEN"))) }
        val checks = Doctor.run(config, env(env = mapOf("SVOD_TOKEN" to "resolved-secret-value")))
        assertTrue(checks.fails().isEmpty(), checks.text())
        assertFalse("resolved-secret-value" in checks.text(), checks.text())
    }

    @Test
    fun `a user keyRef to a missing file fails naming the user`() {
        val config = validConfig().copy(
            users = listOf(SvodConfig.UserSettings(userId = "ana", name = "Ana", keyRef = "file:/nonexistent/key")),
        )
        val checks = Doctor.run(config, env())
        val fail = checks.fails().single()
        assertTrue("ana" in fail.message && "file:/nonexistent/key" in fail.message, fail.toString())
        assertEquals(1, Doctor.exitCode(checks))
    }

    @Test
    fun `a missing TLS keystore fails`() {
        val config = validConfig().copy(
            mcpTls = SvodConfig.TlsSettings(tmp.resolve("nope.p12").toString(), "file:${tmp.resolve("nope.pw")}", "svod", "env:SVOD_KP"),
        )
        val checks = Doctor.run(config, env(env = mapOf("SVOD_KP" to "x")))
        val fails = checks.fails()
        assertTrue(fails.any { "mcpTls.keystorePath" in it.message }, checks.text())
        assertTrue(fails.any { "mcpTls.keystorePassword" in it.message }, checks.text())
        assertFalse(fails.any { "mcpTls.keyPassword" in it.message }, checks.text())
    }

    @Test
    fun `a busy port fails, and warns when a running engine holds it`() {
        val config = validConfig()
        ServerSocket().use { held ->
            held.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val port = held.localPort
            val busy = config.copy(appApiPort = port)
            val checks = Doctor.run(busy, env())
            val fail = checks.fails().single()
            assertTrue("$port" in fail.message && "appApiPort" in fail.message, fail.toString())
            assertEquals(1, Doctor.exitCode(checks))

            val e = env()
            Files.createDirectories(e.discoveryFile.parent)
            Files.writeString(
                e.discoveryFile,
                """{"host":"127.0.0.1","appApiPort":$port,"mcpPort":${config.mcpPort},"pid":${ProcessHandle.current().pid()}}""",
            )
            val withEngine = Doctor.run(busy, e)
            assertTrue(withEngine.fails().isEmpty(), withEngine.text())
            assertTrue(withEngine.warns().any { "already running" in it.message }, withEngine.text())
            assertTrue(withEngine.warns().any { "$port" in it.message && "appApiPort" in it.message }, withEngine.text())
            assertEquals(0, Doctor.exitCode(withEngine))
        }
    }

    @Test
    fun `a dead pid in the discovery file is ignored`() {
        val e = env().copy(pidAlive = { false })
        Files.createDirectories(e.discoveryFile.parent)
        Files.writeString(e.discoveryFile, """{"appApiPort":1,"mcpPort":2,"pid":42}""")
        val checks = Doctor.run(validConfig(), e)
        assertFalse(checks.any { "already running" in it.message }, checks.text())
    }

    @Test
    fun `a non-writable vault fails, a missing one warns, a non-repo warns`() {
        val config = validConfig()
        val vault = config.vault()

        Files.delete(vault.resolve(".git"))
        val noRepo = Doctor.run(config, env())
        assertTrue(noRepo.fails().isEmpty(), noRepo.text())
        assertTrue(noRepo.warns().any { "git repo" in it.message && "'default'" in it.name }, noRepo.text())

        val missing = config.copy(vaultPath = tmp.resolve("parent").resolve("not-yet").toString())
        Files.createDirectories(tmp.resolve("parent"))
        val m = Doctor.run(missing, env())
        assertTrue(m.fails().isEmpty(), m.text())
        assertTrue(m.warns().any { "will be created on first start" in it.message }, m.text())

        val readOnly = Files.createDirectories(tmp.resolve("ro"))
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assumeTrue(!Files.isWritable(readOnly), "running as a user that can write anywhere")
            val ro = Doctor.run(config.copy(vaultPath = readOnly.toString()), env())
            val fail = ro.fails().single()
            assertTrue("'default'" in fail.name && readOnly.toString() in fail.message, fail.toString())
            assertEquals(1, Doctor.exitCode(ro))
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `no agents warns without failing`() {
        val checks = Doctor.run(validConfig().copy(agents = emptyList()), env())
        assertTrue(checks.warns().any { "no agents configured" in it.message }, checks.text())
        assertEquals(0, Doctor.exitCode(checks))
    }

    @Test
    fun `an unknown tool in an agent allowlist is a config failure naming agent and tool`() {
        val c = validConfig()
        val bad = c.copy(agents = listOf(c.agents.single().copy(tools = listOf("search", "serch"))))
        val fail = Doctor.validation(bad).single { it.status == Status.FAIL }
        assertEquals("config", fail.name)
        assertTrue("friday" in fail.message && "serch" in fail.message, fail.toString())
    }

    @Test
    fun `an invalid content rule regex is a config failure naming the rule`() {
        val bad = validConfig().copy(
            contentRules = listOf(SvodConfig.ContentRuleSettings(name = "broken-rule", pattern = "([a-z", action = "reject")),
        )
        val checks = Doctor.validation(bad)
        val fail = checks.single { it.status == Status.FAIL }
        assertEquals("config", fail.name)
        assertTrue("broken-rule" in fail.message && "not valid regex" in fail.message, fail.toString())
        assertFalse("([a-z" in fail.message, "the pattern is never echoed: $fail")
        assertEquals(1, Doctor.exitCode(checks))
    }

    @Test
    fun `every validate error is its own failure`() {
        val c = validConfig()
        val bad = c.copy(mcpPort = c.appApiPort, agents = listOf(c.agents.single().copy(role = "BOSS")))
        val checks = Doctor.run(bad, env())
        val fails = checks.fails()
        assertTrue(fails.any { "must differ" in it.message }, checks.text())
        assertTrue(fails.any { "role must be one of" in it.message }, checks.text())
        assertEquals(1, Doctor.exitCode(checks))
    }

    @Test
    fun `onnx-local model warns when missing and is ok when present, without writing`() {
        val cache = Files.createDirectories(tmp.resolve("model-cache"))
        val config = validConfig().copy(embedder = SvodConfig.EmbedderSettings(provider = "onnx-local"))
        val missing = Doctor.run(config, env(modelCache = cache))
        assertTrue(missing.warns().any { "model not downloaded" in it.message }, missing.text())
        assertTrue(missing.fails().isEmpty(), missing.text())
        assertEquals(0, Files.list(cache).use { it.count() })
        assertFalse(Files.exists(config.vault().resolve(".svod")))

        val dir = Files.createDirectories(cache.resolve(config.embedder.onnxModelId))
        Files.writeString(dir.resolve(ModelManager.MODEL_FILE), "m")
        Files.writeString(dir.resolve(ModelManager.TOKENIZER_FILE), "t")
        val present = Doctor.run(config, env(modelCache = cache))
        assertTrue(present.any { it.status == Status.OK && it.name == "embedder" }, present.text())
        assertFalse(present.any { "model not downloaded" in it.message }, present.text())

        val badLocal = config.copy(embedder = config.embedder.copy(onnxLocalPath = tmp.resolve("no-model").toString()))
        assertTrue(Doctor.run(badLocal, env(modelCache = cache)).fails().any { it.name == "embedder" })
    }

    @Test
    fun `an onnx-local model with no pinned download fails`() {
        val config = validConfig().copy(embedder = SvodConfig.EmbedderSettings(provider = "onnx-local", onnxModelId = "not-bundled"))
        val checks = Doctor.run(config, env())
        assertTrue(checks.fails().any { it.name == "embedder" && "not-bundled" in it.message }, checks.text())
    }

    @Test
    fun `an embedder apiKeyRef the provider never reads is not checked`() {
        val unused = validConfig().copy(embedder = SvodConfig.EmbedderSettings(provider = "none", apiKeyRef = "env:SVOD_UNSET_KEY"))
        assertTrue(Doctor.run(unused, env()).fails().isEmpty())
        val used = unused.copy(embedder = unused.embedder.copy(provider = "openai"))
        assertTrue(Doctor.run(used, env()).fails().any { "embedder.apiKeyRef" in it.message })
    }

    @Test
    fun `a malformed config is one failure that does not print its token`() {
        val secret = "sva_do-not-print"
        val bad = tmp.resolve("leak.json").also { Files.writeString(it, """{"agents":[{"token":"$secret" "agentId":"a"}]}""") }
        val (none, checks) = Doctor.checkConfigFile(bad)
        assertEquals(null, none)
        assertEquals(Status.FAIL, checks.single().status)
        assertFalse(secret in checks.text(), checks.text())
    }

    @Test
    fun `config file problems are one failure`() {
        val (none, missing) = Doctor.checkConfigFile(tmp.resolve("absent.json"))
        assertEquals(null, none)
        assertEquals(Status.FAIL, missing.single().status)
        assertTrue("svod-engine init" in (missing.single().fix ?: ""), missing.toString())
        assertEquals(1, Doctor.exitCode(missing))

        val bad = tmp.resolve("bad.json").also { Files.writeString(it, "{ not json") }
        val (none2, malformed) = Doctor.checkConfigFile(bad)
        assertEquals(null, none2)
        assertEquals(Status.FAIL, malformed.single().status)
        assertEquals(1, Doctor.exitCode(malformed))

        val good = tmp.resolve("good.json").also { Files.writeString(it, """{"vaultPath":"/tmp/v"}""") }
        val (loaded, ok) = Doctor.checkConfigFile(good)
        assertEquals("/tmp/v", loaded?.vaultPath)
        assertTrue(ok.all { it.status == Status.OK }, ok.toString())
    }

    private fun multi(
        users: List<SvodConfig.UserSettings> = emptyList(),
        agents: List<SvodConfig.AgentSettings>,
        readOnlyOrg: Boolean = false,
    ) = SvodConfig(
        vaults = listOf(
            SvodConfig.VaultSettings("org", Files.createDirectories(tmp.resolve("org")).toString(), readOnly = readOnlyOrg),
            SvodConfig.VaultSettings("me", Files.createDirectories(tmp.resolve("me")).toString()),
        ),
        defaultVault = "org",
        embedder = SvodConfig.EmbedderSettings(provider = "none"),
        users = users,
        agents = agents,
    )

    private fun ana(vararg grants: Pair<String, String>, admin: Boolean = false) = SvodConfig.UserSettings(
        "ana", "Ana", keyRef = "env:ANA_KEY", admin = admin, grants = grants.map { SvodConfig.VaultGrant(it.first, it.second) },
    )

    private fun agent(id: String = "bot", user: String? = null, vaults: List<String>) =
        SvodConfig.AgentSettings(token = "t-$id", agentId = id, role = "WRITE", user = user, vaults = vaults)

    private fun grantWarns(c: SvodConfig) = Doctor.grants(c)

    @Test
    fun `an agent bound to a reader user that can write the vault warns under grants`() {
        val c = multi(listOf(ana("org" to "READER", "me" to "EDITOR")), listOf(agent(user = "ana", vaults = listOf("org", "me"))))
        val w = grantWarns(c)
        assertEquals(1, w.size, w.text())
        assertTrue(w.all { it.status == Status.WARN && it.name == "grants" })
        assertTrue("'org'" in w[0].message && "READER" in w[0].message, w[0].message)
        assertTrue(grantWarns(multi(listOf(ana("org" to "EDITOR", "me" to "EDITOR")), listOf(agent(user = "ana", vaults = listOf("org", "me"))))).isEmpty())
    }

    @Test
    fun `a bound agent reaching a vault its user has no grant on warns`() {
        val agents = listOf(agent(user = "ana", vaults = listOf("org", "me")))
        val w = grantWarns(multi(listOf(ana("me" to "EDITOR")), agents))
        assertEquals(1, w.size, w.text())
        assertTrue("'org'" in w[0].message, w[0].message)
        assertTrue(grantWarns(multi(listOf(ana(admin = true)), agents)).isEmpty())
    }

    @Test
    fun `a vault people only read but an unbound agent can write warns`() {
        val users = listOf(ana("org" to "READER"))
        val w = grantWarns(multi(users, listOf(agent(vaults = listOf("org", "me")))))
        assertEquals(1, w.size, w.text())
        assertTrue("'org'" in w[0].message && "'bot'" in w[0].message, w[0].message)
        val ro = SvodConfig.AgentSettings("t", "bot", "WRITE", vaults = listOf("org", "me"), vaultRoles = mapOf("org" to "reader", "me" to "writer"))
        assertTrue(grantWarns(multi(users, listOf(ro))).isEmpty())
        // A writer grant cannot call promote (maintainer), so a read+promote allowlist cannot write.
        val promoteOnly = ro.copy(vaultRoles = mapOf("org" to "writer", "me" to "writer"), tools = listOf("read", "promote"))
        assertTrue(grantWarns(multi(users, listOf(promoteOnly))).isEmpty())
        assertTrue(grantWarns(multi(users, listOf(agent(vaults = listOf("org", "me"))), readOnlyOrg = true)).isEmpty())
    }

    @Test
    fun `a vault no agent reaches warns, but not when there are no agents`() {
        val w = grantWarns(multi(agents = listOf(agent(vaults = listOf("org")))))
        assertEquals(1, w.size, w.text())
        assertTrue("'me'" in w[0].message, w[0].message)
        assertTrue(grantWarns(multi(agents = emptyList())).isEmpty())
    }

    @Test
    fun `an agent with no vaults in a multi-vault config warns it reaches only the default vault`() {
        val w = grantWarns(multi(agents = listOf(agent(vaults = emptyList()))))
        assertTrue(w.any { "'bot'" in it.message && "'org'" in it.message && "default" in it.message }, w.text())
        assertTrue(Doctor.grants(validConfig()).isEmpty())
    }

    @Test
    fun `grant warnings never fail doctor and ignore unknown vaults`() {
        val c = multi(listOf(ana("org" to "READER")), listOf(agent(vaults = listOf("org", "me", "gone"))))
        val w = Doctor.grants(c)
        assertTrue(w.isNotEmpty() && w.all { it.status == Status.WARN }, w.text())
        assertTrue(w.none { "gone" in it.message }, w.text())
        assertEquals(0, Doctor.exitCode(w))

        val app = freePort()
        var mcp = freePort()
        while (mcp == app) mcp = freePort()
        val all = Doctor.run(c.copy(appApiPort = app, mcpPort = mcp), env(mapOf("ANA_KEY" to "k")))
        val inRun = all.filter { it.name == "grants" }
        assertTrue(inRun.isNotEmpty() && inRun.all { it.status == Status.WARN }, all.text())
        assertEquals(w, inRun)
        assertTrue(all.fails().isEmpty(), all.text())
        assertEquals(0, Doctor.exitCode(all))
    }

    @Test
    fun `formatJson renders every check and matches exitCode`() {
        val checks = listOf(
            Doctor.Check(Status.OK, "config", "valid"),
            Doctor.Check(Status.WARN, "agents", "no agents configured", "add one to agents[]"),
            Doctor.Check(Status.FAIL, "ports", "mcpPort 7518 in use", "stop the process using it"),
        )
        val out = Doctor.formatJson(checks)
        assertFalse('\n' in out, out)
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(out).jsonObject
        assertEquals("doctor", obj["command"]!!.jsonPrimitive.content)
        assertEquals(Doctor.exitCode(checks), obj["exitCode"]!!.jsonPrimitive.int)
        assertEquals(1, obj["exitCode"]!!.jsonPrimitive.int)
        val summary = obj["summary"]!!.jsonObject
        assertEquals(1, summary["ok"]!!.jsonPrimitive.int)
        assertEquals(1, summary["warn"]!!.jsonPrimitive.int)
        assertEquals(1, summary["fail"]!!.jsonPrimitive.int)
        val findings = obj["findings"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("config", "agents", "ports"), findings.map { it["check"]!!.jsonPrimitive.content })
        assertEquals(listOf("ok", "warn", "fail"), findings.map { it["level"]!!.jsonPrimitive.content })
        assertEquals("mcpPort 7518 in use", findings[2]["message"]!!.jsonPrimitive.content)
        assertEquals("stop the process using it", findings[2]["fix"]!!.jsonPrimitive.content)
        assertEquals(kotlinx.serialization.json.JsonNull, findings[0]["fix"])
        assertEquals(kotlinx.serialization.json.JsonNull, findings[0]["path"])

        val clean = Doctor.formatJson(listOf(Doctor.Check(Status.OK, "config", "valid")))
        assertEquals(0, kotlinx.serialization.json.Json.parseToJsonElement(clean).jsonObject["exitCode"]!!.jsonPrimitive.int)
    }
}
