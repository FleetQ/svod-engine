package dev.svod.engine.lifecycle

import dev.svod.engine.core.VaultLock
import dev.svod.engine.core.VaultLockedException
import dev.svod.engine.security.Secrets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertNull
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConfigInitTest {

    @Test
    fun `init writes a config that loads through loadOrThrowValidated`() {
        val dir = Files.createTempDirectory("svod-init")
        val result = ConfigInit.write(dir, "none")
        assertEquals(dir.resolve("config.json"), result.configPath)
        assertTrue(Files.isRegularFile(result.configPath))

        val loaded = SvodConfig.loadOrThrowValidated(result.configPath)
        assertEquals(dir.resolve("vault").toAbsolutePath().toString(), loaded.vaultPath)
        assertEquals("127.0.0.1", loaded.host)
        assertEquals(7517, loaded.appApiPort)
        assertEquals(7518, loaded.mcpPort)
        assertEquals("none", loaded.embedder.provider)
        assertTrue(loaded.secretScanning)
        val agent = loaded.agents.single()
        assertEquals("WRITE", agent.role)
        assertEquals(result.token, agent.token)
    }

    @Test
    fun `init with demo writes the config and seeds the vault`() {
        val dir = Files.createTempDirectory("svod-init")
        val result = ConfigInit.write(dir, "none", demo = true)
        val loaded = SvodConfig.loadOrThrowValidated(result.configPath)
        val vault = java.nio.file.Path.of(loaded.vaultPath)
        DemoVault.NOTES.keys.forEach { assertTrue(Files.isRegularFile(vault.resolve(it)), it) }
    }

    @Test
    fun `init with demo never touches an existing vault or config`() {
        val busy = Files.createTempDirectory("svod-init")
        Files.createDirectories(busy.resolve("vault"))
        Files.writeString(busy.resolve("vault").resolve("mine.md"), "keep me")
        assertFailsWith<IllegalArgumentException> { ConfigInit.write(busy, "none", demo = true) }
        assertFalse(Files.exists(busy.resolve("config.json")))
        assertEquals("keep me", Files.readString(busy.resolve("vault").resolve("mine.md")))

        val withConfig = Files.createTempDirectory("svod-init")
        Files.writeString(withConfig.resolve("config.json"), "{}")
        assertFailsWith<IllegalArgumentException> { ConfigInit.write(withConfig, "none", demo = true) }
        assertFalse(Files.exists(withConfig.resolve("vault")))
        assertEquals("{}", Files.readString(withConfig.resolve("config.json")))
    }

    @Test
    fun `onnx-local is accepted and an unknown embedder is rejected`() {
        val dir = Files.createTempDirectory("svod-init")
        val onnx = ConfigInit.write(dir, "onnx-local")
        val loaded = SvodConfig.loadOrThrowValidated(onnx.configPath)
        assertEquals("onnx-local", loaded.embedder.provider)

        val other = Files.createTempDirectory("svod-init")
        assertFailsWith<IllegalArgumentException> { ConfigInit.write(other, "magic") }
        assertFalse(Files.exists(other.resolve("config.json")))
    }

    @Test
    fun `the agent token is random`() {
        val a = ConfigInit.write(Files.createTempDirectory("svod-init")).token
        val b = ConfigInit.write(Files.createTempDirectory("svod-init")).token
        assertNotEquals(a, b)
        for (t in listOf(a, b)) {
            assertTrue(t.startsWith(ConfigInit.TOKEN_PREFIX), t)
            assertTrue(t.length >= 40, "token too short: ${t.length}")
            assertNotEquals("friday-write-token", t)
        }
    }

    @Test
    fun `an existing config is never overwritten`() {
        val dir = Files.createTempDirectory("svod-init")
        val path = dir.resolve("config.json")
        val sentinel = """{"vaultPath":"/keep/me"}""".toByteArray()
        Files.write(path, sentinel)

        val e = assertFailsWith<IllegalArgumentException> { ConfigInit.write(dir, "none") }
        assertTrue(e.message!!.contains("not overwriting"), e.message)
        assertContentEquals(sentinel, Files.readAllBytes(path))
    }

    @Test
    fun `a dir path that is a regular file is rejected`() {
        val file = Files.createTempFile("svod-init", ".txt")
        assertFailsWith<IllegalArgumentException> { ConfigInit.write(file, "none") }
    }

    @Test
    fun `config file is owner-only on POSIX`() {
        val dir = Files.createTempDirectory("svod-init")
        if (Files.getFileAttributeView(dir, PosixFileAttributeView::class.java) == null) return
        val result = ConfigInit.write(dir)
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(result.configPath),
        )
    }

    @Test
    fun `client setup text carries the real endpoint and token`() {
        val dir = Files.createTempDirectory("svod-init")
        val result = ConfigInit.write(dir)
        val text = ConfigInit.clientSetup(result.config, result.token)

        val json = ConfigInit.mcpServersJson(result.config, result.token)
        assertTrue(text.contains(json), "setup text embeds the mcpServers block")
        val server = Json.parseToJsonElement(json).jsonObject["mcpServers"]!!.jsonObject["svod-memory"]!!.jsonObject
        assertEquals("http://127.0.0.1:7518/mcp", server["url"]!!.jsonPrimitive.content)
        assertEquals(
            "Bearer ${result.token}",
            server["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content,
        )

        assertTrue(
            text.contains(
                "claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp " +
                    "--header \"Authorization: Bearer ${result.token}\"",
            ),
            text,
        )
        assertTrue(text.contains(ConfigInit.SYSTEM_PROMPT))
        assertTrue(ConfigInit.SYSTEM_PROMPT.startsWith("You have a persistent, git-backed memory called Svod"))

        val snippets = ConfigInit.clientSnippets(result.config, result.token)
        assertEquals(
            listOf("Claude Desktop", "Cursor", "Claude Code", "Codex CLI", "VS Code / GitHub Copilot", "Windsurf", "Gemini CLI"),
            snippets.map { it.client },
        )
        for (s in snippets) {
            assertTrue(text.contains("${s.client} — ${s.where}:"), "heading for ${s.client}")
            assertTrue(text.contains(s.body), "body for ${s.client}")
            assertTrue(s.body.contains(result.token), "token in ${s.client}")
        }

        val heading = ConfigInit.INSTALL_LINKS_HEADING
        assertTrue(text.contains(heading), text)
        val afterHeading = text.substringAfter(heading)
        assertTrue(afterHeading.contains("Cursor: " + ConfigInit.cursorInstallLink(result.config, result.token)), text)
        assertTrue(afterHeading.contains("VS Code: " + ConfigInit.vscodeInstallLink(result.config, result.token)), text)
        assertTrue(afterHeading.contains(ConfigInit.installLinksText(result.config, result.token)), text)
        assertTrue(text.indexOf(heading) < text.indexOf("System prompt for your agent:"), "links come before the system prompt")
    }

    /** The query parameters of [link] (after `?`), split on `&` and `=` but not URL-decoded. */
    private fun rawQuery(link: String): Map<String, String> =
        link.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }

    @Test
    fun `cursor install link decodes to the mcpServers entry`() {
        val config = sample()
        val link = ConfigInit.cursorInstallLink(config, "tok-123")
        assertTrue(link.startsWith("cursor://anysphere.cursor-deeplink/mcp/install?"), link)
        val query = rawQuery(link)
        assertEquals("svod-memory", URLDecoder.decode(query["name"]!!, StandardCharsets.UTF_8))
        val decoded = String(Base64.getDecoder().decode(URLDecoder.decode(query["config"]!!, StandardCharsets.UTF_8)), StandardCharsets.UTF_8)
        assertEquals(
            server(ConfigInit.mcpServersJson(config, "tok-123"), "mcpServers"),
            Json.parseToJsonElement(decoded).jsonObject,
        )
    }

    @Test
    fun `vscode install link decodes to the vscode servers entry plus name`() {
        val config = sample()
        val link = ConfigInit.vscodeInstallLink(config, "tok-123")
        assertTrue(link.startsWith("vscode:mcp/install?"), link)
        assertFalse('+' in link, link)
        assertFalse(' ' in link, link)
        val decoded = Json.parseToJsonElement(URLDecoder.decode(link.substringAfter('?'), StandardCharsets.UTF_8)).jsonObject
        assertEquals("svod-memory", decoded["name"]!!.jsonPrimitive.content)
        assertEquals(
            server(ConfigInit.vscodeJson(config, "tok-123"), "servers"),
            JsonObject(decoded - "name"),
        )
        assertEquals("Bearer tok-123", decoded["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content)
    }

    @Test
    fun `next steps name the real config path in the start and doctor commands`() {
        val result = ConfigInit.write(Files.createTempDirectory("svod-init"))
        val p = result.configPath.toAbsolutePath().toString()
        val text = ConfigInit.nextSteps(result.configPath, demo = false)
        assertTrue("svod-engine $p" in text, text)
        assertTrue("svod-engine doctor $p" in text, text)
    }

    @Test
    fun `next steps quote a config path with spaces`() {
        val dir = Files.createTempDirectory("svod-init").resolve("with space")
        val result = ConfigInit.write(dir)
        val p = result.configPath.toAbsolutePath().toString()
        val text = ConfigInit.nextSteps(result.configPath, demo = false)
        assertTrue("svod-engine doctor \"$p\"" in text, text)
    }

    @Test
    fun `next steps run doctor and lint before starting the engine and quote shell metacharacters`() {
        val dir = Files.createTempDirectory("svod-init").resolve("a&b(c)")
        val result = ConfigInit.write(dir)
        val p = result.configPath.toAbsolutePath().toString()
        val lines = ConfigInit.nextSteps(result.configPath, demo = true).lines()
        val start = lines.indexOfFirst { "svod-engine \"$p\"" in it }
        assertTrue(start >= 0, lines.joinToString("\n"))
        assertTrue(lines.indexOfFirst { "svod-engine doctor \"$p\"" in it } in 0 until start, lines.joinToString("\n"))
        assertTrue(lines.indexOfFirst { "svod-engine lint \"$p\"" in it } in 0 until start, lines.joinToString("\n"))
    }

    @Test
    fun `next steps suggest --demo only when init ran without it`() {
        val result = ConfigInit.write(Files.createTempDirectory("svod-init"))
        val p = result.configPath.toAbsolutePath().toString()
        val without = ConfigInit.nextSteps(result.configPath, demo = false).lines()
        val hint = without.single { "init" in it && "--demo" in it }
        assertFalse(result.configPath.parent.toString() in hint, hint)
        val with = ConfigInit.nextSteps(result.configPath, demo = true)
        assertFalse("--demo" in with, with)
        assertTrue("svod-engine lint $p" in with, with)
    }

    @Test
    fun `next steps print the viewer URL after the start command`() {
        val result = ConfigInit.write(Files.createTempDirectory("svod-init"))
        val p = result.configPath.toAbsolutePath().toString()
        for (demo in listOf(false, true)) {
            val lines = ConfigInit.nextSteps(result.configPath, demo, result.config).lines()
            val start = lines.indexOfFirst { "start the engine: svod-engine $p" in it }
            val url = lines.indexOfFirst { "http://127.0.0.1:7517/" in it }
            assertTrue(start >= 0 && url > start, lines.joinToString("\n"))
            val other = ConfigInit.nextSteps(result.configPath, demo, result.config.copy(appApiPort = 9123))
            assertTrue("http://127.0.0.1:9123/" in other && "7517" !in other, other)
        }
        val last = ConfigInit.nextSteps(result.configPath, demo = true, result.config).trimEnd().lines().last()
        assertTrue("http://127.0.0.1:7517/" in last && "Memory review" in last, last)
    }

    @Test
    fun `next steps link docs that exist and name real subcommands`() {
        val text = listOf(false, true).joinToString("\n") { ConfigInit.nextSteps(java.nio.file.Paths.get("/tmp/svod/config.json"), demo = it) }
        val engineDir = java.nio.file.Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
        val repoRoot = engineDir.toAbsolutePath().parent
        val docs = Regex("""docs/[\w.-]+\.md""").findAll(text).map { it.value }.toList()
        assertTrue(docs.isNotEmpty(), text)
        for (d in docs) assertTrue(Files.exists(repoRoot.resolve(d)), "$d does not exist")
        val words = Regex("""svod-engine ([a-z][a-z-]*)""").findAll(text).map { it.groupValues[1] }.toList()
        assertTrue(words.isNotEmpty(), text)
        for (w in words) {
            val cmd = dev.svod.engine.parseCommand(arrayOf(w))
            assertTrue(
                cmd !is dev.svod.engine.Command.Run && cmd !is dev.svod.engine.Command.Unknown &&
                    cmd != dev.svod.engine.Command.Help && cmd != dev.svod.engine.Command.Version,
                "'$w' is not a real subcommand",
            )
        }
    }

    private fun sample(): SvodConfig = ConfigInit.generate(Files.createTempDirectory("svod-init"), "none", "tok-123")

    private fun server(json: String, root: String) =
        Json.parseToJsonElement(json).jsonObject[root]!!.jsonObject["svod-memory"]!!.jsonObject

    @Test
    fun `codex snippet is a TOML mcp_servers table with url and bearer header`() {
        val toml = ConfigInit.codexToml(sample(), "tok-123")
        val lines = toml.lines()
        assertTrue("[mcp_servers.svod-memory]" in lines, toml)
        assertTrue("url = \"http://127.0.0.1:7518/mcp\"" in lines, toml)
        assertTrue("http_headers = { \"Authorization\" = \"Bearer tok-123\" }" in lines, toml)

        val odd = ConfigInit.codexToml(sample(), "a\"b\\c")
        assertTrue(odd.contains("\"Bearer a\\\"b\\\\c\""), odd)

        val control = ConfigInit.codexToml(sample(), "x\ny\u0001")
        assertEquals(3, control.lines().size, control)
        assertTrue(control.contains("\"Bearer x\\ny\\u0001\""), control)
    }

    @Test
    fun `vscode snippet uses servers with type http`() {
        val s = server(ConfigInit.vscodeJson(sample(), "tok-123"), "servers")
        assertEquals("http", s["type"]!!.jsonPrimitive.content)
        assertEquals("http://127.0.0.1:7518/mcp", s["url"]!!.jsonPrimitive.content)
        assertEquals("Bearer tok-123", s["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content)
    }

    @Test
    fun `claude desktop snippet starts the stdio bridge with the token in env`() {
        val s = server(ConfigInit.claudeDesktopJson(sample(), "tok-123"), "mcpServers")
        assertEquals("svod-engine", s["command"]!!.jsonPrimitive.content)
        assertEquals(listOf("stdio"), s["args"]!!.jsonArray.map { it.jsonPrimitive.content })
        val env = s["env"]!!.jsonObject
        assertEquals("tok-123", env["SVOD_TOKEN"]!!.jsonPrimitive.content)
        assertEquals("http://127.0.0.1:7518/mcp", env["SVOD_MCP_URL"]!!.jsonPrimitive.content)
        assertFalse("url" in s)
        assertFalse("headers" in s)
        assertFalse(s["args"].toString().contains("tok-123"), "the token must not be on the command line")

        val snippets = ConfigInit.clientSnippets(sample(), "tok-123").associateBy { it.client }
        assertEquals(ConfigInit.claudeDesktopJson(sample(), "tok-123"), snippets.getValue("Claude Desktop").body)
        assertEquals("add to claude_desktop_config.json", snippets.getValue("Claude Desktop").where)
        assertEquals(ConfigInit.mcpServersJson(sample(), "tok-123"), snippets.getValue("Cursor").body)
        assertEquals("add to ~/.cursor/mcp.json", snippets.getValue("Cursor").where)
    }

    private fun initialised() = ConfigInit.write(Files.createTempDirectory("svod-add"))

    private fun root(path: java.nio.file.Path) = Json.parseToJsonElement(Files.readString(path)).jsonObject

    /** Rewrites the top-level object of the config at [path]. */
    private fun edit(path: java.nio.file.Path, change: (Map<String, JsonElement>) -> Map<String, JsonElement>) {
        Files.writeString(path, JsonObject(change(root(path))).toString())
    }

    @Test
    fun `addAgent appends an agent and keeps the first one`() {
        val first = initialised()
        val before = root(first.configPath)["agents"]!!.jsonArray.single()
        val added = ConfigInit.addAgent(first.configPath, "second")

        val loaded = SvodConfig.loadOrThrowValidated(first.configPath)
        assertEquals(listOf("agent", "second"), loaded.agents.map { it.agentId })
        assertEquals(before, root(first.configPath)["agents"]!!.jsonArray.first())
        assertEquals(first.token, loaded.agents[0].token)
        assertEquals(added.token, loaded.agents[1].token)
        assertTrue(added.token.startsWith("sva_"))
        assertNotEquals(first.token, added.token)
        assertEquals(loaded, added.config)
    }

    @Test
    fun `addAgent stores the options and defaults to WRITE anywhere`() {
        val dir = Files.createTempDirectory("svod-add")
        val path = ConfigInit.write(dir).configPath
        edit(path) { root ->
            val vaults = listOf("a", "b").map { id ->
                buildJsonObject {
                    put("id", id)
                    put("path", dir.resolve(id).toString())
                }
            }
            root - "vaultPath" + ("vaults" to JsonArray(vaults))
        }

        ConfigInit.addAgent(path, "reader", role = "read_only", name = "Reader", vaults = listOf("a", "b"))
        ConfigInit.addAgent(path, "writer", writePaths = listOf("projects/x", "notes"))
        ConfigInit.addAgent(path, "plain")

        val agents = SvodConfig.loadOrThrowValidated(path).agents.associateBy { it.agentId }
        assertEquals("READ_ONLY", agents.getValue("reader").role)
        assertEquals("Reader", agents.getValue("reader").name)
        assertEquals(listOf("a", "b"), agents.getValue("reader").vaults)
        assertEquals(listOf("projects/x", "notes"), agents.getValue("writer").writePaths)
        val plain = agents.getValue("plain")
        assertEquals("WRITE", plain.role)
        assertEquals(emptyList(), plain.vaults)
        assertNull(plain.writePaths)
    }

    @Test
    fun `addAgent keeps unknown keys and object grants and creates a missing agents array`() {
        val path = initialised().configPath
        edit(path) { root ->
            val agent = root["agents"]!!.jsonArray.single().jsonObject
            val grant = buildJsonObject {
                put("vault", "default")
                put("role", "reader")
            }
            val changed = JsonObject(agent + ("myNote" to JsonPrimitive("keep")) + ("vaults" to JsonArray(listOf(grant))))
            root + ("agents" to JsonArray(listOf(changed))) + ("futureKey" to JsonPrimitive(7))
        }
        val before = root(path)

        ConfigInit.addAgent(path, "second")

        val after = root(path)
        assertEquals(before["futureKey"], after["futureKey"])
        assertEquals(before["agents"]!!.jsonArray.single(), after["agents"]!!.jsonArray.first())
        assertEquals(before.keys.toList(), after.keys.toList())

        edit(path) { it - "agents" }
        ConfigInit.addAgent(path, "only")
        assertEquals(listOf("only"), SvodConfig.loadOrThrowValidated(path).agents.map { it.agentId })
    }

    @Test
    fun `addAgent refusals leave the file unchanged`() {
        val path = initialised().configPath
        val before = Files.readAllBytes(path)
        val refused = listOf<Pair<String, () -> Unit>>(
            "duplicate id" to { ConfigInit.addAgent(path, "agent") },
            "malformed id" to { ConfigInit.addAgent(path, "Not An Id") },
            "unknown role" to { ConfigInit.addAgent(path, "x", role = "ADMIN") },
            "unknown vault" to { ConfigInit.addAgent(path, "x", vaults = listOf("nope")) },
            "invalid writePath" to { ConfigInit.addAgent(path, "x", writePaths = listOf("../out")) },
            "read-only writePaths" to { ConfigInit.addAgent(path, "x", role = "READ_ONLY", writePaths = listOf("a")) },
        )
        for ((what, call) in refused) {
            assertFailsWith<IllegalArgumentException>(what) { call() }
            assertContentEquals(before, Files.readAllBytes(path), what)
        }
    }

    @Test
    fun `addAgent is refused while any vault is locked and creates no vault folder`() {
        val dir = Files.createTempDirectory("svod-add")
        val path = ConfigInit.write(dir).configPath
        edit(path) { root ->
            val vaults = listOf("a", "b", "missing").map { id ->
                buildJsonObject {
                    put("id", id)
                    put("path", dir.resolve(id).toString())
                }
            }
            root - "vaultPath" + ("vaults" to JsonArray(vaults))
        }
        VaultLock.acquire(Files.createDirectories(dir.resolve("a"))).close()
        Files.createDirectories(dir.resolve("b"))
        val before = Files.readAllBytes(path)

        VaultLock.acquire(dir.resolve("b")).use {
            assertFailsWith<VaultLockedException> { ConfigInit.addAgent(path, "second") }
            assertContentEquals(before, Files.readAllBytes(path))
        }
        // The lock on "a", taken before "b" refused, was released.
        VaultLock.acquire(dir.resolve("a")).close()

        ConfigInit.addAgent(path, "second")
        assertEquals(2, SvodConfig.loadOrThrowValidated(path).agents.size)
        assertFalse(Files.exists(dir.resolve("missing")))
    }

    @Test
    fun `addAgent leaves nothing behind in a vault folder no engine has opened`() {
        val first = initialised()
        val vault = Files.createDirectories(java.nio.file.Paths.get(first.config.vaultPath!!))
        ConfigInit.addAgent(first.configPath, "second")
        assertEquals(emptyList(), Files.list(vault).use { it.toList() })
    }

    @Test
    fun `addAgent accepts a loopback config with a stale grant`() {
        val path = initialised().configPath
        edit(path) { root ->
            val agent = root["agents"]!!.jsonArray.single().jsonObject
            root + ("agents" to JsonArray(listOf(JsonObject(agent + ("vaults" to JsonArray(listOf(JsonPrimitive("gone"))))))))
        }

        ConfigInit.addAgent(path, "second")

        assertEquals(listOf("agent", "second"), SvodConfig.loadOrThrowValidated(path).agents.map { it.agentId })
    }

    @Test
    fun `addAgent keeps the owner-only mode on POSIX`() {
        val path = initialised().configPath
        if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) == null) return
        ConfigInit.addAgent(path, "second")
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(path),
        )
    }

    private fun posix(path: java.nio.file.Path) =
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null

    /** Points the agent at [index] in the config at [path] to [token], keeping everything else. */
    private fun setToken(path: java.nio.file.Path, token: String, index: Int = 0) = edit(path) { root ->
        val agents = root.getValue("agents").jsonArray.mapIndexed { i, a ->
            if (i == index) JsonObject(a.jsonObject + ("token" to JsonPrimitive(token))) else a
        }
        root + ("agents" to JsonArray(agents))
    }

    @Test
    fun `rotateToken replaces a literal token`() {
        val first = initialised()
        val rotated = ConfigInit.rotateToken(first.configPath, "agent")

        assertTrue(rotated.token.startsWith("sva_"))
        assertNotEquals(first.token, rotated.token)
        val loaded = SvodConfig.loadOrThrowValidated(first.configPath)
        assertEquals(rotated.token, loaded.agents.single().token)
        assertEquals(loaded, rotated.config)
        assertEquals(loaded.agents.single(), rotated.agent)
        assertEquals(first.configPath, rotated.configPath)
        assertEquals(first.configPath, rotated.tokenPath)
    }

    @Test
    fun `rotateToken changes only that agent's token key`() {
        val path = initialised().configPath
        ConfigInit.addAgent(path, "second")
        ConfigInit.addAgent(path, "third")
        edit(path) { root ->
            val agents = root.getValue("agents").jsonArray.map { it.jsonObject }
            val grant = buildJsonObject {
                put("vault", "default")
                put("role", "reader")
            }
            val second = JsonObject(
                agents[1] + ("myNote" to JsonPrimitive("keep")) + ("vaults" to JsonArray(listOf(grant))) +
                    ("expiresAt" to JsonPrimitive("2020-01-01T00:00:00Z")) +
                    ("writePaths" to JsonArray(listOf(JsonPrimitive("notes")))),
            )
            root + ("agents" to JsonArray(listOf(agents[0], second, agents[2]))) + ("futureKey" to JsonPrimitive(7))
        }
        val before = root(path)

        val rotated = ConfigInit.rotateToken(path, "second")

        val after = root(path)
        val oldAgents = before.getValue("agents").jsonArray
        val newAgents = after.getValue("agents").jsonArray
        assertEquals(before.keys.toList(), after.keys.toList())
        assertEquals(before - "agents", after - "agents")
        assertEquals(oldAgents[0], newAgents[0])
        assertEquals(oldAgents[2], newAgents[2])
        assertEquals(oldAgents[1].jsonObject.keys.toList(), newAgents[1].jsonObject.keys.toList())
        assertEquals(JsonObject(oldAgents[1].jsonObject + ("token" to JsonPrimitive(rotated.token))), newAgents[1])
    }

    @Test
    fun `rotateToken writes a file ref's new value into that file and leaves the config alone`() {
        val path = initialised().configPath
        val tokenFile = path.resolveSibling("agent.token")
        Files.writeString(tokenFile, "old-" + "value-that-is-much-longer-than-the-new-one".repeat(3) + "\n")
        val ref = "file:$tokenFile"
        setToken(path, ref)
        val mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----")
        if (posix(tokenFile)) Files.setPosixFilePermissions(tokenFile, mode)
        val owner = Files.getOwner(tokenFile)
        val before = Files.readAllBytes(path)

        val rotated = ConfigInit.rotateToken(path, "agent")

        assertTrue(rotated.token.startsWith("sva_"))
        assertEquals(rotated.token, Files.readString(tokenFile))
        assertEquals(rotated.token, Secrets.resolve(ref))
        assertEquals(tokenFile, rotated.tokenPath)
        assertContentEquals(before, Files.readAllBytes(path))
        assertEquals(owner, Files.getOwner(tokenFile))
        if (posix(tokenFile)) assertEquals(mode, Files.getPosixFilePermissions(tokenFile))
    }

    @Test
    fun `rotateToken refusals leave the config and token files unchanged`() {
        val path = initialised().configPath
        ConfigInit.addAgent(path, "second")
        val dir = path.parent
        val shared = Files.writeString(dir.resolve("shared.token"), "shared-value")
        val missing = dir.resolve("missing.token")

        fun refused(what: String, ref: String? = null, id: String = "agent", change: () -> Unit = {}): String {
            val original = Files.readAllBytes(path)
            if (ref != null) setToken(path, ref)
            change()
            val before = Files.readAllBytes(path)
            val e = assertFailsWith<IllegalArgumentException>(what) { ConfigInit.rotateToken(path, id) }
            assertContentEquals(before, Files.readAllBytes(path), what)
            assertEquals("shared-value", Files.readString(shared), what)
            Files.write(path, original)
            return e.message!!
        }

        assertTrue("svod-engine agents" in refused("unknown agent", id = "nobody"))
        assertTrue("SVOD_ROTATE_TEST" in refused("env ref", ref = "env:SVOD_ROTATE_TEST"))
        assertTrue("Keychain" in refused("keychain ref", ref = "keychain:svod/agent"))
        refused("missing token file", ref = "file:$missing")
        assertFalse(Files.exists(missing))
        refused("directory", ref = "file:$dir")
        refused("file shared with another agent", ref = "file:$shared") { setToken(path, "file:$shared", index = 1) }
        refused("same file by another spelling", ref = "file:$shared") {
            setToken(path, "file:$dir/./shared.token", index = 1)
        }
        refused("file shared with a user key", ref = "file:$shared") {
            edit(path) { root ->
                val user = buildJsonObject {
                    put("userId", "alice")
                    put("name", "Alice")
                    put("email", "alice@example.com")
                    put("keyRef", "file:$shared")
                }
                root + ("users" to JsonArray(listOf(user)))
            }
        }
    }

    @Test
    fun `rotateToken is refused while any vault is locked and creates no vault folder or lock`() {
        val dir = Files.createTempDirectory("svod-rotate")
        val path = ConfigInit.write(dir).configPath
        edit(path) { root ->
            val vaults = listOf("a", "b", "unopened", "missing").map { id ->
                buildJsonObject {
                    put("id", id)
                    put("path", dir.resolve(id).toString())
                }
            }
            root - "vaultPath" + ("vaults" to JsonArray(vaults))
        }
        VaultLock.acquire(Files.createDirectories(dir.resolve("a"))).close()
        Files.createDirectories(dir.resolve("b"))
        Files.createDirectories(dir.resolve("unopened"))
        val before = Files.readAllBytes(path)

        VaultLock.acquire(dir.resolve("b")).use {
            assertFailsWith<VaultLockedException> { ConfigInit.rotateToken(path, "agent") }
            assertContentEquals(before, Files.readAllBytes(path))
        }
        // The lock on "a", taken before "b" refused, was released.
        VaultLock.acquire(dir.resolve("a")).close()

        ConfigInit.rotateToken(path, "agent")
        assertFalse(Files.exists(dir.resolve("unopened").resolve(".svod")))
        assertFalse(Files.exists(dir.resolve("missing")))
    }

    @Test
    fun `rotateToken keeps the owner-only mode on POSIX`() {
        val path = initialised().configPath
        if (!posix(path)) return
        ConfigInit.rotateToken(path, "agent")
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(path),
        )
    }

    @Test
    fun `mcpUrl honours publicMcpUrl and mcpTls`() {
        val base = sample()
        assertEquals("http://127.0.0.1:7518/mcp", ConfigInit.mcpUrl(base))
        val tls = base.copy(mcpTls = SvodConfig.TlsSettings("ks.p12", "env:KS_PASS", "svod", "env:KEY_PASS"))
        assertEquals("https://127.0.0.1:7518/mcp", ConfigInit.mcpUrl(tls))
        assertEquals("https://memory.example.com/mcp", ConfigInit.mcpUrl(tls.copy(publicMcpUrl = "https://memory.example.com/mcp")))
        assertEquals("http://127.0.0.1:7518/mcp", ConfigInit.mcpUrl(base.copy(publicMcpUrl = " ")))
        assertEquals("http://[::1]:7518/mcp", ConfigInit.mcpUrl(base.copy(host = "::1")))
    }

    @Test
    fun `reviewViewerUrl follows the bind address, TLS and the port passed in`() {
        val base = sample()
        assertEquals("http://127.0.0.1:4321/", ConfigInit.reviewViewerUrl(base, 4321))
        assertEquals("http://localhost:4321/", ConfigInit.reviewViewerUrl(base.copy(host = "localhost"), 4321))
        assertEquals("http://[::1]:4321/", ConfigInit.reviewViewerUrl(base.copy(host = "::1"), 4321))
        assertEquals("http://[::1]:4321/", ConfigInit.reviewViewerUrl(base.copy(host = "[::1]"), 4321))
        val tls = SvodConfig.TlsSettings("ks.p12", "env:KS_PASS", "svod", "env:KEY_PASS")
        assertEquals(
            "https://memory.example.com:4321/",
            ConfigInit.reviewViewerUrl(base.copy(host = "memory.example.com", appApiTls = tls), 4321),
        )
    }

    @Test
    fun `reviewViewerUrl is null when the public address is unknown or no viewer is served`() {
        val base = sample()
        for (host in listOf("0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0", "", " ", "*")) {
            assertNull(ConfigInit.reviewViewerUrl(base.copy(host = host), 4321), "host '$host'")
        }
        assertNull(ConfigInit.reviewViewerUrl(base.copy(publicMcpUrl = "https://memory.example.com/mcp"), 4321))
        assertNull(ConfigInit.reviewViewerUrl(base.copy(webViewer = false), 4321))
        assertNull(ConfigInit.reviewViewerUrl(base.copy(localAdmin = false), 4321))

        val dir = Files.createTempDirectory("svod-viewer").toString()
        assertEquals("http://127.0.0.1:4321/", ConfigInit.reviewViewerUrl(base.copy(localAdmin = false, webViewerPath = dir), 4321))
        assertNull(ConfigInit.reviewViewerUrl(base.copy(webViewer = false, webViewerPath = dir), 4321))
        assertNull(ConfigInit.reviewViewerUrl(base.copy(webViewerPath = "$dir/missing"), 4321))
    }

    @Test
    fun `claude code line quotes a url with shell metacharacters`() {
        val base = sample()
        assertTrue(" http://127.0.0.1:7518/mcp --header" in ConfigInit.claudeCodeLine(base, "t"))
        assertTrue(" \"http://[::1]:7518/mcp\" --header" in ConfigInit.claudeCodeLine(base.copy(host = "::1"), "t"))
        val query = base.copy(publicMcpUrl = "https://memory.example.com/mcp?a=1&b=2")
        assertTrue(" \"https://memory.example.com/mcp?a=1&b=2\" --header" in ConfigInit.claudeCodeLine(query, "t"))
    }

    @Test
    fun `windsurf snippet uses serverUrl`() {
        val s = server(ConfigInit.windsurfJson(sample(), "tok-123"), "mcpServers")
        assertEquals("http://127.0.0.1:7518/mcp", s["serverUrl"]!!.jsonPrimitive.content)
        assertFalse("url" in s)
        assertEquals("Bearer tok-123", s["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content)
    }

    private fun tempLauncher(name: String): java.nio.file.Path =
        Files.createFile(Files.createTempDirectory("svod-launcher").resolve(name))

    private fun absolute(path: java.nio.file.Path): String = path.toAbsolutePath().normalize().toString()

    private val native = mapOf("org.graalvm.nativeimage.imagecode" to "runtime")

    @Test
    fun `resolveLauncher prefers an existing jpackage app-path over the process command`() {
        val app = tempLauncher("SvodEngine")
        val other = tempLauncher("other")
        val properties = native + ("jpackage.app-path" to app.toString())
        assertEquals(absolute(app), ConfigInit.resolveLauncher(properties::get) { other.toString() })
    }

    @Test
    fun `resolveLauncher returns the absolute normalized process command of a native binary`() {
        val binary = tempLauncher("svod-engine-linux-x64")
        assertEquals(absolute(binary), ConfigInit.resolveLauncher(native::get) { binary.toString() })

        val relative = java.nio.file.Path.of("").toAbsolutePath().relativize(binary).toString()
        assertEquals(absolute(binary), ConfigInit.resolveLauncher(native::get) { "./$relative" })
    }

    @Test
    fun `resolveLauncher falls back to svod-engine`() {
        val java = tempLauncher("java")
        val none = emptyMap<String, String>()
        assertEquals("svod-engine", ConfigInit.resolveLauncher(none::get) { java.toString() })

        val missing = java.resolveSibling("missing").toString()
        for (appPath in listOf(" ", missing)) {
            val properties = mapOf("jpackage.app-path" to appPath)
            assertEquals("svod-engine", ConfigInit.resolveLauncher(properties::get) { java.toString() }, appPath)
        }

        assertEquals("svod-engine", ConfigInit.resolveLauncher(native::get) { null })
        assertEquals("svod-engine", ConfigInit.resolveLauncher(native::get) { missing })
        assertEquals("svod-engine", ConfigInit.resolveLauncher(native::get) { throw UnsupportedOperationException("no") })
    }

    @Test
    fun `client config carries the raw launcher path in command`() {
        val config = sample()
        for (launcher in listOf("/opt/Svod Engine/bin/SvodEngine", "C:\\Program Files\\SvodEngine\\SvodEngine.exe")) {
            val json = ConfigInit.claudeDesktopJson(config, "tok-123", launcher)
            val s = server(json, "mcpServers")
            assertEquals(launcher, s["command"]!!.jsonPrimitive.content)
            assertEquals(listOf("stdio"), s["args"]!!.jsonArray.map { it.jsonPrimitive.content })
            val snippets = ConfigInit.clientSnippets(config, "tok-123", launcher)
            assertEquals(json, snippets.single { it.client == "Claude Desktop" }.body)
            assertTrue(json in ConfigInit.clientSetup(config, "tok-123", launcher))
        }
    }

    @Test
    fun `next steps use the launcher in every command`() {
        val config = java.nio.file.Paths.get("/tmp/svod/config.json")
        val p = config.toAbsolutePath().toString()
        for ((launcher, word) in listOf("/opt/svod/SvodEngine" to "/opt/svod/SvodEngine", "/opt/my apps/SvodEngine" to "\"/opt/my apps/SvodEngine\"")) {
            val plain = ConfigInit.nextSteps(config, demo = false, launcher = launcher, windows = false)
            val demo = ConfigInit.nextSteps(config, demo = true, launcher = launcher, windows = false)
            assertTrue("$word doctor $p" in plain, plain)
            assertTrue("start the engine: $word $p" in plain, plain)
            assertTrue("$word init ~/svod-demo --demo" in plain, plain)
            assertTrue("$word lint $p" in demo, demo)
            assertFalse("svod-engine " in plain + demo, plain + demo)
            assertFalse("PowerShell" in plain + demo, plain + demo)
        }
    }

    @Test
    fun `next steps quote paths so that a POSIX shell takes them literally`() {
        if (java.io.File.separatorChar != '/') return
        val cases = listOf(
            "/o/a\$b/x" to "'/o/a\$b/x'",
            "/o/a`b/x" to "'/o/a`b/x'",
            "/o/a\"b/x" to "'/o/a\"b/x'",
            "/o/a\\b/x" to "'/o/a\\b/x'",
            "/o/a!b/x" to "'/o/a!b/x'",
            "/o/a'b/x" to "\"/o/a'b/x\"",
            "/o/a'\$b/x" to "'/o/a'\\''\$b/x'",
        )
        for ((raw, quoted) in cases) {
            val text = ConfigInit.nextSteps(java.nio.file.Paths.get(raw), demo = false, launcher = raw, windows = false)
            assertTrue("start the engine: $quoted $quoted\n" in text, "$raw: $text")
        }
    }

    @Test
    fun `next steps on Windows keep backslashes and add the PowerShell hint only for a quoted launcher`() {
        val config = java.nio.file.Paths.get("/tmp/svod/config.json")

        val bare = "C:\\Tools\\SvodEngine.exe"
        val unquoted = ConfigInit.nextSteps(config, demo = false, launcher = bare, windows = true)
        assertTrue("start the engine: $bare " in unquoted, unquoted)
        assertFalse("PowerShell" in unquoted, unquoted)

        // cmd ends an unquoted command name at `,` and `=` as well as at a space.
        for (dir in listOf("Program Files", "a,b", "a=b")) {
            val launcher = "C:\\$dir\\SvodEngine\\SvodEngine.exe"
            val quoted = ConfigInit.nextSteps(config, demo = false, launcher = launcher, windows = true)
            assertTrue("start the engine: \"$launcher\" " in quoted, quoted)
            assertTrue("PowerShell" in quoted && "`& `" in quoted, quoted)
            assertFalse("single quotes" in quoted, quoted)
        }
    }

    @Test
    fun `next steps on Windows name single quotes for a path PowerShell would expand`() {
        val config = java.nio.file.Paths.get("/tmp/svod/config.json")
        for (launcher in listOf("C:\\a\$b\\SvodEngine.exe", "C:\\a`b\\SvodEngine.exe")) {
            val text = ConfigInit.nextSteps(config, demo = false, launcher = launcher, windows = true)
            assertTrue("start the engine: \"$launcher\" " in text, text)
            assertTrue("in PowerShell, use single quotes" in text, text)
        }
    }

    @Test
    fun `next steps on Windows give the demo folder as an absolute path`() {
        val config = java.nio.file.Paths.get("/tmp/svod/config.json")
        val text = ConfigInit.nextSteps(config, demo = false, launcher = "C:\\Tools\\SvodEngine.exe", windows = true)
        val hint = text.lines().single { "--demo" in it }
        assertFalse("~/svod-demo" in hint, hint)
        assertTrue(java.nio.file.Paths.get(System.getProperty("user.home"), "svod-demo").toAbsolutePath().toString() in hint, hint)
    }

    @Test
    fun `gemini snippet uses httpUrl`() {
        val s = server(ConfigInit.geminiJson(sample(), "tok-123"), "mcpServers")
        assertEquals("http://127.0.0.1:7518/mcp", s["httpUrl"]!!.jsonPrimitive.content)
        assertEquals("Bearer tok-123", s["headers"]!!.jsonObject["Authorization"]!!.jsonPrimitive.content)
    }
}
