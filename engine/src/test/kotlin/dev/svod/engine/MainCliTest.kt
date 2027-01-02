package dev.svod.engine

import dev.svod.engine.core.Author
import dev.svod.engine.core.GitCli
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.lifecycle.ApiCompatibility
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.mcp.AuditLog
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.migrate.BasicMemoryImport
import dev.svod.engine.migrate.ChatMemoryImport
import dev.svod.engine.migrate.NotionImport
import dev.svod.engine.migrate.ObsidianImport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainCliTest {

    /** A fake GitHub token, built at runtime so no key literal is committed. */
    private val plantedToken = "gh" + "p_" + ('a'..'z').joinToString("") + "0123456789"

    @Test
    fun `help and version flags are recognised without loading a config`() {
        for (a in listOf("--help", "-h", "help")) assertEquals(Command.Help, parseCommand(arrayOf(a)), a)
        for (a in listOf("--version", "-V", "version")) assertEquals(Command.Version, parseCommand(arrayOf(a)), a)
    }

    @Test
    fun `parseCommand keeps the existing run, import and clone forms`() {
        assertEquals(Command.Run(null), parseCommand(emptyArray()))
        assertEquals(Command.Run(Paths.get("/x/cfg.json")), parseCommand(arrayOf("/x/cfg.json")))
        assertEquals(Command.Import(listOf("a", "b")), parseCommand(arrayOf("import", "a", "b")))
        assertEquals(
            Command.Clone(listOf("r", "d", "v", "--branch", "main")),
            parseCommand(arrayOf("clone", "r", "d", "v", "--branch", "main")),
        )
        assertEquals(Command.Unknown("--bogus"), parseCommand(arrayOf("--bogus")))
    }

    @Test
    fun `usage shows init --demo`() {
        assertTrue("svod-engine init [dir] [--embedder none|onnx-local] [--demo]" in usageText(), usageText())
    }

    @Test
    fun `usage lists every form and the flags`() {
        val u = usageText()
        assertTrue("svod-engine [config.json]" in u, u)
        assertTrue("svod-engine import <config.json> <obsidian-dir> [into]" in u, u)
        assertTrue("svod-engine clone <remote> <dest-dir> <vaultId> [local-branch] [--branch <sync-branch>]" in u, u)
        assertTrue("--help" in u && "--version" in u, u)
    }

    @Test
    fun `import-basic-memory is parsed and listed in the usage`() {
        assertEquals(Command.ImportBasicMemory(listOf("c", "d")), parseCommand(arrayOf("import-basic-memory", "c", "d")))
        val u = usageText()
        assertTrue("svod-engine import-basic-memory <config.json> <basic-memory-dir> [into]" in u, u)
    }

    @Test
    fun `import-claude-memory is parsed and listed in the usage`() {
        assertEquals(Command.ImportClaudeMemory(listOf("c", "d")), parseCommand(arrayOf("import-claude-memory", "c", "d")))
        val u = usageText()
        assertTrue("svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review]" in u, u)
    }

    @Test
    fun `import-notion is parsed and listed in the usage`() {
        assertEquals(Command.ImportNotion(listOf("c", "d")), parseCommand(arrayOf("import-notion", "c", "d")))
        val u = usageText()
        assertTrue("svod-engine import-notion <config.json> <notion-export-dir> [into]" in u, u)
    }

    @Test
    fun `agent-report is parsed and listed in the usage`() {
        assertEquals(
            Command.AgentReport(listOf("c.json", "--since", "2026-01-01", "--json")),
            parseCommand(arrayOf("agent-report", "c.json", "--since", "2026-01-01", "--json")),
        )
        assertTrue("svod-engine agent-report <config.json> [--since <date|instant>] [--vault <id>] [--json]" in usageText(), usageText())
    }

    @Test
    fun `review-digest is parsed and listed in the usage`() {
        assertEquals(
            Command.ReviewDigest(listOf("c.json", "--since", "2026-01-01", "--json")),
            parseCommand(arrayOf("review-digest", "c.json", "--since", "2026-01-01", "--json")),
        )
        assertTrue("svod-engine review-digest <config.json> [--since <date|instant>] [--vault <id>] [--json]" in usageText(), usageText())
        val lines = usageText().lines()
        val start = lines.indexOfFirst { "svod-engine review-digest " in it }
        val block = lines.drop(start + 1).takeWhile { !it.trimStart().startsWith("svod-engine ") }.joinToString("\n")
        assertTrue("works with the engine running" in block, block)
        assertFalse("engine stopped" in block, block)
    }

    @Test
    fun `review-stats is parsed and listed in the usage`() {
        assertEquals(
            Command.ReviewStats(listOf("c.json", "--since", "2026-01-01", "--json")),
            parseCommand(arrayOf("review-stats", "c.json", "--since", "2026-01-01", "--json")),
        )
        assertTrue("svod-engine review-stats <config.json> [--since <date|instant>] [--vault <id>] [--json]" in usageText(), usageText())
        val lines = usageText().lines()
        val start = lines.indexOfFirst { "svod-engine review-stats " in it }
        val block = lines.drop(start + 1).takeWhile { !it.trimStart().startsWith("svod-engine ") }.joinToString("\n")
        assertTrue("works with the engine running" in block, block)
        assertFalse("engine stopped" in block, block)
    }

    private suspend fun SvodEngine.decline(path: String, reason: String) {
        val out = MemoryReview.apply(this, path, MemoryReview.Action.DECLINE, null, Author("Pat", "pat@example.com"), reason)
        assertTrue(out is MemoryReview.ReviewOutcome.Written && out.outcome is WriteOutcome.Success, "$out")
    }

    @Test
    fun `reviewStatsReport works while an engine holds the vault and prints only counts and paths`(): Unit = runBlocking {
        val vault = Files.createTempDirectory("svod-cli-rs-live-")
        val broken = "a.md\n  bot  approved 9.md"
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            val out = engine.write(
                "no.md", "---\nstatus: provisional\ntype: fact\n---\nsecret body words\n", null,
                Author("bot", "bot@agents.svod.local"),
            )
            assertTrue(out is WriteOutcome.Success, "$out")
            engine.decline("no.md", "private reason words")
            engine.propose(broken)
            engine.decline(broken, "other")
            engine.propose("wait.md")

            val (lines, code) = reviewStatsReport(digestConfig(vault), null)
            val text = lines.joinToString("\n")
            assertEquals(0, code)
            assertTrue(lines.first().startsWith("review-stats: 0 approved, 2 declined, 1 waiting"), text)
            assertTrue("waiting covers the whole queue" in lines.first(), text)
            assertTrue("  bot  approved 0  declined 2  waiting 1" in lines, text)
            assertTrue("    no.md" in lines, text)
            assertEquals(4, lines.size, text)
            assertTrue(lines.none { '\n' in it }, text)
            assertFalse("secret body" in text || "private reason" in text, text)

            val (json, _) = reviewStatsReport(digestConfig(vault), "2000-01-01", json = true)
            val obj = Json.parseToJsonElement(json.single()).jsonObject
            assertEquals("review-stats", obj["command"]!!.jsonPrimitive.content)
            assertEquals(0, obj["exitCode"]!!.jsonPrimitive.int)
            val summary = obj["summary"]!!.jsonObject
            assertEquals("2000-01-01", summary["since"]!!.jsonPrimitive.content)
            assertEquals(2, summary["declined"]!!.jsonPrimitive.int)
            assertEquals(1, summary["waiting"]!!.jsonPrimitive.int)
            val agent = obj["agents"]!!.jsonArray.single().jsonObject
            assertEquals("bot", agent["agent"]!!.jsonPrimitive.content)
            assertEquals(listOf(broken, "no.md"), agent["declinedPaths"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertFalse("secret body" in json.single() || "private reason" in json.single(), json.single())

            // Without the agent in the config its author email names nobody.
            val (none, _) = reviewStatsReport(SvodConfig(vaultPath = vault.toString()), null)
            assertTrue("  (no agent)  approved 0  declined 2  waiting 1" in none, none.joinToString("\n"))
        }
    }

    @Test
    fun `reviewStatsReport reads the named vault and refuses a bad vault or since`() {
        val pending = "---\nstatus: provisional\ntype: fact\n---\nbody\n"
        val config = twoVaults(botVault("mine.md" to pending), botVault("a.md" to pending, "b.md" to pending))
        val (json, _) = reviewStatsReport(config, null, json = true, vaultId = "other")
        assertEquals("other", summaryOf(json)["vault"]!!.jsonPrimitive.content)
        assertEquals(2, summaryOf(json)["waiting"]!!.jsonPrimitive.int)
        val (plain, _) = reviewStatsReport(config, null, json = true)
        assertEquals(1, summaryOf(plain)["waiting"]!!.jsonPrimitive.int)

        assertFailsWith<IllegalArgumentException> { reviewStatsReport(config, null, vaultId = "nope") }
        assertFailsWith<IllegalArgumentException> { reviewStatsReport(config, "yesterday") }
        val missing = Files.createTempDirectory("svod-cli-rs-").resolve("nope")
        assertFailsWith<IllegalArgumentException> { reviewStatsReport(SvodConfig(vaultPath = missing.toString()), null) }
        assertFalse(Files.exists(missing))
    }

    @Test
    fun `reviewStatsReport credits an agent for what it wrote before it was bound to a person`() {
        val config = digestConfig(botVault("a.md" to "---\nstatus: provisional\ntype: fact\n---\nbody\n"))
        val bound = config.copy(agents = config.agents.map { it.copy(user = "pat") })
        val (lines, _) = reviewStatsReport(bound, null)
        assertTrue("  bot  approved 0  declined 0  waiting 1" in lines, lines.joinToString("\n"))

        // An address a person uses too does not say which of the two wrote the note.
        val shared = bound.copy(
            users = listOf(SvodConfig.UserSettings(userId = "pat", name = "Pat", email = "Bot@agents.svod.local", keyRef = "k")),
        )
        val (sharedLines, _) = reviewStatsReport(shared, null)
        assertTrue("  (no agent)  approved 0  declined 0  waiting 1" in sharedLines, sharedLines.joinToString("\n"))
    }

    @Test
    fun `reviewStatsReport refuses a shallow clone, where the boundary commit seems to have written every note`() {
        val pending = "---\nstatus: provisional\ntype: fact\n---\nbody\n"
        val vault = botVault("a.md" to pending, "b.md" to pending)
        val shallow = Files.createTempDirectory("svod-cli-rs-shallow-").resolve("vault")
        val clone = ProcessBuilder("git", "clone", "-q", "--depth", "1", vault.toUri().toString(), shallow.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        assertEquals(0, clone.waitFor(), "shallow clone failed")
        val refused = assertFailsWith<IllegalArgumentException> { reviewStatsReport(digestConfig(shallow), null) }
        assertTrue("shallow clone" in refused.message!!, refused.message)
    }

    @Test
    fun `review-stats keeps log lines off stdout and config text out of a parse error`() {
        val dir = Files.createTempDirectory("svod-cli-rs-out-")
        val vault = botVault("one.md" to "---\nstatus: provisional\ntype: fact\n---\nbody\n")
        val stale = dir.resolve("stale.json")
        Files.writeString(
            stale,
            """{"vaults":[{"id":"main","path":"$vault"}],"agents":[{"token":"t","agentId":"bot","role":"WRITE","vaults":["main","gone"]}]}""",
        )
        val (code, out, err) = runCli(dir, "review-stats", "--json", stale.toString(), "--since", "2000-01-01", "--vault", "main")
        assertEquals(0, code, err)
        assertTrue("no longer exist" in err, err)
        assertEquals("review-stats", Json.parseToJsonElement(out).jsonObject["command"]!!.jsonPrimitive.content)

        val broken = dir.resolve("broken.json")
        Files.writeString(broken, """{"agents":[{"token":"sva_do-not-print" "agentId":"bot"}]}""")
        val (brokenCode, brokenOut, brokenErr) = runCli(dir, "review-stats", broken.toString())
        assertEquals(2, brokenCode, brokenErr)
        assertTrue("cannot parse" in brokenErr, brokenErr)
        assertFalse("sva_do-not-print" in brokenOut + brokenErr, brokenErr)

        val (noValue, _, noValueErr) = runCli(dir, "review-stats", stale.toString(), "--since")
        assertEquals(2, noValue, noValueErr)
        assertTrue("--since needs an ISO date or instant" in noValueErr, noValueErr)
    }

    /** A vault config for review-digest tests; `bot` is its only agent. */
    private fun digestConfig(vault: java.nio.file.Path) = SvodConfig(
        vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
        agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "writer")),
    )

    private suspend fun SvodEngine.propose(path: String) {
        val out = write(path, "---\nstatus: provisional\ntype: fact\n---\nbody\n", null, Author("bot", "bot@agents.svod.local"))
        assertTrue(out is WriteOutcome.Success, "$out")
    }

    @Test
    fun `reviewDigestReport works while an engine holds the vault`(): Unit = runBlocking {
        val vault = Files.createTempDirectory("svod-cli-rd-live-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            engine.propose("one.md")
            val (lines, code) = reviewDigestReport(digestConfig(vault), null)
            assertEquals(0, code)
            assertTrue(lines.any { it.endsWith("one.md") }, lines.joinToString("\n"))
            val (json, _) = reviewDigestReport(digestConfig(vault), null, json = true)
            val item = Json.parseToJsonElement(json.single()).jsonObject["items"]!!.jsonArray.single().jsonObject
            assertEquals("one.md", item["path"]!!.jsonPrimitive.content)

            engine.propose("two.md")
            val (again, _) = reviewDigestReport(digestConfig(vault), null)
            assertTrue(again.first().startsWith("review-digest: 2 pending"), again.joinToString("\n"))
        }
    }

    /** Runs the CLI in its own JVM; the exit code, stdout and stderr. */
    private fun runCli(
        dir: java.nio.file.Path,
        vararg args: String,
        env: Map<String, String> = emptyMap(),
    ): Triple<Int, String, String> {
        val out = dir.resolve("stdout.txt")
        val err = dir.resolve("stderr.txt")
        val java = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val proc = ProcessBuilder(listOf(java, "dev.svod.engine.MainKt") + args)
            .redirectOutput(out.toFile())
            .redirectError(err.toFile())
            .apply {
                environment()["CLASSPATH"] = System.getProperty("java.class.path")
                environment()["SVOD_LOG_DIR"] = dir.resolve("logs").toString()
                environment().putAll(env)
            }
            .start()
        // A start that wrongly succeeds parks forever; do not let it block the suite.
        if (!proc.waitFor(60, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            kotlin.test.fail("svod-engine ${args.joinToString(" ")} did not exit: ${Files.readString(err)}")
        }
        return Triple(proc.exitValue(), Files.readString(out), Files.readString(err))
    }

    /** Runs a CLI call that must fail to start: exit 2, one stderr line, no stack trace anywhere. */
    private fun startError(dir: java.nio.file.Path, vararg args: String): String {
        val (code, out, err) = runCli(dir, *args, env = mapOf("SVOD_DISCOVERY_FILE" to dir.resolve("discovery.json").toString()))
        assertEquals(2, code, out + err)
        val all = out + err
        assertFalse("Exception" in all, all)
        assertFalse(all.lines().any { it.startsWith("\tat ") }, all)
        val lines = err.lines().filter { it.isNotBlank() }
        assertEquals(1, lines.size, err)
        assertTrue(lines.single().startsWith("svod-engine: "), err)
        return lines.single()
    }

    private fun startConfig(dir: java.nio.file.Path, appApiPort: Int = 0, mcpPort: Int = 0): String {
        val config = dir.resolve("config.json")
        Files.writeString(
            config,
            """{"vaultPath":"${dir.resolve("vault")}","appApiPort":$appApiPort,"mcpPort":$mcpPort,"hostId":"test",""" +
                """"embedder":{"provider":"none"}}""",
        )
        return config.toString()
    }

    @Test
    fun `review is parsed and listed in the usage`() {
        assertEquals(Command.Review(listOf("c.json", "list")), parseCommand(arrayOf("review", "c.json", "list")))
        assertEquals(Command.Review(emptyList()), parseCommand(arrayOf("review")))
        val u = usageText()
        assertTrue("svod-engine review <config.json>" in u, u)
        val entry = u.substringAfter("svod-engine review <config.json>").substringBefore("\n  svod-engine ")
        assertTrue("SVOD_API_KEY" in entry && "engine running" in entry, entry)
    }

    @Test
    fun `review prints note text as UTF-8 without a UTF-8 locale and keeps log lines off stdout`() {
        dev.svod.engine.api.ApiFixture().use { fx ->
            runBlocking {
                fx.engine.write("memory/fact/x.md", "---\ntype: fact\nstatus: provisional\n---\nНулиране в понеделник\n", null, Author("bot", "b@co"))
            }
            val dir = Files.createTempDirectory("svod-cli-review-")
            val config = dir.resolve("config.json")
            Files.writeString(config, """{"vaultPath":"${dir.resolve("vault")}","embedder":{"provider":"none"}}""")
            val (code, out, err) = runCli(
                dir, "review", config.toString(), "show", "memory/fact/x.md", "--url", "http://127.0.0.1:${fx.port}",
                env = mapOf("LC_ALL" to "C", "SVOD_API_KEY" to ""),
            )
            assertEquals(0, code, err)
            assertTrue("| Нулиране в понеделник" in out.lines(), out)
            assertEquals("path: memory/fact/x.md", out.lines().first(), out)

            val (usage, usageOut, usageErr) = runCli(dir, "review", config.toString(), "approve", "memory/fact/x.md")
            assertEquals(2, usage, usageErr)
            assertEquals("", usageOut)
            assertTrue("--revision" in usageErr, usageErr)
        }
    }

    @Test
    fun `review never stores a reason garbled by a locale without UTF-8`() {
        dev.svod.engine.api.ApiFixture().use { fx ->
            val path = "memory/fact/x.md"
            val text = "---\ntype: fact\nstatus: provisional\n---\nx\n"
            runBlocking { fx.engine.write(path, text, null, Author("bot", "b@co")) }
            val dir = Files.createTempDirectory("svod-cli-review-reason-")
            val config = dir.resolve("config.json")
            Files.writeString(config, """{"vaultPath":"${dir.resolve("vault")}","embedder":{"provider":"none"}}""")
            val revision = runBlocking { fx.engine.read(path)!!.revision }
            val (code, out, err) = runCli(
                dir, "review", config.toString(), "decline", path, "--revision", revision, "--reason", "Не е вярно",
                "--url", "http://127.0.0.1:${fx.port}", env = mapOf("LC_ALL" to "C", "SVOD_API_KEY" to ""),
            )
            val stored = runBlocking { fx.engine.read(path)!!.text }
            // Some platforms decode arguments as UTF-8 in any locale; there the decline goes through intact.
            if (code == 0) {
                assertTrue("Не е вярно" in stored, stored)
            } else {
                assertEquals(2, code, out + err)
                assertTrue("LC_ALL" in err, err)
                assertEquals(text, stored)
            }
        }
    }

    @Test
    fun `parseCommand treats a bare word that is no file as an unknown command`() {
        for (word in listOf("docter", "serve")) assertEquals(Command.Unknown(word), parseCommand(arrayOf(word)))
        for (path in listOf("/x/cfg.json", "cfg.json", "./cfg")) {
            assertEquals(Command.Run(Paths.get(path)), parseCommand(arrayOf(path)))
        }
        val existing = Files.createTempFile(Paths.get(""), "svodcfg", "")
        try {
            val name = existing.fileName.toString()
            assertEquals(Command.Run(Paths.get(name)), parseCommand(arrayOf(name)))
        } finally {
            Files.delete(existing)
        }
        assertEquals(Command.Unknown("--bogus"), parseCommand(arrayOf("--bogus")))
    }

    @Test
    fun `closestCommand suggests a real command or nothing`() {
        val expected = mapOf("docter" to "doctor", "inti" to "init", "import-mem" to "import-mem0", "serve" to null)
        for ((word, suggestion) in expected) {
            assertEquals(suggestion, closestCommand(word), word)
            if (suggestion != null) {
                val parsed = parseCommand(arrayOf(suggestion))
                assertFalse(parsed is Command.Unknown || parsed is Command.Run, suggestion)
            }
        }
    }

    @Test
    fun `a mistyped command prints one line with a suggestion`() {
        val line = startError(Files.createTempDirectory("svod-cli-start-"), "docter")
        assertTrue("unknown command" in line && "doctor" in line && "--help" in line, line)
    }

    @Test
    fun `a missing config file points to init`() {
        val dir = Files.createTempDirectory("svod-cli-start-")
        val missing = dir.resolve("config.json").toString()
        val line = startError(dir, missing)
        assertTrue(missing in line && "svod-engine init" in line, line)
    }

    @Test
    fun `no command prints config text from a malformed config`() {
        val dir = Files.createTempDirectory("svod-cli-start-")
        val broken = dir.resolve("config.json")
        Files.writeString(broken, """{"agents":[{"token":"$plantedToken" "agentId":"bot"}]}""")
        val line = startError(dir, broken.toString())
        assertTrue("svod-engine doctor" in line, line)
        assertFalse(plantedToken in line, line)
        for (command in listOf("doctor", "lint")) {
            val (code, out, err) = runCli(dir, command, broken.toString())
            assertTrue(code != 0, out + err)
            assertFalse(plantedToken in out + err, out + err)
        }
    }

    @Test
    fun `validation errors are one line that points to doctor`() {
        val dir = Files.createTempDirectory("svod-cli-start-")
        val config = dir.resolve("config.json")
        Files.writeString(config, """{"vaultPath":"${dir.resolve("vault")}","appApiPort":70000,"embedder":{"provider":"magic"}}""")
        val line = startError(dir, config.toString())
        assertTrue("appApiPort out of range" in line && "embedder.provider" in line, line)
        assertTrue("svod-engine doctor" in line, line)
    }

    @Test
    fun `a busy port is one line naming the field and port`() {
        java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { held ->
            val port = held.localPort
            for (field in listOf("appApiPort", "mcpPort")) {
                val dir = Files.createTempDirectory("svod-cli-start-")
                val config = if (field == "appApiPort") startConfig(dir, appApiPort = port) else startConfig(dir, mcpPort = port)
                val line = startError(dir, config)
                assertTrue(field in line && "$port" in line && "svod-engine doctor" in line, line)
            }
        }
    }

    @Test
    fun `a locked vault is one line that says to stop the other engine`() {
        val dir = Files.createTempDirectory("svod-cli-start-")
        val config = startConfig(dir)
        SvodEngine.open(dir.resolve("vault"), CoroutineScope(SupervisorJob() + Dispatchers.Default)).use {
            val line = startError(dir, config)
            assertTrue("locked" in line && "stop the other engine" in line, line)
        }
    }

    @Test
    fun `startErrorLine maps expected failures to one line and leaves bugs alone`() {
        val config = SvodConfig(vaultPath = "/tmp/v")
        val bind = RuntimeException("start failed", java.net.BindException("Address already in use"))
        val port = startErrorLine(bind, config, null)!!
        assertTrue("appApiPort" in port && "mcpPort" in port && "Address already in use" in port, port)
        val multi = startErrorLine(IllegalStateException("first\n - second"), config, null)!!
        assertTrue("first; second" in multi && '\n' !in multi, multi)
        assertNull(startErrorLine(NullPointerException("boom"), config, null))
        // After the config loaded, a parse error is a damaged state file that only the stack trace can identify.
        assertNull(startErrorLine(kotlinx.serialization.SerializationException("bad"), config, null))
    }

    @Test
    fun `startErrorLine says why a path failed, not only which one`() {
        val config = SvodConfig(vaultPath = "/tmp/v")
        val missing = startErrorLine(java.nio.file.NoSuchFileException("/run/token"), config, null)!!
        assertTrue("no such file or folder: /run/token" in missing, missing)
        val denied = startErrorLine(java.nio.file.AccessDeniedException("/srv/vault"), config, null)!!
        assertTrue("permission denied: /srv/vault" in denied, denied)
        val silent = startErrorLine(java.nio.channels.ClosedChannelException(), config, null)!!
        assertTrue("ClosedChannelException" in silent, silent)
    }

    @Test
    fun `a missing token file is one line that says it was not found`() {
        val dir = Files.createTempDirectory("svod-cli-start-")
        val token = dir.resolve("no-token")
        val config = dir.resolve("config.json")
        Files.writeString(
            config,
            """{"vaultPath":"${dir.resolve("vault")}","appApiPort":0,"mcpPort":0,"embedder":{"provider":"none"},""" +
                """"agents":[{"token":"file:$token","agentId":"a","role":"WRITE"}]}""",
        )
        val (code, out, err) = runCli(dir, config.toString(), env = mapOf("SVOD_DISCOVERY_FILE" to dir.resolve("discovery.json").toString()))
        assertEquals(2, code, out + err)
        assertFalse((out + err).lines().any { it.startsWith("\tat ") }, out + err)
        // The vault is open by now, so the JVM and Lucene may have printed their own notices on stderr.
        val line = err.lines().single { it.startsWith("svod-engine: ") }
        assertTrue("no such file or folder: $token" in line && "svod-engine doctor" in line, line)
    }

    @Test
    fun `review-digest counts a note with a Cyrillic path without a UTF-8 locale, as under cron`() {
        val dir = Files.createTempDirectory("svod-cli-rd-locale-")
        val vault = dir.resolve("vault")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking { engine.propose("бележки/заявка.md") }
        }
        val config = dir.resolve("config.json")
        Files.writeString(config, """{"vaultPath":"$vault","embedder":{"provider":"none"}}""")
        val (code, out, err) = runCli(dir, "review-digest", config.toString(), "--json", env = mapOf("LC_ALL" to "C"))
        assertEquals(0, code, err)
        val summary = Json.parseToJsonElement(out).jsonObject["summary"]!!.jsonObject
        assertEquals("1", summary["pending"]!!.jsonPrimitive.content, out)
    }

    @Test
    fun `review-digest keeps log lines off stdout and config text out of a parse error`() {
        val dir = Files.createTempDirectory("svod-cli-rd-out-")
        val vault = dir.resolve("vault")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking { engine.propose("one.md") }
        }
        // A grant to a vault that is gone is only a logged warning on a loopback engine.
        val stale = dir.resolve("stale.json")
        Files.writeString(
            stale,
            """{"vaults":[{"id":"main","path":"$vault"}],"agents":[{"token":"t","agentId":"bot","role":"WRITE","vaults":["main","gone"]}]}""",
        )
        val (code, out, err) = runCli(dir, "review-digest", stale.toString(), "--json")
        assertEquals(0, code, err)
        assertTrue("no longer exist" in err, err)
        assertEquals("review-digest", Json.parseToJsonElement(out).jsonObject["command"]!!.jsonPrimitive.content)

        val broken = dir.resolve("broken.json")
        Files.writeString(broken, """{"agents":[{"token":"sva_do-not-print" "agentId":"bot"}]}""")
        val (brokenCode, brokenOut, brokenErr) = runCli(dir, "review-digest", broken.toString())
        assertEquals(2, brokenCode, brokenErr)
        assertTrue("cannot parse" in brokenErr, brokenErr)
        assertFalse("sva_do-not-print" in brokenOut + brokenErr, brokenErr)
    }

    @Test
    fun `reviewDigestReport keeps a path with a line break on one line`() {
        val vault = Files.createTempDirectory("svod-cli-rd-break-")
        val path = "a.md\n  0d  alice  b.md"
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking { engine.propose(path) }
        }
        val (lines, _) = reviewDigestReport(digestConfig(vault), null)
        assertEquals(2, lines.size, lines.joinToString("\n"))
        assertTrue(lines.none { '\n' in it }, lines.joinToString("\n"))
        val (json, _) = reviewDigestReport(digestConfig(vault), null, json = true)
        val item = Json.parseToJsonElement(json.single()).jsonObject["items"]!!.jsonArray.single().jsonObject
        assertEquals(path, item["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun `reviewDigestReport writes nothing to a closed vault`() {
        val vault = Files.createTempDirectory("svod-cli-rd-closed-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking { engine.propose("one.md") }
        }
        val note = vault.resolve("one.md")
        Files.writeString(note, "edited by hand, not committed\n")
        val gitConfig = vault.resolve(".git/config")
        Files.writeString(gitConfig, Files.readString(gitConfig) + "# kept as written\n")
        val configBytes = Files.readAllBytes(gitConfig)
        Files.deleteIfExists(vault.resolve(".svod/lock"))
        val head = GitCli.run(vault, "rev-parse", "HEAD").second
        val commits = GitCli.commitCount(vault)

        val (lines, _) = reviewDigestReport(digestConfig(vault), null)

        assertTrue(lines.first().startsWith("review-digest: 1 pending"), lines.joinToString("\n"))
        assertEquals(head, GitCli.run(vault, "rev-parse", "HEAD").second)
        assertEquals(commits, GitCli.commitCount(vault))
        assertTrue(configBytes.contentEquals(Files.readAllBytes(gitConfig)), Files.readString(gitConfig))
        assertEquals("edited by hand, not committed\n", Files.readString(note))
        assertFalse(Files.exists(vault.resolve(".svod/lock")))
    }

    @Test
    fun `reviewDigestReport refuses a missing vault and a bad since, and prints text and JSON`() {
        val missing = Files.createTempDirectory("svod-cli-rd-").resolve("nope")
        val none = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = missing.toString())))
        assertFailsWith<IllegalArgumentException> { reviewDigestReport(none, null) }
        assertFalse(Files.exists(missing))

        val vault = Files.createTempDirectory("svod-cli-rd-vault-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val out = engine.write("m.md", "---\nstatus: provisional\ntype: fact\n---\nsecret body words\n", null, Author("bot", "bot@agents.svod.local"))
                assertTrue(out is WriteOutcome.Success, "$out")
            }
        }
        val cfg = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "writer")),
        )
        assertFailsWith<IllegalArgumentException> { reviewDigestReport(cfg, "yesterday") }
        val now = System.currentTimeMillis() / 1000 + 3 * 86400
        val (lines, code) = reviewDigestReport(cfg, null, nowEpoch = now)
        assertEquals(0, code)
        assertTrue(lines.first().startsWith("review-digest: 1 pending"), lines.joinToString("\n"))
        assertTrue(lines.any { it.contains("3d") && it.contains("bot") && it.contains("m.md") }, lines.joinToString("\n"))
        assertFalse(lines.any { "secret body" in it })

        val (jl, jc) = reviewDigestReport(cfg, null, json = true, nowEpoch = now)
        assertEquals(0, jc)
        val obj = Json.parseToJsonElement(jl.single()).jsonObject
        assertEquals("review-digest", obj["command"]!!.jsonPrimitive.content)
        val item = obj["items"]!!.jsonArray.single().jsonObject
        assertEquals("m.md", item["path"]!!.jsonPrimitive.content)
        assertEquals("bot", item["agent"]!!.jsonPrimitive.content)
        assertEquals(3, item["waitDays"]!!.jsonPrimitive.int)

        val (none2, _) = reviewDigestReport(cfg, "2999-01-01", nowEpoch = now)
        assertTrue(none2.first().contains("1 pending") && none2.first().contains("0 shown"), none2.joinToString("\n"))
    }

    @Test
    fun `review-digest usage lists the chat reminder flags`() {
        val line = "svod-engine review-digest <config.json> [--since <date|instant>] [--vault <id>] [--json] " +
            "[--links [--url <base>]] [--format chat] [--quiet-if-empty]"
        assertTrue(line in usageText(), usageText())
    }

    @Test
    fun `parseReviewDigestArgs accepts flags anywhere and rejects bad usage`() {
        val all = ReviewDigestArgs(
            "c.json", since = "2026-01-01", vaultId = "v", links = true, url = "https://m.example.com",
            chat = true, quietIfEmpty = true,
        )
        assertEquals(
            all,
            parseReviewDigestArgs(
                listOf(
                    "--links", "--url", "https://m.example.com", "--format", "chat", "c.json",
                    "--quiet-if-empty", "--since", "2026-01-01", "--vault", "v",
                ),
            ),
        )
        assertEquals(ReviewDigestArgs("c.json"), parseReviewDigestArgs(listOf("c.json")))
        assertEquals(ReviewDigestArgs("c.json", json = true), parseReviewDigestArgs(listOf("--json", "c.json")))
        val bad = listOf(
            emptyList(),
            listOf("c.json", "d.json"),
            listOf("c.json", "--url", "https://m.example.com"),
            listOf("c.json", "--links", "--url"),
            listOf("c.json", "--links", "--url", "--json"),
            listOf("c.json", "--format"),
            listOf("c.json", "--format", "slack"),
            listOf("c.json", "--format", "chat", "--json"),
            listOf("c.json", "--json", "--json"),
            listOf("c.json", "--links", "--links"),
            listOf("c.json", "--links", "--url", "http://a", "--url", "http://b"),
            listOf("c.json", "--format", "chat", "--format", "chat"),
            listOf("c.json", "--quiet-if-empty", "--quiet-if-empty"),
            listOf("c.json", "--since", "2026-01-01", "--since", "2026-01-02"),
            listOf("c.json", "--vault", "a", "--vault", "b"),
            listOf("c.json", "--nope"),
        )
        for (argv in bad) assertNull(parseReviewDigestArgs(argv), argv.toString())

        for ((argv, message) in listOf(
            listOf("c.json", "--vault") to "--vault needs a vault id",
            listOf("c.json", "--since", "--json") to "--since needs an ISO date or instant",
        )) {
            val said = mutableListOf<String>()
            assertNull(parseReviewDigestArgs(argv) { said += it })
            assertEquals(listOf(message), said)
        }
    }

    private fun queuedVault(vararg paths: String): java.nio.file.Path =
        botVault(*paths.map { it to "---\nstatus: provisional\ntype: fact\n---\nsecret body words\n" }.toTypedArray())

    private fun itemsOf(lines: List<String>) =
        Json.parseToJsonElement(lines.single()).jsonObject["items"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun `reviewDigestReport adds an encoded viewer link per item only with links`() {
        val config = digestConfig(queuedVault("notes/a b+c бележка.md"))
        val link = "http://127.0.0.1:7517/#review=notes/a%20b%2Bc%20%D0%B1%D0%B5%D0%BB%D0%B5%D0%B6%D0%BA%D0%B0.md"

        val (text, _) = reviewDigestReport(config, null, links = true)
        assertEquals(3, text.size, text.joinToString("\n"))
        assertTrue(text[1].endsWith("notes/a b+c бележка.md"), text[1])
        assertEquals("      $link", text[2])
        val (json, _) = reviewDigestReport(config, null, json = true, links = true)
        assertEquals(link, itemsOf(json).single()["reviewUrl"]!!.jsonPrimitive.content)

        val (plain, _) = reviewDigestReport(config, null)
        assertEquals(2, plain.size, plain.joinToString("\n"))
        assertFalse(plain.any { "http" in it }, plain.joinToString("\n"))
        val (plainJson, _) = reviewDigestReport(config, null, json = true)
        assertNull(itemsOf(plainJson).single()["reviewUrl"])
        val (chat, _) = reviewDigestReport(config, null, chat = true)
        assertFalse("http" in chat.single(), chat.single())
    }

    @Test
    fun `reviewDigestReport links use the config address or the url option`() {
        val base = digestConfig(queuedVault("one.md"))
        fun linkOf(config: SvodConfig, url: String? = null) =
            itemsOf(reviewDigestReport(config, null, json = true, links = true, url = url).first)
                .single()["reviewUrl"]!!.jsonPrimitive.content

        val tls = SvodConfig.TlsSettings("ks.p12", "env:KS_PASS", "svod", "env:KEY_PASS")
        assertEquals(
            "https://memory.example.com:4321/#review=one.md",
            linkOf(base.copy(host = "memory.example.com", appApiTls = tls, appApiPort = 4321)),
        )
        for (config in listOf(
            base.copy(host = "0.0.0.0"),
            base.copy(publicMcpUrl = "https://memory.example.com/mcp"),
            base.copy(webViewer = false),
            base.copy(appApiPort = 0),
        )) {
            val e = assertFailsWith<IllegalArgumentException> { linkOf(config) }
            assertTrue("--url" in e.message!!, e.message)
            assertEquals("https://v.example.com/#review=one.md", linkOf(config, "https://v.example.com"))
        }
        assertEquals("https://v.example.com/svod/#review=one.md", linkOf(base, "https://v.example.com/svod/"))
        for (url in listOf(
            "v.example.com", "ftp://v.example.com", "file:///tmp/x", "https://", "http://a b", "https://v.example.com/?a=1",
            "https://v.example.com/#x", "https://pat:hunter2@v.example.com", "https://pat:hunter2@my_host",
        )) {
            val e = assertFailsWith<IllegalArgumentException>(url) { linkOf(base, url) }
            assertTrue("--url" in e.message!!, e.message)
            assertFalse("hunter2" in e.message!!, e.message)
        }
    }

    @Test
    fun `reviewDigestReport refuses links for a vault that is not the default`() {
        val config = twoVaults(queuedVault("mine.md"), queuedVault("theirs.md"))
        for (url in listOf(null, "https://v.example.com")) {
            assertFailsWith<IllegalArgumentException> {
                reviewDigestReport(config, null, vaultId = "other", links = true, url = url)
            }
        }
        val (lines, _) = reviewDigestReport(config, null, vaultId = "main", links = true)
        assertTrue(lines.any { it.endsWith("#review=mine.md") }, lines.joinToString("\n"))
    }

    @Test
    fun `reviewDigestReport is quiet only when the whole queue is empty`() {
        val empty = digestConfig(botVault("plain.md" to "fine\n"))
        assertEquals(emptyList<String>() to 0, reviewDigestReport(empty, null, quietIfEmpty = true))
        assertEquals(emptyList<String>() to 0, reviewDigestReport(empty, null, json = true, quietIfEmpty = true))
        assertEquals(emptyList<String>() to 0, reviewDigestReport(empty, null, chat = true, quietIfEmpty = true))
        assertEquals(listOf("review-digest: nothing awaits review"), reviewDigestReport(empty, null).first)
        assertTrue("nothing awaits review" in reviewDigestReport(empty, null, chat = true).first.single())

        val waiting = digestConfig(queuedVault("one.md"))
        for ((json, chat) in listOf(false to false, true to false, false to true)) {
            val (lines, _) = reviewDigestReport(waiting, "2999-01-01", json = json, chat = chat, quietIfEmpty = true)
            assertTrue(lines.isNotEmpty(), "json=$json chat=$chat")
        }
    }

    @Test
    fun `review-digest chat output is one JSON object and quiet prints nothing`() {
        val dir = Files.createTempDirectory("svod-cli-rd-chat-")
        val vault = queuedVault("one.md")
        // A grant to a vault that is gone is only a logged warning on a loopback engine.
        val config = dir.resolve("config.json")
        Files.writeString(
            config,
            """{"vaults":[{"id":"main","path":"$vault"}],"agents":[{"token":"t","agentId":"bot","role":"WRITE","vaults":["main","gone"]}]}""",
        )
        val (code, out, err) = runCli(
            dir, "review-digest", config.toString(), "--format", "chat", "--links", env = mapOf("LC_ALL" to "C.UTF-8"),
        )
        assertEquals(0, code, err)
        assertTrue("no longer exist" in err, err)
        val obj = Json.parseToJsonElement(out.trim()).jsonObject
        assertEquals(setOf("text"), obj.keys)
        val text = obj["text"]!!.jsonPrimitive.content
        assertTrue("#review=one.md|Review>" in text, text)
        assertFalse("secret body" in out, out)

        val emptyVault = botVault("plain.md" to "fine\n")
        val emptyConfig = dir.resolve("empty.json")
        Files.writeString(emptyConfig, """{"vaultPath":"$emptyVault","embedder":{"provider":"none"}}""")
        val (quietCode, quietOut, quietErr) = runCli(dir, "review-digest", emptyConfig.toString(), "--format", "chat", "--quiet-if-empty")
        assertEquals(0, quietCode, quietErr)
        assertEquals("", quietOut)

        val broken = dir.resolve("broken.json")
        Files.writeString(broken, """{"agents":[{"token":"sva_do-not-print" "agentId":"bot"}]}""")
        val (brokenCode, brokenOut, brokenErr) = runCli(dir, "review-digest", broken.toString(), "--format", "chat", "--quiet-if-empty")
        assertEquals(2, brokenCode, brokenErr)
        assertEquals("", brokenOut)
        assertFalse("sva_do-not-print" in brokenErr, brokenErr)
    }

    @Test
    fun `agentReportReport refuses a missing vault without creating it`() {
        val missing = Files.createTempDirectory("svod-cli-ar-").resolve("nope")
        val cfg = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = missing.toString())))
        assertFailsWith<IllegalArgumentException> { agentReportReport(cfg, null) }
        assertFalse(Files.exists(missing))
        val vault = seedVault()
        val ok = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))
        assertFailsWith<IllegalArgumentException> { agentReportReport(ok, "yesterday") }
    }

    @Test
    fun `add-agent is parsed and listed in the usage`() {
        assertEquals(Command.AddAgent(listOf("c.json", "bot")), parseCommand(arrayOf("add-agent", "c.json", "bot")))
        val line = "svod-engine add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] " +
            "[--vault ID]... [--write-path FOLDER]..."
        assertTrue(line in usageText(), usageText())
    }

    @Test
    fun `parseAddAgentArgs accepts options anywhere and rejects bad usage`() {
        val parsed = parseAddAgentArgs(
            listOf("--vault", "a", "c.json", "--role", "READ_ONLY", "bot", "--vault", "b", "--name", "My bot", "--write-path", "x", "--write-path", "y"),
        )
        assertEquals(
            AddAgentArgs("c.json", "bot", role = "READ_ONLY", name = "My bot", vaults = listOf("a", "b"), writePaths = listOf("x", "y")),
            parsed,
        )
        assertEquals(AddAgentArgs("c.json", "bot"), parseAddAgentArgs(listOf("c.json", "bot")))
        val bad = listOf(
            listOf("c.json", "bot", "--force"),
            listOf("c.json", "bot", "--role=WRITE"),
            listOf("c.json", "bot", "--name"),
            listOf("c.json", "bot", "--vault", "--name", "n"),
            listOf("c.json", "bot", "--role", "WRITE", "--role", "WRITE"),
            listOf("c.json", "bot", "--name", "a", "--name", "b"),
            listOf("c.json"),
            listOf("c.json", "bot", "extra"),
        )
        for (argv in bad) assertNull(parseAddAgentArgs(argv), argv.toString())
    }

    @Test
    fun `addAgentReport prints the client setup for the new token only`() {
        val first = ConfigInit.write(Files.createTempDirectory("svod-add"))
        val (lines, code) = addAgentReport(AddAgentArgs(first.configPath.toString(), "second"))
        val out = lines.joinToString("\n")

        assertEquals(0, code, out)
        val config = SvodConfig.loadOrThrowValidated(first.configPath)
        val token = config.agents.single { it.agentId == "second" }.token
        assertTrue(ConfigInit.clientSetup(config, token) in out, out)
        assertFalse(first.token in out, "the first agent's token must not be printed")
        assertFalse("replace the host" in out, out)
        assertFalse("chmod 600" in out, out)
    }

    @Test
    fun `addAgentReport says when a missing vault folder hides a running engine`() {
        val first = ConfigInit.write(Files.createTempDirectory("svod-add"))
        val vault = Paths.get(SvodConfig.load(first.configPath).vaultPath!!)
        val path = first.configPath.toString()
        val missing = addAgentReport(AddAgentArgs(path, "second")).first.joinToString("\n")
        assertTrue("vault folder $vault does not exist here" in missing, missing)
        Files.createDirectories(vault)
        val present = addAgentReport(AddAgentArgs(path, "third")).first.joinToString("\n")
        assertFalse("does not exist here" in present, present)
    }

    @Test
    fun `addAgentReport warns when other users can read the config`() {
        val path = ConfigInit.write(Files.createTempDirectory("svod-add")).configPath
        if (Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView::class.java) == null) return
        Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        val (lines, code) = addAgentReport(AddAgentArgs(path.toString(), "second"))
        assertEquals(0, code)
        assertTrue(lines.any { "warning" in it && "chmod 600" in it }, lines.joinToString("\n"))
    }

    @Test
    fun `addAgentReport says to stop the engine and never echoes a broken config`() {
        val first = ConfigInit.write(Files.createTempDirectory("svod-add"))
        val vault = Files.createDirectories(Paths.get(SvodConfig.load(first.configPath).vaultPath!!))
        val path = first.configPath.toString()
        dev.svod.engine.core.VaultLock.acquire(vault).use {
            val (lines, code) = addAgentReport(AddAgentArgs(path, "second"))
            assertEquals(2, code)
            assertTrue(lines.any { "stop the engine" in it }, lines.joinToString("\n"))
        }

        Files.writeString(first.configPath, """{"agents":[{"token":"$plantedToken" """)
        val (lines, code) = addAgentReport(AddAgentArgs(path, "second"))
        val out = lines.joinToString("\n")
        assertEquals(2, code, out)
        assertTrue("svod-engine doctor" in out, out)
        assertFalse(plantedToken in out, out)
    }

    @Test
    fun `rotate-token is parsed and listed in the usage`() {
        assertEquals(Command.RotateToken(listOf("c.json", "bot")), parseCommand(arrayOf("rotate-token", "c.json", "bot")))
        assertTrue("svod-engine rotate-token <config.json> <agentId>" in usageText(), usageText())
    }

    @Test
    fun `parseRotateTokenArgs accepts exactly two positionals`() {
        assertEquals(RotateTokenArgs("c.json", "bot"), parseRotateTokenArgs(listOf("c.json", "bot")))
        val bad = listOf(
            emptyList(),
            listOf("c.json"),
            listOf("c.json", "bot", "extra"),
            listOf("c.json", "--force"),
            listOf("c.json", "bot", "--json"),
            listOf("-x", "bot"),
        )
        for (argv in bad) assertNull(parseRotateTokenArgs(argv), argv.toString())
    }

    /** A config with agents "agent" and "second"; returns the path. */
    private fun twoAgents(): java.nio.file.Path {
        val path = ConfigInit.write(Files.createTempDirectory("svod-rotate")).configPath
        ConfigInit.addAgent(path, "second")
        return path
    }

    /** Replaces the value of [key] for the first agent in the config at [path]. */
    private fun setFirstAgent(path: java.nio.file.Path, key: String, value: String) {
        val root = Json.parseToJsonElement(Files.readString(path)).jsonObject
        val agents = root.getValue("agents").jsonArray.mapIndexed { i, a ->
            if (i == 0) JsonObject(a.jsonObject + (key to JsonPrimitive(value))) else a
        }
        Files.writeString(path, JsonObject(root + ("agents" to JsonArray(agents))).toString())
    }

    @Test
    fun `rotateTokenReport prints the client setup for the new token only`() {
        val path = twoAgents()
        val old = SvodConfig.load(path).agents.map { it.token }
        val (lines, code) = rotateTokenReport(RotateTokenArgs(path.toString(), "agent"))
        val out = lines.joinToString("\n")

        assertEquals(0, code, out)
        val config = SvodConfig.loadOrThrowValidated(path)
        val token = config.agents.single { it.agentId == "agent" }.token
        assertTrue(ConfigInit.clientSetup(config, token) in out, out)
        for (t in old) assertFalse(t in out, "neither the old token nor another agent's may be printed")
        assertTrue("agent 'agent'" in out && path.toAbsolutePath().toString() in out, out)
        assertTrue("old token stops working" in out, out)
        assertTrue("Start the engine: svod-engine " in out, out)
        assertFalse("chmod 600" in out, out)
        assertFalse("expired" in out, out)
    }

    @Test
    fun `rotateTokenReport names the token file of a file ref`() {
        val path = twoAgents()
        val tokenFile = Files.writeString(path.resolveSibling("agent.token"), "old-file-value")
        setFirstAgent(path, "token", "file:$tokenFile")
        val (lines, code) = rotateTokenReport(RotateTokenArgs(path.toString(), "agent"))
        val out = lines.joinToString("\n")

        assertEquals(0, code, out)
        assertTrue(tokenFile.toAbsolutePath().toString() in out, out)
        assertTrue(Files.readString(tokenFile) in out, out)
        assertFalse("old-file-value" in out, out)
        assertFalse("relative path" in out, out)
    }

    @Test
    fun `rotateTokenReport says a relative file ref depends on the current folder`() {
        val path = twoAgents()
        val tokenFile = path.toAbsolutePath().resolveSibling("agent.token")
        val relative = Paths.get("").toAbsolutePath().relativize(tokenFile)
        setFirstAgent(path, "token", "file:$relative")

        val (missing, refusedCode) = rotateTokenReport(RotateTokenArgs(path.toString(), "agent"))
        assertEquals(2, refusedCode, missing.toString())
        assertTrue("folder the engine is started in" in missing.single() && "create it" !in missing.single(), missing.toString())

        Files.writeString(tokenFile, "old-file-value")
        val (lines, code) = rotateTokenReport(RotateTokenArgs(path.toString(), "agent"))
        val out = lines.joinToString("\n")
        assertEquals(0, code, out)
        assertTrue("relative path" in out && "old token stays valid" in out, out)
        assertTrue(Files.readString(tokenFile) in out, out)
    }

    @Test
    fun `rotateTokenReport says an expired agent will still be refused`() {
        val path = twoAgents()
        fun report() = rotateTokenReport(RotateTokenArgs(path.toString(), "agent")).first.joinToString("\n")

        setFirstAgent(path, "expiresAt", "2020-01-01T00:00:00Z")
        val past = report()
        assertTrue("expired at 2020-01-01T00:00:00Z" in past && "still be refused" in past, past)
        assertEquals("2020-01-01T00:00:00Z", SvodConfig.load(path).agents.first().expiresAt)

        setFirstAgent(path, "expiresAt", "2999-01-01T00:00:00Z")
        val future = report()
        assertFalse("expired" in future || "still be refused" in future, future)
    }

    @Test
    fun `rotateTokenReport exits 2 on a refusal and never echoes a broken config`() {
        val path = twoAgents()
        val vault = Files.createDirectories(Paths.get(SvodConfig.load(path).vaultPath!!))
        fun refused(agentId: String = "agent"): String {
            val (lines, code) = rotateTokenReport(RotateTokenArgs(path.toString(), agentId))
            val out = lines.joinToString("\n")
            assertEquals(2, code, out)
            assertTrue(out.startsWith("svod-engine rotate-token: "), out)
            return out
        }

        assertTrue("svod-engine agents" in refused("nobody"))
        dev.svod.engine.core.VaultLock.acquire(vault).use {
            val out = refused()
            assertTrue("stop the engine" in out && "PUT /api/v1/agents/{id}" in out, out)
        }

        setFirstAgent(path, "token", "env:SVOD_ROTATE_TEST")
        val env = refused()
        assertTrue("SVOD_ROTATE_TEST" in env && "restart" in env, env)
        assertFalse("sva_" in env, env)

        setFirstAgent(path, "token", "keychain:svod/agent")
        val keychain = refused()
        assertTrue("Keychain" in keychain && "restart" in keychain, keychain)
        assertFalse("sva_" in keychain, keychain)

        Files.writeString(path, """{"agents":[{"token":"$plantedToken" """)
        val broken = refused()
        assertTrue("svod-engine doctor" in broken, broken)
        assertFalse(plantedToken in broken, broken)
    }

    @Test
    fun `rotateTokenReport warns about a readable token holder and a hidden engine`() {
        val path = twoAgents()
        val vault = Paths.get(SvodConfig.load(path).vaultPath!!)
        fun report() = rotateTokenReport(RotateTokenArgs(path.toString(), "agent")).first.joinToString("\n")

        val missing = report()
        assertTrue("vault folder $vault does not exist here" in missing, missing)
        assertTrue("old token" in missing && "write the old config back" in missing, missing)
        Files.createDirectories(vault)
        assertFalse("does not exist here" in report())

        if (Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView::class.java) == null) return
        val open = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--")
        Files.setPosixFilePermissions(path, open)
        val literal = report()
        assertTrue("warning" in literal && "chmod 600" in literal, literal)

        val tokenFile = Files.writeString(path.resolveSibling("agent.token"), "old-file-value")
        Files.setPosixFilePermissions(tokenFile, open)
        setFirstAgent(path, "token", "file:$tokenFile")
        val file = report()
        assertTrue("warning" in file && tokenFile.toString() in file, file)
        assertFalse("chmod 600" in file, file)
    }

    @Test
    fun `agents is parsed and listed in the usage`() {
        assertEquals(Command.Agents(listOf("c.json", "--json")), parseCommand(arrayOf("agents", "c.json", "--json")))
        assertTrue("svod-engine agents <config.json> [--json]" in usageText(), usageText())
    }

    @Test
    fun `restore-check is parsed and listed in the usage`() {
        assertEquals(Command.RestoreCheck(listOf("c.json")), parseCommand(arrayOf("restore-check", "c.json")))
        assertTrue("svod-engine restore-check <config.json> [--vault <id>] [--json]" in usageText(), usageText())
    }

    @Test
    fun `agentsReport prints text and JSON`() {
        val vault = seedVault()
        val cfg = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = plantedToken, agentId = "bot", role = "WRITE")),
        )
        // The vault lock is held: the report must still work.
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use {
            val (lines, code) = agentsReport(cfg)
            assertEquals(0, code)
            assertTrue(lines.first().startsWith("agents:"), lines.joinToString("\n"))
            assertTrue(lines.any { it.trimStart().startsWith("bot  ") }, lines.joinToString("\n"))
            assertFalse(plantedToken in lines.joinToString("\n"))

            val (jl, jc) = agentsReport(cfg, json = true)
            assertEquals(0, jc)
            assertFalse(plantedToken in jl.single())
            assertEquals("agents", Json.parseToJsonElement(jl.single()).jsonObject["command"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `agentReportReport prints text and JSON`() {
        val vault = Files.createTempDirectory("svod-cli-ar-vault-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val out = engine.write("x.md", "hi\n", null, Author("bot", "bot@agents.svod.local"))
                assertTrue(out is WriteOutcome.Success, "$out")
            }
        }
        AuditLog(AuditLog.fileFor(vault)).record("bot", "write", "blocked", "x.md")
        val cfg = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "writer")),
        )
        val (lines, code) = agentReportReport(cfg, null)
        assertEquals(0, code)
        assertTrue(lines.first().startsWith("agent-report:"), lines.joinToString("\n"))
        assertTrue(lines.any { it.trimStart().startsWith("bot  commits 1") && "blocked 1" in it }, lines.joinToString("\n"))

        val (jl, jc) = agentReportReport(cfg, null, json = true)
        assertEquals(0, jc)
        val obj = Json.parseToJsonElement(jl.single()).jsonObject
        assertEquals("agent-report", obj["command"]!!.jsonPrimitive.content)
        val row = obj["agents"]!!.jsonArray.single().jsonObject
        assertEquals("bot", row["agent"]!!.jsonPrimitive.content)
        assertEquals(1, row["commits"]!!.jsonPrimitive.int)
        assertEquals(1, row["audit"]!!.jsonObject["blocked"]!!.jsonPrimitive.int)
    }

    @Test
    fun `doctor is parsed with or without a config and listed in the usage`() {
        assertEquals(Command.Doctor(emptyList()), parseCommand(arrayOf("doctor")))
        assertEquals(Command.Doctor(listOf("/x/cfg.json")), parseCommand(arrayOf("doctor", "/x/cfg.json")))
        val u = usageText()
        assertTrue("svod-engine doctor [config.json] [--json]" in u, u)
        assertTrue("--connect [--agent ID]" in u, u)
    }

    @Test
    fun `doctor arguments take --connect, --agent and --json in any order`() {
        assertEquals(DoctorArgs(false, false, null, null), parseDoctorArgs(emptyList()))
        assertEquals(DoctorArgs(true, true, "bot", "c.json"), parseDoctorArgs(listOf("c.json", "--connect", "--agent", "bot", "--json")))
        assertEquals(DoctorArgs(true, true, "bot", "c.json"), parseDoctorArgs(listOf("--agent", "bot", "--json", "--connect", "c.json")))
        assertEquals(DoctorArgs(false, true, null, "c.json"), parseDoctorArgs(listOf("--connect", "c.json")))
        listOf(
            listOf("c.json", "--agent", "bot"),
            listOf("c.json", "--connect", "--agent"),
            listOf("c.json", "--connect", "--agent", "--json"),
            listOf("c.json", "--connect", "--agent", "a", "--agent", "b"),
            listOf("c.json", "--verbose"),
            listOf("a.json", "b.json"),
        ).forEach { assertNull(parseDoctorArgs(it), "$it") }
    }

    @Test
    fun `eval is parsed and listed in the usage`() {
        assertEquals(Command.Eval(listOf("c.json", "g.jsonl")), parseCommand(arrayOf("eval", "c.json", "g.jsonl")))
        val u = usageText()
        assertTrue("svod-engine eval <config.json> <golden.jsonl>" in u, u)
    }

    @Test
    fun `digest is parsed and listed in the usage`() {
        assertEquals(Command.Digest(listOf("c.json", "proj")), parseCommand(arrayOf("digest", "c.json", "proj")))
        val u = usageText()
        assertTrue("svod-engine digest <config.json> [folder...]" in u, u)
    }

    @Test
    fun `export-rules is parsed and listed in the usage`() {
        assertEquals(
            Command.ExportRules(listOf("c.json", "AGENTS.md")),
            parseCommand(arrayOf("export-rules", "c.json", "AGENTS.md")),
        )
        val u = usageText()
        assertTrue("svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>" in u, u)
    }

    private fun seedVault(): java.nio.file.Path {
        val dir = Files.createTempDirectory("svod-cli-vault-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(dir, scope).use { engine ->
            runBlocking {
                val out = engine.write("rules/p.md", "---\ntype: policy\ntitle: CLI policy\n---\nbody\n", null, Author("a", "a@example.com"))
                assertTrue(out is WriteOutcome.Success, "$out")
            }
        }
        return dir
    }

    @Test
    fun `export-rules uses the vaults entry, not vaultPath`() {
        val real = seedVault()
        val stale = Files.createTempDirectory("svod-cli-stale-")
        val out = Files.createTempDirectory("svod-cli-out-")

        val vaultsOnly = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = real.toString())))
        val r = exportRules(vaultsOnly, out.resolve("AGENTS.md"))
        assertTrue(r.changed)
        assertEquals(1, r.rules)
        assertTrue("### CLI policy" in Files.readString(out.resolve("AGENTS.md")))

        val both = SvodConfig(
            vaultPath = stale.toString(),
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = real.toString())),
        )
        assertFailsWith<IllegalArgumentException> { exportRules(both, real.resolve("AGENTS.md")) }
        assertFalse(Files.exists(real.resolve("AGENTS.md")))
        assertEquals(1, exportRules(both, stale.resolve("AGENTS.md")).rules)
    }

    @Test
    fun `export-rules refuses a missing vault and a target inside any configured vault`() {
        val real = seedVault()
        val other = seedVault()
        val out = Files.createTempDirectory("svod-cli-out-")
        val target = out.resolve("AGENTS.md")
        Files.writeString(target, "intro\n")

        val missing = SvodConfig(vaultPath = out.resolve("no-such-vault").toString())
        assertFailsWith<IllegalArgumentException> { exportRules(missing, target) }
        assertFalse(Files.exists(out.resolve("no-such-vault")))
        assertEquals("intro\n", Files.readString(target))

        val two = SvodConfig(
            defaultVault = "main",
            vaults = listOf(
                SvodConfig.VaultSettings(id = "main", path = real.toString()),
                SvodConfig.VaultSettings(id = "other", path = other.toString()),
            ),
        )
        assertFailsWith<IllegalArgumentException> { exportRules(two, other.resolve("AGENTS.md")) }
        assertFalse(Files.exists(other.resolve("AGENTS.md")))
    }

    @Test
    fun `lint is parsed and listed in the usage`() {
        assertEquals(
            Command.Lint(listOf("c.json", "--stale-days", "30")),
            parseCommand(arrayOf("lint", "c.json", "--stale-days", "30")),
        )
        val u = usageText()
        assertTrue(
            "svod-engine lint <config.json> [--vault <id>] [--stale-days N] [--review-days N] [--code-root DIR] [--orphans] [--require-approved FOLDER] [--json]" in u,
            u,
        )
    }

    @Test
    fun `lintReport with require-approved fails until a person approved the note`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = Files.createTempDirectory("svod-cli-lint-approved-")
        fun <T> withEngine(block: suspend (SvodEngine) -> T): T =
            SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { runBlocking { block(it) } }
        withEngine { engine ->
            val bot = Author("bot", "bot@agents.svod.local")
            assertTrue(engine.write("rules/a.md", "---\ntype: policy\nstatus: active\n---\nShip on Mondays.\n", null, bot) is WriteOutcome.Success)
        }
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))

        val (lines, code) = lintReport(config, 180, now, json = true, requireApproved = " /rules/ ")
        assertEquals(1, code, lines.joinToString("\n"))
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        assertEquals(1, obj["summary"]!!.jsonObject["unapproved"]!!.jsonPrimitive.int)
        assertEquals("rules", obj["summary"]!!.jsonObject["requireApproved"]!!.jsonPrimitive.content)
        val f = obj["findings"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("unapproved", f["check"]!!.jsonPrimitive.content)
        assertEquals("rules/a.md", f["path"]!!.jsonPrimitive.content)
        val (text, _) = lintReport(config, 180, now, orphans = true, requireApproved = "rules")
        assertTrue(text.first().endsWith(", 0 secrets, 1 orphans, 1 unapproved)"), text.first())

        val (plain, plainCode) = lintReport(config, 180, now, json = true)
        assertEquals(0, plainCode)
        val plainSummary = Json.parseToJsonElement(plain.single()).jsonObject["summary"]!!.jsonObject
        assertFalse("unapproved" in plainSummary)
        assertFalse("requireApproved" in plainSummary)

        withEngine { engine ->
            val out = dev.svod.engine.memory.MemoryReview.apply(
                engine, "rules/a.md", dev.svod.engine.memory.MemoryReview.Action.APPROVE, null, Author("Pat", "pat@example.com"),
            )
            assertTrue(out is dev.svod.engine.memory.MemoryReview.ReviewOutcome.Written, "$out")
        }
        val (okText, okCode) = lintReport(config, 180, now, requireApproved = "rules")
        assertEquals(0, okCode, okText.joinToString("\n"))
        assertTrue(okText.first().endsWith(", 0 secrets, 0 unapproved)"), okText.first())
    }

    @Test
    fun `lintReport with require-approved refuses a wrong folder or a shallow vault and knows agent emails`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = Files.createTempDirectory("svod-cli-lint-approved-bad-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val custom = Author("c", "custom@corp.example")
                assertTrue(engine.write("rules/a.md", "first\n", null, custom) is WriteOutcome.Success)
                val rev = engine.read("rules/a.md")!!.revision
                val forged = "---\nstatus: active\nreviewed_at: 2026-01-01T00:00:00Z\n---\nsecond\n"
                assertTrue(engine.write("rules/a.md", forged, rev, custom) is WriteOutcome.Success)
                assertTrue(engine.write("messy/sub/m.md", "m\n", null, custom) is WriteOutcome.Success)
                assertTrue(engine.write("rules/second.md", "another\n", null, custom) is WriteOutcome.Success)
            }
        }
        Files.createDirectories(vault.resolve(".hidden"))
        val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "c", role = "WRITE", email = "custom@corp.example")),
        )

        val (lines, _) = lintReport(config, 180, now, requireApproved = "rules")
        assertTrue("  unapproved  rules/a.md  approval was not made by a person" in lines, lines.joinToString("\n"))
        // Bound to a person later: the commits it made before, without a trailer, are still the agent's.
        val bound = config.copy(agents = config.agents.map { it.copy(user = "pat") })
        val (boundLines, _) = lintReport(bound, 180, now, requireApproved = "rules")
        assertTrue("  unapproved  rules/a.md  approval was not made by a person" in boundLines, boundLines.joinToString("\n"))

        for (bad in listOf("nope", "Rules", "", " / ", "..", "rules/../rules", "rules//a", "rules/a.md", "messy", "messy/sub", ".hidden", ".git")) {
            assertFailsWith<IllegalArgumentException>(bad) { lintReport(config, 180, now, requireApproved = bad) }
        }

        val shallow = Files.createTempDirectory("svod-cli-lint-approved-shallow-").resolve("vault")
        val clone = ProcessBuilder("git", "clone", "-q", "--depth", "1", vault.toUri().toString(), shallow.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        assertEquals(0, clone.waitFor(), "shallow clone failed")
        val shallowConfig = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = shallow.toString())))
        assertFailsWith<IllegalArgumentException> { lintReport(shallowConfig, 180, now, requireApproved = "rules") }
    }

    @Test
    fun `lintReport warns about a policy expiring soon and still exits 0`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = botVault("rules/a.md" to "---\ntype: policy\nexpires_at: ${now + 86_400}\n---\nShip on Mondays.\n")
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))

        val (lines, code) = lintReport(config, 180, now, json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        assertEquals(1, summaryOf(lines)["expiringSoon"]!!.jsonPrimitive.int)
        val f = Json.parseToJsonElement(lines.single()).jsonObject["findings"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("expiring-soon", f["check"]!!.jsonPrimitive.content)
        assertEquals("warn", f["level"]!!.jsonPrimitive.content)
        assertEquals("rules/a.md", f["path"]!!.jsonPrimitive.content)
        assertEquals("renew expires_at, or let the note lapse on purpose", f["fix"]!!.jsonPrimitive.content)

        val (text, textCode) = lintReport(config, 180, now)
        assertEquals(0, textCode)
        assertTrue(text.first().endsWith(", 0 secrets, 1 expiring soon)"), text.first())
    }

    @Test
    fun `jsonFlag strips --json anywhere in the args`() {
        assertEquals(
            true to listOf("c.json", "--stale-days", "30"),
            splitJsonFlag(listOf("c.json", "--json", "--stale-days", "30")),
        )
        assertEquals(true to listOf("c.json"), splitJsonFlag(listOf("--json", "c.json")))
        assertEquals(false to listOf("c.json", "--stale-days", "30"), splitJsonFlag(listOf("c.json", "--stale-days", "30")))
        assertEquals(false to emptyList<String>(), splitJsonFlag(emptyList()))
    }

    @Test
    fun `lintReport json lists findings with check, level, path, fix and keeps the exit code`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val clean = seedVault()
        val dirty = Files.createTempDirectory("svod-cli-lint-json-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(dirty, scope).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("old.md", "---\nexpires_at: ${now - 60}\n---\nsee [[missing-note]]\n", null, a) is WriteOutcome.Success)
                assertTrue(engine.write("dup-a.md", "---\ntype: fact\n---\nShip on Mondays.\n", null, a) is WriteOutcome.Success)
                assertTrue(engine.write("dup-b.md", "---\ntype: fact\n---\nship on mondays\n", null, a) is WriteOutcome.Success)
                assertTrue(engine.write("keys.md", "---\ntype: fact\n---\ntoken: $plantedToken\n", null, a) is WriteOutcome.Success)
            }
        }

        val (okLines, okCode) = lintReport(SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = clean.toString()))), 180, now, json = true)
        assertEquals(0, okCode)
        val ok = Json.parseToJsonElement(okLines.single()).jsonObject
        assertEquals("lint", ok["command"]!!.jsonPrimitive.content)
        assertEquals(0, ok["exitCode"]!!.jsonPrimitive.int)
        assertEquals(0, ok["summary"]!!.jsonObject["total"]!!.jsonPrimitive.int)
        assertEquals(180, ok["summary"]!!.jsonObject["staleDays"]!!.jsonPrimitive.int)
        assertTrue(ok["findings"]!!.jsonArray.isEmpty())

        val dirtyConfig = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = dirty.toString())))
        val (lines, code) = lintReport(dirtyConfig, 180, now, json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        assertEquals(1, obj["exitCode"]!!.jsonPrimitive.int)
        val summary = obj["summary"]!!.jsonObject
        assertEquals(4, summary["total"]!!.jsonPrimitive.int)
        assertEquals(1, summary["expired"]!!.jsonPrimitive.int)
        assertEquals(1, summary["brokenLinks"]!!.jsonPrimitive.int)
        assertEquals(1, summary["duplicates"]!!.jsonPrimitive.int)
        assertEquals(1, summary["secrets"]!!.jsonPrimitive.int)
        assertFalse(plantedToken in lines.single(), "lint output must never hold the matched secret")
        val findings = obj["findings"]!!.jsonArray.map { it.jsonObject }
        val secret = findings.single { it["check"]!!.jsonPrimitive.content == "secret" }
        assertEquals("fail", secret["level"]!!.jsonPrimitive.content)
        assertEquals("keys.md", secret["path"]!!.jsonPrimitive.content)
        assertEquals("github-token on line 4", secret["message"]!!.jsonPrimitive.content)
        assertTrue("rotate" in secret["fix"]!!.jsonPrimitive.content, secret.toString())
        val dup = findings.single { it["check"]!!.jsonPrimitive.content == "duplicate" }
        assertEquals("fail", dup["level"]!!.jsonPrimitive.content)
        assertEquals("dup-a.md", dup["path"]!!.jsonPrimitive.content)
        assertEquals("same text as dup-b.md", dup["message"]!!.jsonPrimitive.content)
        assertTrue("supersede" in dup["fix"]!!.jsonPrimitive.content, dup.toString())
        val broken = findings.single { it["check"]!!.jsonPrimitive.content == "broken-link" }
        assertEquals("fail", broken["level"]!!.jsonPrimitive.content)
        assertEquals("old.md", broken["path"]!!.jsonPrimitive.content)
        assertEquals("[[missing-note]]", broken["message"]!!.jsonPrimitive.content)
        assertTrue("wikilink" in broken["fix"]!!.jsonPrimitive.content, broken.toString())
        val expired = findings.single { it["check"]!!.jsonPrimitive.content == "expired" }
        assertTrue("expires_at" in expired["fix"]!!.jsonPrimitive.content, expired.toString())

        // The text report is unchanged when json is off.
        val (textLines, textCode) = lintReport(dirtyConfig, 180, now)
        assertEquals(1, textCode)
        assertEquals("lint: 4 findings (1 expired, 0 contradictions, 0 stale, 0 pending review, 1 broken links, 1 duplicates, 1 secrets)", textLines.first())
        assertTrue(textLines.any { it == "  secret  keys.md  github-token on line 4" }, textLines.joinToString("\n"))
        assertFalse(textLines.any { plantedToken in it }, "lint output must never hold the matched secret")
        assertEquals(7, summary["reviewDays"]!!.jsonPrimitive.int)
        assertEquals(0, summary["pendingReview"]!!.jsonPrimitive.int)

        // A provisional note left in review for 8 days is reported with the default review limit of 7 days.
        SvodEngine.open(dirty, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("wait.md", "---\nstatus: provisional\n---\nbody\n", null, a) is WriteOutcome.Success)
            }
        }
        // From the wall clock after the commit, not `now`: the engine opens above can take longer than its 10 s margin.
        val later = System.currentTimeMillis() / 1000 + 8 * 86_400L + 10
        val (laterLines, _) = lintReport(dirtyConfig, 180, later, json = true)
        val laterObj = Json.parseToJsonElement(laterLines.single()).jsonObject
        assertEquals(1, laterObj["summary"]!!.jsonObject["pendingReview"]!!.jsonPrimitive.int)
        val pending = laterObj["findings"]!!.jsonArray.map { it.jsonObject }
            .single { it["check"]!!.jsonPrimitive.content == "pending-review" }
        assertEquals("wait.md", pending["path"]!!.jsonPrimitive.content)
        assertEquals("awaiting review for 8 days", pending["message"]!!.jsonPrimitive.content)
        assertTrue("Memory review" in pending["fix"]!!.jsonPrimitive.content, pending.toString())
        val (notYet, _) = lintReport(dirtyConfig, 180, later, reviewDays = 10, json = true)
        assertEquals(0, Json.parseToJsonElement(notYet.single()).jsonObject["summary"]!!.jsonObject["pendingReview"]!!.jsonPrimitive.int)
    }

    @Test
    fun `lintReport uses the vaults entry and exits 1 on findings, 0 when clean`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val clean = seedVault()
        val dirty = Files.createTempDirectory("svod-cli-lint-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(dirty, scope).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("old.md", "---\nexpires_at: ${now - 60}\n---\nsee [[missing-note]]\n", null, a) is WriteOutcome.Success)
            }
        }
        val stale = Files.createTempDirectory("svod-cli-stale-")

        val (okLines, okCode) = lintReport(SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = clean.toString()))), 180, now)
        assertEquals(0, okCode, okLines.joinToString("\n"))
        assertEquals("lint: 0 findings (0 expired, 0 contradictions, 0 stale, 0 pending review, 0 broken links, 0 duplicates, 0 secrets)", okLines.single())

        val both = SvodConfig(
            vaultPath = stale.toString(),
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = dirty.toString())),
        )
        val (lines, code) = lintReport(both, 180, now)
        assertEquals(1, code, lines.joinToString("\n"))
        assertEquals("lint: 2 findings (1 expired, 0 contradictions, 0 stale, 0 pending review, 1 broken links, 0 duplicates, 0 secrets)", lines.first())
        assertTrue(lines.any { it.startsWith("  expired  old.md  ") }, lines.joinToString("\n"))
        assertTrue(lines.any { it == "  broken-link  old.md  [[missing-note]]" }, lines.joinToString("\n"))
    }

    @Test
    fun `lintReport with orphans reports warn-level orphan findings`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = Files.createTempDirectory("svod-cli-lint-orphan-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("lonely.md", "---\ntype: fact\n---\nnobody links here\n", null, a) is WriteOutcome.Success)
            }
        }
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))

        val (lines, code) = lintReport(config, 180, now, json = true, orphans = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        assertEquals(1, obj["summary"]!!.jsonObject["orphans"]!!.jsonPrimitive.int)
        val f = obj["findings"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("orphan", f["check"]!!.jsonPrimitive.content)
        assertEquals("warn", f["level"]!!.jsonPrimitive.content)
        assertEquals("lonely.md", f["path"]!!.jsonPrimitive.content)

        val (textLines, textCode) = lintReport(config, 180, now, orphans = true)
        assertEquals(0, textCode)
        assertTrue(textLines.first().endsWith(", 0 secrets, 1 orphans)"), textLines.first())
        val (plain, _) = lintReport(config, 180, now, json = true)
        val plainSummary = Json.parseToJsonElement(plain.single()).jsonObject["summary"]!!.jsonObject
        assertEquals(0, plainSummary["orphans"]!!.jsonPrimitive.int)
    }

    @Test
    fun `lintReport with a code root reports missing-code-ref`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = Files.createTempDirectory("svod-cli-lint-code-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("ref.md", "---\ntype: fact\n---\nBuilt in `src/gone/X.kt`.\n", null, a) is WriteOutcome.Success)
            }
        }
        val dir = Files.createTempDirectory("svod-cli-code-root-")
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))

        val (lines, code) = lintReport(config, 180, now, json = true, codeRoot = dir)
        assertEquals(1, code, lines.joinToString("\n"))
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        val summary = obj["summary"]!!.jsonObject
        assertEquals(1, summary["missingCodeRefs"]!!.jsonPrimitive.int)
        assertEquals(dir.toAbsolutePath().toString(), summary["codeRoot"]!!.jsonPrimitive.content)
        val f = obj["findings"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("missing-code-ref", f["check"]!!.jsonPrimitive.content)
        assertEquals("ref.md", f["path"]!!.jsonPrimitive.content)
        assertEquals("src/gone/X.kt (missing)", f["message"]!!.jsonPrimitive.content)

        val (textLines, _) = lintReport(config, 180, now, codeRoot = dir)
        assertTrue(textLines.first().endsWith(", 0 duplicates, 0 secrets, 1 missing code refs)"), textLines.first())
        // Without the flag nothing is checked and the summary has no codeRoot.
        val (plain, plainCode) = lintReport(config, 180, now, json = true)
        assertEquals(0, plainCode)
        val plainSummary = Json.parseToJsonElement(plain.single()).jsonObject["summary"]!!.jsonObject
        assertEquals(0, plainSummary["missingCodeRefs"]!!.jsonPrimitive.int)
        assertFalse("codeRoot" in plainSummary)
        assertFailsWith<IllegalArgumentException> { lintReport(config, 180, now, codeRoot = dir.resolve("nope")) }
    }

    @Test
    fun `lintReport with a code root warns about changed code refs, or says it could not check`() {
        val now = System.currentTimeMillis() / 1000 + 10
        val vault = Files.createTempDirectory("svod-cli-lint-changed-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val a = Author("a", "a@example.com")
                assertTrue(engine.write("ref.md", "---\ntype: fact\n---\nBuilt in `src/X.kt`.\n", null, a) is WriteOutcome.Success)
            }
        }
        val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())))
        val repo = Files.createTempDirectory("svod-cli-code-repo-")
        dev.svod.engine.memory.commitCode(repo, java.time.Instant.ofEpochSecond(now + 3 * 86_400), "src/X.kt")

        val (lines, code) = lintReport(config, 180, now, json = true, codeRoot = repo)
        assertEquals(0, code, lines.joinToString("\n"))
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        val summary = obj["summary"]!!.jsonObject
        assertEquals(1, summary["changedCodeRefs"]!!.jsonPrimitive.int)
        assertEquals("true", summary["codeHistoryChecked"]!!.jsonPrimitive.content)
        val f = obj["findings"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("changed-code-ref", f["check"]!!.jsonPrimitive.content)
        assertEquals("warn", f["level"]!!.jsonPrimitive.content)

        val (textLines, textCode) = lintReport(config, 180, now, codeRoot = repo)
        assertEquals(0, textCode)
        assertTrue(textLines.first().endsWith(", 0 missing code refs, 1 changed code refs)"), textLines.first())

        val plainDir = Files.createTempDirectory("svod-cli-code-plain-")
        Files.createDirectories(plainDir.resolve("src"))
        Files.writeString(plainDir.resolve("src/X.kt"), "x")
        val (unchecked, _) = lintReport(config, 180, now, json = true, codeRoot = plainDir)
        val uncheckedSummary = Json.parseToJsonElement(unchecked.single()).jsonObject["summary"]!!.jsonObject
        assertEquals("false", uncheckedSummary["codeHistoryChecked"]!!.jsonPrimitive.content)
        assertEquals(0, uncheckedSummary["changedCodeRefs"]!!.jsonPrimitive.int)
        val (uncheckedText, _) = lintReport(config, 180, now, codeRoot = plainDir)
        assertTrue(uncheckedText.first().endsWith(", 0 missing code refs)"), uncheckedText.first())
        assertEquals("  note: changed code refs not checked: the code root has no full git history", uncheckedText[1])

        // In a shallow vault clone every note seems to date from the boundary commit, so nothing is claimed checked.
        val shallow = Files.createTempDirectory("svod-cli-lint-shallow-").resolve("vault")
        val clone = ProcessBuilder("git", "clone", "-q", "--depth", "1", vault.toUri().toString(), shallow.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        assertEquals(0, clone.waitFor(), "shallow clone failed")
        val shallowConfig = SvodConfig(vaults = listOf(SvodConfig.VaultSettings(id = "main", path = shallow.toString())))
        val (shallowJson, _) = lintReport(shallowConfig, 180, now, json = true, codeRoot = repo)
        val shallowSummary = Json.parseToJsonElement(shallowJson.single()).jsonObject["summary"]!!.jsonObject
        assertEquals("false", shallowSummary["codeHistoryChecked"]!!.jsonPrimitive.content)
        val (shallowText, _) = lintReport(shallowConfig, 180, now, codeRoot = repo)
        assertEquals("  note: changed code refs not checked: the vault has no full git history", shallowText[1])

        val (none, _) = lintReport(config, 180, now, json = true)
        val noneSummary = Json.parseToJsonElement(none.single()).jsonObject["summary"]!!.jsonObject
        assertEquals(0, noneSummary["changedCodeRefs"]!!.jsonPrimitive.int)
        assertFalse("codeHistoryChecked" in noneSummary)
    }

    @Test
    fun `lintReport refuses a missing vault without creating it`() {
        val out = Files.createTempDirectory("svod-cli-out-")
        val missing = SvodConfig(vaultPath = out.resolve("no-such-vault").toString())
        assertFailsWith<IllegalArgumentException> { lintReport(missing, 180) }
        assertFalse(Files.exists(out.resolve("no-such-vault")))
    }

    @Test
    fun `undo-agent is parsed and listed in the usage`() {
        assertEquals(
            Command.UndoAgent(listOf("c.json", "bot", "--since", "abc", "--apply")),
            parseCommand(arrayOf("undo-agent", "c.json", "bot", "--since", "abc", "--apply")),
        )
        val u = usageText()
        assertTrue("svod-engine undo-agent <config.json> <agent> --since <commit|date> [--vault <id>] [--apply]" in u, u)
    }

    @Test
    fun `splitVaultFlag takes --vault and its value from anywhere`() {
        assertEquals(Triple("other", listOf("c.json", "--json"), false), splitVaultFlag(listOf("--vault", "other", "c.json", "--json")))
        assertEquals(Triple("other", listOf("c.json", "--json"), false), splitVaultFlag(listOf("c.json", "--vault", "other", "--json")))
        assertEquals(Triple("other", listOf("c.json"), false), splitVaultFlag(listOf("c.json", "--vault", "other")))
        val plain = listOf("c.json", "--since", "2026-01-01")
        assertEquals(Triple(null, plain, false), splitVaultFlag(plain))
    }

    @Test
    fun `splitVaultFlag reports a missing value without consuming the next option`() {
        assertEquals(Triple(null, listOf("c.json"), true), splitVaultFlag(listOf("c.json", "--vault")))
        for (next in listOf("--apply", "--json", "-x")) {
            assertEquals(Triple(null, listOf("c.json", next), true), splitVaultFlag(listOf("c.json", "--vault", next)), next)
        }
        val (blank, _, blankMissing) = splitVaultFlag(listOf("c.json", "--vault", " "))
        assertNull(blank)
        assertTrue(blankMissing)
        // Only the first one is taken; the second is left for the leftover-option check.
        assertEquals(
            Triple("a", listOf("c.json", "--vault", "b"), false),
            splitVaultFlag(listOf("c.json", "--vault", "a", "--vault", "b")),
        )
    }

    private fun twoVaults(main: java.nio.file.Path, other: java.nio.file.Path) = SvodConfig(
        defaultVault = "main",
        vaults = listOf(
            SvodConfig.VaultSettings(id = "main", path = main.toString()),
            SvodConfig.VaultSettings(id = "other", path = other.toString()),
        ),
        agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "WRITE")),
    )

    /** A new vault holding [notes] (path to text), each written by `bot` in its own commit. */
    private fun botVault(vararg notes: Pair<String, String>): java.nio.file.Path {
        val dir = Files.createTempDirectory("svod-cli-multi-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                for ((path, text) in notes) {
                    val out = engine.write(path, text, null, Author("bot", "bot@agents.svod.local"))
                    assertTrue(out is WriteOutcome.Success, "$out")
                }
            }
        }
        return dir
    }

    private fun headOfVault(dir: java.nio.file.Path): String? =
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { runBlocking { it.head() } }

    private fun summaryOf(lines: List<String>) = Json.parseToJsonElement(lines.single()).jsonObject["summary"]!!.jsonObject

    @Test
    fun `undoAgentReport with a vault id changes that vault only`() {
        val since = "2000-01-01"
        val main = botVault("mine.md" to "default\n")
        val other = botVault("theirs.md" to "other\n")
        val config = twoVaults(main, other)
        val mainHead = headOfVault(main)
        val otherHead = headOfVault(other)
        val otherCommits = GitCli.commitCount(other)

        val (preview, _) = undoAgentReport(config, "bot", since, apply = false, vaultId = "other")
        assertTrue(preview.first().startsWith("undo-agent: preview"), preview.joinToString("\n"))
        assertEquals("  vault: other", preview[1])
        assertTrue("  trash  theirs.md" in preview, preview.joinToString("\n"))
        assertEquals(mainHead, headOfVault(main))
        assertEquals(otherHead, headOfVault(other))

        val (applied, code) = undoAgentReport(config, "bot", since, apply = true, vaultId = "other")
        assertEquals(0, code)
        assertEquals("  vault: other", applied[1])
        assertEquals(otherCommits + 1, GitCli.commitCount(other))
        assertFalse(Files.exists(other.resolve("theirs.md")))
        assertEquals(mainHead, headOfVault(main))
        assertEquals("default\n", Files.readString(main.resolve("mine.md")))

        val (without, _) = undoAgentReport(config, "bot", since, apply = false)
        assertTrue(without.none { it.startsWith("  vault:") }, without.joinToString("\n"))
    }

    @Test
    fun `agentReportReport with a vault id reports that vault's commits and audit log`() {
        val main = botVault("a.md" to "a\n")
        val other = botVault("b.md" to "b\n", "c.md" to "c\n")
        AuditLog(AuditLog.fileFor(main)).record("bot", "write", "blocked", "a.md")
        AuditLog(AuditLog.fileFor(other)).record("bot", "write", "denied", "b.md")
        AuditLog(AuditLog.fileFor(other)).record("bot", "write", "denied", "c.md")
        val config = twoVaults(main, other)

        val (text, _) = agentReportReport(config, null, vaultId = "other")
        assertEquals("  vault: other", text[1])
        assertTrue(text.any { it.startsWith("  bot  commits 2") && "blocked 0  denied 2" in it }, text.joinToString("\n"))
        val (json, _) = agentReportReport(config, null, json = true, vaultId = "other")
        assertEquals("other", summaryOf(json)["vault"]!!.jsonPrimitive.content)

        val (plain, _) = agentReportReport(config, null)
        assertTrue(plain.none { it.startsWith("  vault:") }, plain.joinToString("\n"))
        assertTrue(plain.any { it.startsWith("  bot  commits 1") && "blocked 1  denied 0" in it }, plain.joinToString("\n"))
        val (plainJson, _) = agentReportReport(config, null, json = true)
        assertNull(summaryOf(plainJson)["vault"])
    }

    @Test
    fun `lintReport with a vault id lints that vault`() {
        val config = twoVaults(botVault("a.md" to "fine\n"), botVault("b.md" to "see [[nowhere]]\n"))

        val (text, code) = lintReport(config, 180, vaultId = "other")
        assertEquals(1, code, text.joinToString("\n"))
        assertEquals("  vault: other", text[1])
        assertTrue(text.any { "b.md" in it && "nowhere" in it }, text.joinToString("\n"))
        val (json, _) = lintReport(config, 180, json = true, vaultId = "other")
        assertEquals("other", summaryOf(json)["vault"]!!.jsonPrimitive.content)

        val (plain, plainCode) = lintReport(config, 180)
        assertEquals(0, plainCode, plain.joinToString("\n"))
        assertTrue(plain.none { it.startsWith("  vault:") }, plain.joinToString("\n"))
        val (plainJson, _) = lintReport(config, 180, json = true)
        assertNull(summaryOf(plainJson)["vault"])
    }

    @Test
    fun `reviewDigestReport with a vault id lists that vault's queue`() {
        val pending = "---\nstatus: provisional\ntype: fact\n---\nbody\n"
        val config = twoVaults(botVault("mine.md" to pending), botVault("theirs.md" to pending))

        val (text, _) = reviewDigestReport(config, null, vaultId = "other")
        assertEquals("  vault: other", text[1])
        assertTrue(text.any { it.endsWith("theirs.md") }, text.joinToString("\n"))
        assertFalse(text.any { "mine.md" in it }, text.joinToString("\n"))
        val (json, _) = reviewDigestReport(config, null, json = true, vaultId = "other")
        assertEquals("other", summaryOf(json)["vault"]!!.jsonPrimitive.content)

        val (plain, _) = reviewDigestReport(config, null)
        assertTrue(plain.none { it.startsWith("  vault:") }, plain.joinToString("\n"))
        assertTrue(plain.any { it.endsWith("mine.md") }, plain.joinToString("\n"))
        assertFalse(plain.any { "theirs.md" in it }, plain.joinToString("\n"))
        val (plainJson, _) = reviewDigestReport(config, null, json = true)
        assertNull(summaryOf(plainJson)["vault"])
    }

    @Test
    fun `an unknown vault id is refused and never falls back to the default vault`() {
        val main = botVault("mine.md" to "default\n")
        val other = botVault("theirs.md" to "other\n")
        val config = twoVaults(main, other)
        val heads = listOf(headOfVault(main), headOfVault(other))

        val calls = listOf<() -> Unit>(
            { lintReport(config, 180, vaultId = "nope") },
            { agentReportReport(config, null, vaultId = "nope") },
            { reviewDigestReport(config, null, vaultId = "nope") },
            { undoAgentReport(config, "bot", "2000-01-01", apply = false, vaultId = "nope") },
            { undoAgentReport(config, "bot", "2000-01-01", apply = true, vaultId = "nope") },
        )
        for (call in calls) {
            assertEquals("unknown vault: nope", assertFailsWith<IllegalArgumentException> { call() }.message)
        }
        assertEquals(heads, listOf(headOfVault(main), headOfVault(other)))
    }

    @Test
    fun `a --vault without a value or with an unknown id exits 2 and applies nothing`() {
        val dir = Files.createTempDirectory("svod-cli-vault-flag-")
        val vault = botVault("mine.md" to "default\n")
        val config = dir.resolve("config.json")
        Files.writeString(config, """{"vaultPath":"$vault","embedder":{"provider":"none"}}""")
        val head = headOfVault(vault)
        val undo = arrayOf("undo-agent", config.toString(), "bot@agents.svod.local", "--since", "2000-01-01")

        val (code, _, err) = runCli(dir, *undo, "--vault", "--apply")
        assertEquals(2, code, err)
        assertTrue("svod-engine undo-agent: --vault needs a vault id" in err, err)

        val (unknown, _, unknownErr) = runCli(dir, *undo, "--vault", "nope", "--apply")
        assertEquals(2, unknown, unknownErr)
        assertTrue("unknown vault: nope" in unknownErr, unknownErr)
        assertEquals(head, headOfVault(vault))
    }

    @Test
    fun `undoAgentReport refuses a missing vault without creating it`() {
        val out = Files.createTempDirectory("svod-cli-out-")
        val missing = SvodConfig(vaultPath = out.resolve("no-such-vault").toString())
        assertFailsWith<IllegalArgumentException> { undoAgentReport(missing, "bot", "2000-01-01", apply = false) }
        assertFalse(Files.exists(out.resolve("no-such-vault")))
    }

    @Test
    fun `undoAgentReport previews, then applies one commit`() {
        val dir = Files.createTempDirectory("svod-cli-undo-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val since = SvodEngine.open(dir, scope).use { engine ->
            runBlocking {
                val s = engine.write("keep.md", "keep\n", null, Author("a", "a@example.com")) as WriteOutcome.Success
                assertTrue(engine.write("made.md", "by bot\n", null, Author("bot", "bot@agents.svod.local")) is WriteOutcome.Success)
                s.commit
            }
        }
        fun headOf(): String? = SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { runBlocking { it.head() } }
        val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = dir.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "WRITE")),
        )
        val head = headOf()

        val (preview, code) = undoAgentReport(config, "bot", since, apply = false)
        assertEquals(0, code)
        assertTrue(preview.first().startsWith("undo-agent: preview"), preview.joinToString("\n"))
        assertTrue("1 to revert, 0 skipped" in preview.first(), preview.first())
        assertTrue(preview.any { it == "  trash  made.md" }, preview.joinToString("\n"))
        assertEquals(head, headOf())
        assertTrue(Files.exists(dir.resolve("made.md")))

        val (applied, applyCode) = undoAgentReport(config, "bot", since, apply = true)
        assertEquals(0, applyCode)
        val newHead = headOf()
        assertTrue(newHead != null && newHead != head)
        assertTrue(applied.first().startsWith("undo-agent: applied") && newHead in applied.first(), applied.joinToString("\n"))
        assertFalse(Files.exists(dir.resolve("made.md")))
        assertTrue(Files.exists(dir.resolve(".trash/made.md")))
        assertTrue(Files.exists(dir.resolve("keep.md")))
    }

    @Test
    fun `import-claude-memory arguments take --review anywhere and refuse other options`() {
        val args = listOf("c", "d", "into")
        assertEquals(false to args, parseClaudeMemoryArgs(args))
        assertEquals(true to args, parseClaudeMemoryArgs(listOf("--review") + args))
        assertEquals(true to listOf("c", "d"), parseClaudeMemoryArgs(listOf("c", "--review", "d")))
        assertEquals(true to listOf("c", "d"), parseClaudeMemoryArgs(listOf("c", "d", "--review")))
        // Claude Code's project folders start with a dash, so a relative memory dir can too.
        val dashed = listOf("c", "-home-me-app/memory")
        assertEquals(true to dashed, parseClaudeMemoryArgs(dashed + "--review"))
        assertNull(parseClaudeMemoryArgs(listOf("c", "--reveiw", "d")))
        assertNull(parseClaudeMemoryArgs(listOf("c", "d", "-in/to")))
        assertNull(parseClaudeMemoryArgs(listOf("c", "d", "--reveiw")))
        assertNull(parseClaudeMemoryArgs(listOf("c", "d", "-r")))
        assertNull(parseClaudeMemoryArgs(listOf("c", "--review")))
        assertNull(parseClaudeMemoryArgs(listOf("c", "d", "e", "f")))
    }

    @Test
    fun `importClaudeMemoryReport counts the Markdown notes awaiting review`() {
        val dir = Files.createTempDirectory("svod-cli-claude-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val source = Files.createTempDirectory("svod-cli-claude-memory-")
        Files.writeString(source.resolve("a.md"), "---\nname: a\n---\nLikes tea\n")
        Files.writeString(source.resolve("b.md"), "Lives in Sofia\n")
        Files.writeString(source.resolve("data.txt"), "not a note\n")
        val config = SvodConfig(vaultPath = dir.toString())

        val (lines, code) = importClaudeMemoryReport(config, source, "", review = true)
        assertEquals(0, code)
        assertEquals("import: 3 imported, 0 unchanged, 0 skipped", lines.first(), lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("  2 memories await review") }, lines.joinToString("\n"))
        assertTrue("status: provisional" in Files.readString(dir.resolve("claude-memory/a.md")))

        val (again, _) = importClaudeMemoryReport(config, source, "", review = true)
        assertEquals("import: 0 imported, 3 unchanged, 0 skipped", again.first(), again.joinToString("\n"))
        assertTrue(again.none { "await review" in it }, again.joinToString("\n"))

        val (plain, _) = importClaudeMemoryReport(config, source, "other", review = false)
        assertTrue(plain.none { "await review" in it }, plain.joinToString("\n"))

        val e = assertFailsWith<IllegalArgumentException> {
            importClaudeMemoryReport(config, source.resolve("a.md"), "", review = true)
        }
        assertTrue("source is not a directory" in (e.message ?: ""), e.message)
    }

    @Test
    fun `import-mem0 is parsed and listed in the usage`() {
        assertEquals(
            Command.ImportMem0(listOf("c", "e.json", "--review")),
            parseCommand(arrayOf("import-mem0", "c", "e.json", "--review")),
        )
        val u = usageText()
        assertTrue("svod-engine import-mem0 <config.json> <export.json> [into] [--review]" in u, u)
    }

    @Test
    fun `importMem0Report imports into the config vault and refuses a missing vault or a directory source`() {
        val dir = Files.createTempDirectory("svod-cli-mem0-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val exportDir = Files.createTempDirectory("svod-cli-mem0-export-")
        val export = exportDir.resolve("export.json")
        Files.writeString(export, """[{"id":"m1","memory":"Likes tea"},{"id":"m2","memory":"Lives in Sofia"}]""")
        val config = SvodConfig(vaultPath = dir.toString())

        val (lines, code) = importMem0Report(config, export, "", review = true)
        assertEquals(0, code)
        assertEquals("import: 2 imported, 0 unchanged, 0 skipped", lines.first(), lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("  2 memories await review") }, lines.joinToString("\n"))
        val text = Files.readString(dir.resolve("mem0/m1.md"))
        assertTrue("type: fact" in text && "status: provisional" in text, text)

        val (again, againCode) = importMem0Report(config, export, "", review = true)
        assertEquals(0, againCode)
        assertEquals("import: 0 imported, 2 unchanged, 0 skipped", again.first(), again.joinToString("\n"))
        assertTrue(again.none { "await review" in it }, again.joinToString("\n"))

        val out = Files.createTempDirectory("svod-cli-out-")
        val missing = SvodConfig(vaultPath = out.resolve("no-such-vault").toString())
        assertFailsWith<IllegalArgumentException> { importMem0Report(missing, export, "", review = false) }
        assertFalse(Files.exists(out.resolve("no-such-vault")))
        val e = assertFailsWith<IllegalArgumentException> { importMem0Report(config, exportDir, "", review = false) }
        assertTrue("export is not a file" in (e.message ?: ""), e.message)
        assertFailsWith<IllegalArgumentException> { importMem0Report(config, exportDir.resolve("nope.json"), "", review = false) }
    }

    @Test
    fun `import-chat-memory is parsed and listed in the usage`() {
        assertEquals(
            Command.ImportChatMemory(listOf("c", "m.txt", "--from", "claude", "--review")),
            parseCommand(arrayOf("import-chat-memory", "c", "m.txt", "--from", "claude", "--review")),
        )
        val u = usageText()
        assertTrue("svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review]" in u, u)
    }

    @Test
    fun `importChatMemoryReport imports into the config vault and refuses a directory source`() {
        val dir = Files.createTempDirectory("svod-cli-chatmem-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val exportDir = Files.createTempDirectory("svod-cli-chatmem-export-")
        val export = exportDir.resolve("m.txt")
        Files.writeString(export, "- Likes tea\n- Lives in Sofia\n")
        val config = SvodConfig(vaultPath = dir.toString())

        val (lines, code) = importChatMemoryReport(config, export, ChatMemoryImport.Source.CLAUDE, "", review = true)
        assertEquals(0, code)
        assertEquals("import: 2 imported, 0 unchanged, 0 skipped", lines.first(), lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("  2 memories await review") }, lines.joinToString("\n"))
        assertEquals(2, Files.list(dir.resolve("claude-ai-memory")).use { it.count() }.toInt())

        val (again, _) = importChatMemoryReport(config, export, ChatMemoryImport.Source.CLAUDE, "", review = true)
        assertEquals("import: 0 imported, 2 unchanged, 0 skipped", again.first(), again.joinToString("\n"))
        val e = assertFailsWith<IllegalArgumentException> {
            importChatMemoryReport(config, exportDir, ChatMemoryImport.Source.CHATGPT, "", review = false)
        }
        assertTrue("export is not a file" in (e.message ?: ""), e.message)
    }

    @Test
    fun `import-jsonl is parsed and listed in the usage`() {
        assertEquals(
            Command.ImportJsonl(listOf("c", "m.jsonl", "--review")),
            parseCommand(arrayOf("import-jsonl", "c", "m.jsonl", "--review")),
        )
        val u = usageText()
        assertTrue("svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review]" in u, u)
    }

    @Test
    fun `importJsonlReport imports into the config vault and refuses a directory source`() {
        val dir = Files.createTempDirectory("svod-cli-jsonl-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val exportDir = Files.createTempDirectory("svod-cli-jsonl-export-")
        val export = exportDir.resolve("m.jsonl")
        Files.writeString(export, "{\"id\":\"a1\",\"text\":\"Likes tea\"}\n{\"text\":\"Lives in Sofia\"}\n")
        val config = SvodConfig(vaultPath = dir.toString())

        val (lines, code) = importJsonlReport(config, export, "", review = true)
        assertEquals(0, code)
        assertEquals("import: 2 imported, 0 unchanged, 0 skipped", lines.first(), lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("  2 memories await review") }, lines.joinToString("\n"))
        assertEquals(2, Files.list(dir.resolve("jsonl")).use { it.count() }.toInt())

        val (again, _) = importJsonlReport(config, export, "", review = true)
        assertEquals("import: 0 imported, 2 unchanged, 0 skipped", again.first(), again.joinToString("\n"))
        val e = assertFailsWith<IllegalArgumentException> { importJsonlReport(config, exportDir, "", review = false) }
        assertTrue("export is not a file" in (e.message ?: ""), e.message)
    }

    /** Every file and folder under [root] with its bytes (null for folders). */
    private fun snapshot(root: java.nio.file.Path): Map<String, List<Byte>?> = Files.walk(root).use { paths ->
        paths.toList().associate {
            root.relativize(it).toString() to if (Files.isRegularFile(it)) Files.readAllBytes(it).toList() else null
        }
    }

    @Test
    fun `import-rules is parsed and listed in the usage`() {
        assertEquals(Command.ImportRules(listOf("c", "d")), parseCommand(arrayOf("import-rules", "c", "d")))
        val u = usageText()
        assertTrue("svod-engine import-rules <config.json> <project-dir|rules-file> [into] [--dry-run]" in u, u)
    }

    @Test
    fun `importRulesReport prints the counts and the notes awaiting review`() {
        val dir = Files.createTempDirectory("svod-cli-rules-")
        val vault = dir.resolve("vault")
        val source = Files.createDirectories(dir.resolve("project"))
        val config = SvodConfig(vaultPath = vault.toString())

        // A bad source is refused before a missing vault is created.
        for (bad in listOf(source, dir.resolve("nope"))) {
            assertFailsWith<IllegalArgumentException> { importRulesReport(config, bad, "") }
            assertFalse(Files.exists(vault))
        }

        Files.writeString(source.resolve("CLAUDE.md"), "## A\none\n\n## B\ntwo\n")
        val (lines, code) = importRulesReport(config, source, "")
        assertEquals(0, code)
        assertEquals("import: 2 imported, 0 unchanged, 0 skipped", lines.first(), lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("  2 memories await review") }, lines.joinToString("\n"))
        assertTrue(Files.isRegularFile(vault.resolve("rules/claude/a.md")))

        val (again, _) = importRulesReport(config, source, "")
        assertEquals(listOf("import: 0 imported, 2 unchanged, 0 skipped"), again)

        val (dry, _) = importRulesReport(config, source, "other", dryRun = true)
        assertTrue(dry.any { it.trim() == "2 memories would await review" }, dry.joinToString("\n"))
    }

    private class DryRunSources(val folder: java.nio.file.Path, val mem0: java.nio.file.Path, val chat: java.nio.file.Path, val jsonl: java.nio.file.Path)

    private fun dryRunSources(): DryRunSources {
        val dir = Files.createTempDirectory("svod-cli-dry-src-")
        val folder = Files.createDirectories(dir.resolve("folder"))
        Files.writeString(folder.resolve("a.md"), "Likes tea\n")
        Files.writeString(folder.resolve("CLAUDE.md"), "Likes tea\n")
        val mem0 = Files.writeString(dir.resolve("e.json"), """[{"id":"m1","memory":"Likes tea"}]""")
        val chat = Files.writeString(dir.resolve("m.txt"), "- Likes tea\n")
        val jsonl = Files.writeString(dir.resolve("m.jsonl"), "{\"id\":\"a1\",\"text\":\"Likes tea\"}\n")
        return DryRunSources(folder, mem0, chat, jsonl)
    }

    /** The eight import reports, all as dry runs, by command name. */
    private fun dryRuns(config: SvodConfig, s: DryRunSources): Map<String, () -> Pair<List<String>, Int>> = mapOf(
        "import" to { importFolderReport(config, s.folder, "", true) { src, w, into -> ObsidianImport.import(src, w, into = into) } },
        "import-basic-memory" to { importFolderReport(config, s.folder, "", true) { src, w, into -> BasicMemoryImport.import(src, w, into = into) } },
        "import-notion" to { importFolderReport(config, s.folder, "", true) { src, w, into -> NotionImport.import(src, w, into = into.ifEmpty { "notion" }) } },
        "import-claude-memory" to { importClaudeMemoryReport(config, s.folder, "", review = false, dryRun = true) },
        "import-mem0" to { importMem0Report(config, s.mem0, "", review = false, dryRun = true) },
        "import-chat-memory" to { importChatMemoryReport(config, s.chat, ChatMemoryImport.Source.CLAUDE, "", review = false, dryRun = true) },
        "import-jsonl" to { importJsonlReport(config, s.jsonl, "", review = false, dryRun = true) },
        "import-rules" to { importRulesReport(config, s.folder, "", dryRun = true) },
    )

    @Test
    fun `a dry run writes nothing into the vault`() {
        val dir = Files.createTempDirectory("svod-cli-dry-vault-")
        runBlocking {
            SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use {
                it.write("a.md", "committed\n", null, dev.svod.engine.core.Author("t", "t@x"))
            }
        }
        Files.writeString(dir.resolve("a.md"), "uncommitted edit\n")
        Files.writeString(dir.resolve("orphan.svod-tmp"), "x")
        Files.delete(dir.resolve(".trash/.gitkeep"))
        val before = snapshot(dir)

        for ((name, run) in dryRuns(SvodConfig(vaultPath = dir.toString()), dryRunSources())) {
            val (lines, code) = run()
            assertEquals(0, code, name)
            assertTrue(lines.first().startsWith("dry run: "), "$name: $lines")
            assertEquals(before, snapshot(dir), name)
        }
    }

    @Test
    fun `a dry run succeeds while another engine holds the vault lock`() {
        val dir = Files.createTempDirectory("svod-cli-dry-lock-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use {
            for ((name, run) in dryRuns(SvodConfig(vaultPath = dir.toString()), dryRunSources())) {
                assertEquals(0, run().second, name)
            }
        }
    }

    @Test
    fun `dry run output has the summary, the reasons and a cut list`() {
        val dir = Files.createTempDirectory("svod-cli-dry-out-")
        SvodEngine.open(dir, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        Files.writeString(dir.resolve("same.md"), "same\n")
        Files.writeString(dir.resolve("changed.md"), "local\n")
        val source = Files.createTempDirectory("svod-cli-dry-out-src-")
        Files.writeString(source.resolve("same.md"), "same\n")
        Files.writeString(source.resolve("changed.md"), "incoming\n")
        Files.writeString(source.resolve("secret.md"), "one\nkey $plantedToken\n")
        for (i in 10..32) Files.writeString(source.resolve("n$i.md"), "n$i\n")
        Files.createSymbolicLink(source.resolve("link.md"), source.resolve("same.md"))
        val config = SvodConfig(vaultPath = dir.toString(), secretScanning = true)

        val (lines, code) = importClaudeMemoryReport(config, source, "claude-memory", review = true, dryRun = true)
        val text = lines.joinToString("\n")
        assertEquals(0, code)
        assertEquals("dry run: 25 would be imported, 0 unchanged, 2 skipped (nothing was written)", lines.first(), text)
        assertTrue("    and 5 more" in lines, text)
        assertEquals(20, lines.dropWhile { it != "  would import:" }.drop(1).takeWhile { it.startsWith("    claude-memory/") }.size, text)
        assertTrue("25 memories would await review" in text, text)
        assertTrue("symlink or unreadable" in text, text)
        assertFalse(plantedToken in text, text)

        val (plain, _) = importFolderReport(config, source, "", true) { s, w, into -> ObsidianImport.import(s, w, into = into) }
        val out = plain.joinToString("\n")
        assertEquals("dry run: 23 would be imported, 1 unchanged, 3 skipped (nothing was written)", plain.first(), out)
        fun after(header: String) = plain[plain.indexOfFirst { header in it }.also { assertTrue(it >= 0, out) } + 1]
        assertTrue("secret.md: github-token (line 2)" in after("blocked by secret scanning"), out)
        assertTrue("changed.md" in after("already in the vault with different content:"), out)
        assertTrue("link.md" in after("not importable:"), out)
        assertTrue("as it would be written" in out, out)

        val (off, _) = importFolderReport(config.copy(secretScanning = false), source, "", true) { s, w, into ->
            ObsidianImport.import(s, w, into = into)
        }
        assertTrue(off.any { "warning: secret scanning is off" in it }, off.joinToString("\n"))
        assertFalse(plantedToken in off.joinToString("\n"))

        val jsonl = Files.writeString(source.resolve("m.jsonl"), "not json\n")
        val (bad, _) = importJsonlReport(config, jsonl, "", review = false, dryRun = true)
        assertTrue(bad.any { it.trim() == "line 1: not valid JSON" }, bad.joinToString("\n"))
    }

    @Test
    fun `dry run of a missing vault`() {
        val out = Files.createTempDirectory("svod-cli-dry-missing-")
        val vault = out.resolve("no-such-vault")
        val config = SvodConfig(vaultPath = vault.toString())
        for ((name, run) in dryRuns(config, dryRunSources())) {
            if (name in setOf("import-mem0", "import-chat-memory", "import-jsonl")) {
                val e = assertFailsWith<IllegalArgumentException>(name) { run() }
                assertTrue("vault not found" in (e.message ?: ""), e.message)
            } else {
                val (lines, code) = run()
                assertEquals(0, code, name)
                assertTrue(lines.any { "the import would create it" in it }, "$name: $lines")
            }
            assertFalse(Files.exists(vault), name)
        }
    }

    @Test
    fun `dry run of a folder import says when the vault has no git repo and refuses a vault that is a file`() {
        val source = dryRunSources().folder
        fun run(vault: java.nio.file.Path) = importFolderReport(SvodConfig(vaultPath = vault.toString()), source, "", true) { s, w, into ->
            ObsidianImport.import(s, w, into = into)
        }
        val plain = Files.createTempDirectory("svod-cli-dry-plain-")
        Files.writeString(plain.resolve("other.txt"), "x")
        val (lines, code) = run(plain)
        assertEquals(0, code)
        assertTrue(lines.any { "no .git" in it && "commit the files already in it" in it }, lines.joinToString("\n"))
        assertFalse(Files.exists(plain.resolve(".git")))

        val e = assertFailsWith<IllegalArgumentException> { run(plain.resolve("other.txt")) }
        assertTrue("is not a folder" in (e.message ?: ""), e.message)
    }

    @Test
    fun `a dry run keeps a file name with a line break on one line`() {
        val vault = Files.createTempDirectory("svod-cli-dry-break-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val source = Files.createTempDirectory("svod-cli-dry-break-src-")
        Files.writeString(source.resolve("a\n  0 memories would await review.md"), "x\n")
        val (lines, _) = importClaudeMemoryReport(SvodConfig(vaultPath = vault.toString()), source, "", review = true, dryRun = true)
        assertTrue(lines.none { '\n' in it }, lines.joinToString("\n"))
        assertTrue("    claude-memory/a\\u000a  0 memories would await review.md" in lines, lines.joinToString("\n"))
    }

    @Test
    fun `folder import arguments refuse unknown options and extra arguments`() {
        assertEquals(listOf("c", "d"), parseFolderImportArgs(listOf("c", "d")))
        assertEquals(listOf("c", "d", "into"), parseFolderImportArgs(listOf("c", "d", "into")))
        assertEquals(listOf("c", "-home/x"), parseFolderImportArgs(listOf("c", "-home/x")))
        assertNull(parseFolderImportArgs(listOf("c", "d", "--dry-rnu")))
        assertNull(parseFolderImportArgs(listOf("c", "d", "--review")))
        assertNull(parseFolderImportArgs(listOf("c", "d", "e", "f")))
        assertNull(parseFolderImportArgs(listOf("c")))
    }

    @Test
    fun `--dry-run is accepted in any position and a mistyped option is a usage error`() {
        val dir = Files.createTempDirectory("svod-cli-dry-args-")
        val config = startConfig(dir)
        val s = dryRunSources()
        val folder = s.folder.toString()
        val calls = listOf(
            listOf("import", "--dry-run", config, folder),
            listOf("import-basic-memory", config, "--dry-run", folder),
            listOf("import-notion", config, folder, "--dry-run"),
            listOf("import-claude-memory", "--dry-run", config, folder),
            listOf("import-rules", "--dry-run", config, folder),
            listOf("import-rules", config, "--dry-run", folder),
            listOf("import-rules", config, folder, "--dry-run"),
        )
        for (call in calls) {
            val (code, out, err) = runCli(dir, *call.toTypedArray())
            assertEquals(0, code, "$call $out $err")
            assertTrue(out.startsWith("dry run: "), "$call $out")
        }
        assertFalse(Files.exists(dir.resolve("vault")))
        SvodEngine.open(dir.resolve("vault"), CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { }
        val others = listOf(
            listOf("import-mem0", "--dry-run", config, s.mem0.toString()),
            listOf("import-chat-memory", config, s.chat.toString(), "--from", "--dry-run", "claude"),
            listOf("import-jsonl", config, s.jsonl.toString(), "--dry-run"),
        )
        for (call in others) {
            val (code, out, err) = runCli(dir, *call.toTypedArray())
            assertEquals(0, code, "$call $out $err")
            assertTrue(out.startsWith("dry run: "), "$call $out")
        }
        for (bad in listOf(
            listOf("import", config, folder, "--dry-rnu"),
            listOf("import-basic-memory", config, folder, "--review"),
            listOf("import-notion", config, folder, "into", "extra"),
            listOf("import-rules", config, folder, "--review"),
        )) {
            val (code, out, err) = runCli(dir, *bad.toTypedArray())
            assertEquals(2, code, "$bad $out $err")
            assertTrue(err.lines().single { it.isNotBlank() }.startsWith("usage: svod-engine ${bad[0]} "), err)
        }
        assertFalse(Files.exists(dir.resolve("vault/--dry-rnu")))
    }

    @Test
    fun `usage lists --dry-run on all eight import lines`() {
        val lines = usageText().lines().map { it.trim() }.filter { it.startsWith("svod-engine import") }
        assertEquals(8, lines.size, lines.joinToString("\n"))
        assertTrue(lines.all { it.endsWith(" [--dry-run]") }, lines.joinToString("\n"))
    }

    @Test
    fun `version names the engine and the contract`() {
        assertEquals(
            "svod-engine ${SvodNode.ENGINE_VERSION} (App API contract ${ApiCompatibility.CURRENT_CONTRACT_VERSION})",
            versionText(),
        )
    }

    @Test
    fun `startup banner warns when no agents are configured`() {
        val empty = SvodConfig(vaultPath = "/tmp/v", agents = emptyList())
        val lines = startupBanner(empty, 7517, 7518)
        assertTrue(lines.first().startsWith("svod-engine ${SvodNode.ENGINE_VERSION} ready on java"), lines.first())
        val warning = lines.singleOrNull { "no agents configured" in it }
        assertTrue(warning != null, lines.joinToString("\n"))
        assertTrue("agents[]" in warning && "POST /api/v1/agents" in warning, warning)

        val withAgent = empty.copy(agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "a", role = "READ_ONLY")))
        val ok = startupBanner(withAgent, 7517, 7518)
        assertFalse(ok.any { "no agents configured" in it }, ok.joinToString("\n"))
        assertEquals(4, ok.size)
    }

    @Test
    fun `stdio is parsed and listed in the usage`() {
        assertEquals(Command.Stdio(emptyList()), parseCommand(arrayOf("stdio")))
        assertEquals(
            Command.Stdio(listOf("--url", "http://h:1/mcp")),
            parseCommand(arrayOf("stdio", "--url", "http://h:1/mcp")),
        )
        val u = usageText()
        assertTrue("svod-engine stdio [--url <mcp-url>]" in u, u)
        assertTrue("SVOD_TOKEN" in u, u)
    }

    @Test
    fun `hook is parsed and listed in the usage`() {
        assertEquals(Command.Hook(listOf("session-start")), parseCommand(arrayOf("hook", "session-start")))
        assertEquals(
            Command.Hook(listOf("session-end", "--url", "http://h:1/mcp")),
            parseCommand(arrayOf("hook", "session-end", "--url", "http://h:1/mcp")),
        )
        val u = usageText()
        assertTrue("svod-engine hook session-start|session-end [--url <mcp-url>]" in u, u)
        assertTrue("svod-engine hook settings [--url <mcp-url>]" in u, u)
        assertTrue("[--background]" in u, u)
    }

    @Test
    fun `hook settings prints only JSON on stdout, needs no token and never prints one`() {
        val dir = Files.createTempDirectory("svod-hook-settings-")
        try {
            fun settings(env: Map<String, String>, vararg args: String) = runCli(dir, "hook", "settings", *args, env = env)
            val noToken = mapOf("SVOD_TOKEN" to "", "SVOD_AGENT_TOKEN" to "", "SVOD_MCP_URL" to "http://env-only:1/mcp")
            val (code, out, err) = settings(noToken)
            assertEquals(0, code, err)
            val hooks = Json.parseToJsonElement(out).jsonObject["hooks"]!!.jsonObject
            assertEquals(setOf("SessionStart", "SessionEnd"), hooks.keys)
            assertFalse("env-only" in out, out)
            assertTrue("settings.json" in err && "memory.extractionProvider" in err && "PATH" in err, err)

            val tokens = mapOf("SVOD_TOKEN" to "secret-one-1234", "SVOD_AGENT_TOKEN" to "secret-two-5678")
            val (withCode, withOut, withErr) = settings(tokens, "--url", "http://127.0.0.1:9000/mcp")
            assertEquals(0, withCode, withErr)
            assertTrue("--url http://127.0.0.1:9000/mcp" in withOut, withOut)
            assertFalse(tokens.values.any { it in withOut + withErr }, withOut + withErr)

            for (url in listOf("ftp://planted/mcp", "http://u:planted@h/mcp", "http://h/mcp?k=planted", "http://h/mcp#planted")) {
                val (badCode, badOut, badErr) = settings(noToken, "--url", url)
                assertEquals(1, badCode, badErr)
                assertEquals("", badOut)
                assertFalse("planted" in badErr, badErr)
                assertEquals(1, badErr.trim().lines().size, badErr)
            }
            val (usage, usageOut, usageErr) = settings(noToken, "--background")
            assertEquals(1, usage, usageErr)
            assertEquals("", usageOut)
            assertTrue(usageErr.startsWith("usage: svod-engine hook "), usageErr)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `hook token prefers SVOD_TOKEN, falls back to SVOD_AGENT_TOKEN and treats blank as missing`() {
        fun token(vararg env: Pair<String, String>) = hookToken(mapOf(*env)::get)
        assertEquals("a", token("SVOD_TOKEN" to " a\n", "SVOD_AGENT_TOKEN" to "b"))
        assertEquals("b", token("SVOD_AGENT_TOKEN" to "b"))
        assertEquals("b", token("SVOD_TOKEN" to "  ", "SVOD_AGENT_TOKEN" to "b"))
        assertEquals(null, token("SVOD_TOKEN" to "", "SVOD_AGENT_TOKEN" to " "))
        assertEquals(null, token())
    }

    @Test
    fun `audit-verify is parsed and listed in the usage`() {
        assertEquals(Command.AuditVerify(listOf("c.json")), parseCommand(arrayOf("audit-verify", "c.json")))
        val u = usageText()
        assertTrue("svod-engine audit-verify <config.json> [--json]" in u, u)
    }

    @Test
    fun `auditVerifyReport json gives one entry per vault and the same exit codes`() {
        val tmp = Files.createTempDirectory("svod-audit-verify-json-")
        try {
            val good = tmp.resolve("good")
            val none = tmp.resolve("none")
            val bad = tmp.resolve("bad")
            listOf(good, none, bad).forEach { Files.createDirectories(it) }
            AuditLog(AuditLog.fileFor(good)).apply { record("a", "write", "ok", "n.md"); record("a", "edit", "ok", "n.md") }
            val badFile = AuditLog.fileFor(bad)
            AuditLog(badFile).apply { record("a", "write", "ok", "x.md"); record("a", "edit", "ok", "x.md") }
            Files.writeString(badFile, Files.readString(badFile).replace("x.md", "y.md"))

            val okOnly = SvodConfig(
                vaults = listOf(SvodConfig.VaultSettings("g", good.toString()), SvodConfig.VaultSettings("n", none.toString())),
            )
            val (lines, code) = auditVerifyReport(okOnly, json = true)
            assertEquals(0, code, lines.joinToString("\n"))
            val obj = Json.parseToJsonElement(lines.single()).jsonObject
            assertEquals("audit-verify", obj["command"]!!.jsonPrimitive.content)
            assertEquals(0, obj["exitCode"]!!.jsonPrimitive.int)
            val findings = obj["findings"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("g", "n"), findings.map { it["vault"]!!.jsonPrimitive.content })
            assertTrue(findings.all { it["check"]!!.jsonPrimitive.content == "audit-chain" })
            assertTrue(findings.all { it["level"]!!.jsonPrimitive.content == "ok" }, findings.toString())
            assertEquals(AuditLog.fileFor(good).toString(), findings[0]["path"]!!.jsonPrimitive.content)
            assertEquals(2, obj["summary"]!!.jsonObject["vaults"]!!.jsonPrimitive.int)
            assertFalse(Files.exists(AuditLog.fileFor(none)), "audit-verify must not create a log")

            val withBad = okOnly.copy(vaults = okOnly.vaults + SvodConfig.VaultSettings("b", bad.toString()))
            val (badLines, badCode) = auditVerifyReport(withBad, json = true)
            assertEquals(1, badCode, badLines.joinToString("\n"))
            val badObj = Json.parseToJsonElement(badLines.single()).jsonObject
            assertEquals(1, badObj["exitCode"]!!.jsonPrimitive.int)
            assertEquals(1, badObj["summary"]!!.jsonObject["broken"]!!.jsonPrimitive.int)
            val b = badObj["findings"]!!.jsonArray.map { it.jsonObject }.single { it["vault"]!!.jsonPrimitive.content == "b" }
            assertEquals("fail", b["level"]!!.jsonPrimitive.content)
            assertTrue("backup" in b["fix"]!!.jsonPrimitive.content, b.toString())
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `audit-rotate is parsed and listed in the usage`() {
        assertEquals(Command.AuditRotate(listOf("c.json")), parseCommand(arrayOf("audit-rotate", "c.json")))
        val u = usageText()
        assertTrue("svod-engine audit-rotate <config.json>" in u, u)
    }

    @Test
    fun `auditRotateReport rotates, skips a vault without a log and verify follows the archive`() {
        val tmp = Files.createTempDirectory("svod-audit-rotate-cli-")
        try {
            val has = tmp.resolve("has")
            val none = tmp.resolve("none")
            listOf(has, none).forEach { Files.createDirectories(it) }
            AuditLog(AuditLog.fileFor(has)).apply { record("a", "write", "ok", "n.md"); record("a", "edit", "ok", "n.md") }
            val config = SvodConfig(
                vaults = listOf(SvodConfig.VaultSettings("h", has.toString()), SvodConfig.VaultSettings("n", none.toString())),
            )
            val (lines, code) = auditRotateReport(config)
            assertEquals(0, code, lines.joinToString("\n"))
            assertTrue(lines.any { it.startsWith("vault h: archived 2 entries to archive/audit-") }, lines.joinToString("\n"))
            assertTrue(lines.any { it == "vault n: nothing to rotate" }, lines.joinToString("\n"))
            assertFalse(Files.exists(AuditLog.fileFor(none)))

            val (vLines, vCode) = auditVerifyReport(config)
            assertEquals(0, vCode, vLines.joinToString("\n"))
            assertTrue(vLines.any { it.startsWith("vault h: ok") && "3 chained" in it && "1 archived segments" in it }, vLines.joinToString("\n"))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `auditRotateReport refuses a broken chain with exit 1`() {
        val tmp = Files.createTempDirectory("svod-audit-rotate-bad-")
        try {
            val file = AuditLog.fileFor(tmp)
            AuditLog(file).apply { record("a", "write", "ok", "x.md"); record("a", "edit", "ok", "x.md") }
            Files.writeString(file, Files.readString(file).replace("x.md", "y.md"))
            val config = SvodConfig(vaults = listOf(SvodConfig.VaultSettings("b", tmp.toString())))
            val (lines, code) = auditRotateReport(config)
            assertEquals(1, code, lines.joinToString("\n"))
            assertTrue(lines.any { it.startsWith("vault b: refused:") }, lines.joinToString("\n"))
            assertTrue(Files.exists(file))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `auditVerifyReport reports ok, missing and broken chains`() {
        val tmp = Files.createTempDirectory("svod-audit-verify-")
        try {
            val good = tmp.resolve("good")
            val none = tmp.resolve("none")
            val bad = tmp.resolve("bad")
            listOf(good, none, bad).forEach { Files.createDirectories(it) }
            AuditLog(AuditLog.fileFor(good)).apply { record("a", "write", "ok", "n.md"); record("a", "edit", "ok", "n.md") }
            val badFile = AuditLog.fileFor(bad)
            AuditLog(badFile).apply { record("a", "write", "ok", "x.md"); record("a", "edit", "ok", "x.md") }
            Files.writeString(badFile, Files.readString(badFile).replace("x.md", "y.md"))

            val okOnly = SvodConfig(
                vaults = listOf(SvodConfig.VaultSettings("g", good.toString()), SvodConfig.VaultSettings("n", none.toString())),
            )
            val (lines, code) = auditVerifyReport(okOnly)
            assertEquals(0, code, lines.joinToString("\n"))
            assertTrue(lines.any { it.startsWith("vault g: ok") && "2 chained" in it }, lines.joinToString("\n"))
            assertTrue(lines.any { it == "vault n: no audit log" }, lines.joinToString("\n"))
            assertFalse(Files.exists(AuditLog.fileFor(none)), "audit-verify must not create a log")

            val withBad = okOnly.copy(vaults = okOnly.vaults + SvodConfig.VaultSettings("b", bad.toString()))
            val (badLines, badCode) = auditVerifyReport(withBad)
            assertEquals(1, badCode, badLines.joinToString("\n"))
            assertTrue(badLines.any { it.startsWith("vault b: BROKEN at line 1") }, badLines.joinToString("\n"))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `service is a command with a config path and an optional --install`() {
        assertEquals(Command.Service(listOf("c.json", "--install")), parseCommand(arrayOf("service", "c.json", "--install")))
        assertTrue("svod-engine service <config.json> [--install]" in usageText(), usageText())
        assertEquals(ServiceArgs("c.json", false), parseServiceArgs(listOf("c.json")))
        assertEquals(ServiceArgs("c.json", true), parseServiceArgs(listOf("c.json", "--install")))
        assertEquals(ServiceArgs("c.json", true), parseServiceArgs(listOf("--install", "c.json")))
        listOf(emptyList(), listOf("--install"), listOf("c.json", "--force"), listOf("a.json", "b.json"))
            .forEach { assertNull(parseServiceArgs(it), "$it") }
    }

    @Test
    fun `service refuses a missing or invalid config with one line and exit 2`() {
        val tmp = Files.createTempDirectory("svod-service-cli-")
        try {
            val broken = tmp.resolve("broken.json")
            Files.writeString(broken, "{ \"vaultPath\": ")
            for (path in listOf(tmp.resolve("missing.json"), broken)) {
                val report = serviceReport(ServiceArgs(path.toString(), true), "Linux", tmp.resolve("home"), tmp.resolve("svod").toString())
                assertEquals(2, report.code, "${report.stderr}")
                assertEquals("", report.stdout)
                val line = report.stderr.single()
                assertTrue(line.startsWith("svod-engine service: ") && '\n' !in line, line)
            }
            assertFalse(Files.exists(tmp.resolve("home")))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
