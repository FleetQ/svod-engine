package dev.svod.engine.lifecycle

import dev.svod.engine.core.VaultLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64

/**
 * `svod-engine init [dir]`: writes a new, valid `config.json` (vault in `<dir>/vault`, loopback
 * ports, one WRITE agent with a random token) and renders the snippets a new user pastes into an
 * MCP client. Never overwrites an existing config.
 */
object ConfigInit {
    const val TOKEN_PREFIX = "sva_"
    const val SERVER_NAME = "svod-memory"
    val EMBEDDERS = listOf("none", "onnx-local")

    private val random = SecureRandom()
    private val prettyJson = Json { prettyPrint = true }

    /** Reads a config like [SvodConfig.load] does. */
    private val configJson = Json { ignoreUnknownKeys = true }
    private val OWNER_RW = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)

    data class Result(val configPath: Path, val config: SvodConfig, val token: String)

    /** A 256-bit agent token, base64url without padding, with a recognisable prefix. */
    fun newToken(): String {
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun generate(dir: Path, embedder: String, token: String): SvodConfig {
        require(embedder in EMBEDDERS) { "--embedder must be one of $EMBEDDERS, was '$embedder'" }
        val config = SvodConfig(
            vaultPath = dir.resolve("vault").toAbsolutePath().toString(),
            host = "127.0.0.1",
            appApiPort = 7517,
            mcpPort = 7518,
            embedder = SvodConfig.EmbedderSettings(provider = embedder),
            secretScanning = true,
            agents = listOf(SvodConfig.AgentSettings(token = token, agentId = "agent", role = "WRITE", name = "My agent")),
        )
        val errors = config.validate()
        require(errors.isEmpty()) { "generated config is invalid:\n - " + errors.joinToString("\n - ") }
        return config
    }

    /**
     * Creates [dir] if needed and creates `<dir>/config.json` atomically (fails if it exists), so an
     * existing file is never touched (no check-then-write race). On POSIX the file is created
     * owner-only (rw-------), never briefly world-readable. A write that fails part-way removes the
     * file again, so a retry is not blocked by a truncated config.
     *
     * With [demo] it also seeds the vault with [DemoVault]'s sample notes. That refuses an existing config
     * or a non-empty vault folder before writing anything, and removes the new config if seeding fails.
     */
    fun write(dir: Path, embedder: String = "none", demo: Boolean = false): Result {
        val token = newToken()
        val config = generate(dir, embedder, token)
        require(!Files.exists(dir) || Files.isDirectory(dir)) { "$dir exists and is not a directory" }
        // Refuse a non-empty vault before the config is written; an existing config is refused by the atomic
        // create below, which also runs before seeding. Either way a refused demo leaves nothing behind.
        if (demo) DemoVault.requireSeedable(Path.of(config.vaultPath))
        Files.createDirectories(dir)
        val path = dir.resolve("config.json")
        try {
            try {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_RW))
            } catch (_: UnsupportedOperationException) {
                Files.createFile(path) // no POSIX permissions on this file system (Windows)
            }
        } catch (e: FileAlreadyExistsException) {
            throw IllegalArgumentException("config already exists at $path; not overwriting", e)
        }
        try {
            Files.writeString(path, SvodConfig.toJson(config))
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(path) }
            throw e
        }
        if (demo) {
            try {
                DemoVault.seed(Path.of(config.vaultPath), config.secretScanning)
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(path) }
                throw e
            }
        }
        return Result(path, config, token)
    }

    /**
     * Appends one agent with a fresh token to the existing config at [configPath], with the engine stopped:
     * every vault that has a lock file is locked while the file is read and written. The edit is made on the raw
     * JSON, so other entries and keys the engine does not know are kept. A refusal leaves the file untouched.
     */
    fun addAgent(
        configPath: Path,
        agentId: String,
        role: String = "WRITE",
        name: String? = null,
        vaults: List<String> = emptyList(),
        writePaths: List<String> = emptyList(),
    ): Result =
        withVaultLocks(configPath) {
            val original = Files.readAllBytes(configPath)
            val source = original.toString(StandardCharsets.UTF_8)
            val current = configJson.decodeFromString(SvodConfig.serializer(), source)
            val raw = configJson.parseToJsonElement(source).jsonObject

            val idPattern = AgentController.ID_PATTERN
            require(idPattern.matches(agentId)) { "invalid agentId '$agentId' (must match ${idPattern.pattern})" }
            require(current.agents.none { it.agentId == agentId }) { "agent id already exists: $agentId" }
            val storedRole = role.uppercase()
            require(storedRole != "READ_ONLY" || writePaths.isEmpty()) { "a READ_ONLY agent cannot have write paths" }

            val token = newToken()
            val agent = SvodConfig.AgentSettings(
                token = token,
                agentId = agentId,
                role = storedRole,
                name = name,
                vaults = vaults,
                writePaths = writePaths.ifEmpty { null },
            )
            // Only errors the new agent introduces refuse it, so an old stale grant stays tolerated.
            val known = current.validate().toSet()
            fun check(config: SvodConfig) {
                val errors = config.validate().filterNot { it in known }
                require(errors.isEmpty()) { "cannot add the agent:\n - " + errors.joinToString("\n - ") }
            }
            check(current.copy(agents = current.agents + agent))

            val entry = configJson.parseToJsonElement(SvodConfig.toJson(SvodConfig(agents = listOf(agent))))
                .jsonObject.getValue("agents").jsonArray.single()
            val agents = JsonArray(raw["agents"]?.jsonArray.orEmpty() + entry)
            val text = prettyJson.encodeToString(JsonObject.serializer(), JsonObject(raw + ("agents" to agents)))
            val updated = configJson.decodeFromString(SvodConfig.serializer(), text)
            check(updated)
            // No backup copy: it would also hold tokens.
            writeInPlace(configPath, text, original)
            Result(configPath, updated, token)
        }

    /** [tokenPath] is the file that now holds the token: the config, or the `file:` ref's target. */
    data class Rotation(
        val configPath: Path,
        val config: SvodConfig,
        val token: String,
        val agent: SvodConfig.AgentSettings,
        val tokenPath: Path,
    )

    /**
     * Gives one agent a fresh token, with the engine stopped (same locking as [addAgent]). A literal token is replaced
     * in the raw JSON of [configPath]; a `file:` ref keeps the config and gets the new value in its existing file.
     * `env:` and `keychain:` values are changed at their source, so they are refused. A refusal changes nothing.
     */
    fun rotateToken(configPath: Path, agentId: String): Rotation =
        withVaultLocks(configPath) {
            val original = Files.readAllBytes(configPath)
            val source = original.toString(StandardCharsets.UTF_8)
            val current = configJson.decodeFromString(SvodConfig.serializer(), source)
            val raw = configJson.parseToJsonElement(source).jsonObject
            val index = current.agents.indexOfFirst { it.agentId == agentId }
            require(index >= 0) {
                "unknown agent id: $agentId (list them with: svod-engine agents ${shellPath(configPath)})"
            }
            val agent = current.agents[index]
            val ref = agent.token
            when {
                ref.startsWith("env:") -> throw IllegalArgumentException(
                    "the token of '$agentId' is $ref; set a new value for the variable ${ref.removePrefix("env:")} " +
                        "where the engine is started and restart it",
                )
                ref.startsWith("keychain:") -> throw IllegalArgumentException(
                    "the token of '$agentId' is $ref; update that Keychain item and restart the engine",
                )
                ref.startsWith("file:") -> rotateTokenFile(configPath, current, raw, agent)
                else -> {
                    val token = newToken()
                    val agents = raw.getValue("agents").jsonArray.toMutableList()
                    agents[index] = JsonObject(agents[index].jsonObject + ("token" to JsonPrimitive(token)))
                    val text = prettyJson.encodeToString(
                        JsonObject.serializer(),
                        JsonObject(raw + ("agents" to JsonArray(agents))),
                    )
                    val updated = configJson.decodeFromString(SvodConfig.serializer(), text)
                    // Only errors the new token introduces refuse it, as in addAgent.
                    val errors = updated.validate() - current.validate().toSet()
                    require(errors.isEmpty()) { "cannot rotate the token:\n - " + errors.joinToString("\n - ") }
                    writeInPlace(configPath, text, original)
                    Rotation(configPath, updated, token, updated.agents[index], configPath)
                }
            }
        }

    private fun rotateTokenFile(
        configPath: Path,
        config: SvodConfig,
        raw: JsonObject,
        agent: SvodConfig.AgentSettings,
    ): Rotation {
        // The same resolution as Secrets.resolve.
        val path = Paths.get(agent.token.removePrefix("file:"))
        require(Files.isRegularFile(path)) {
            "token file ${path.toAbsolutePath()} of '${agent.agentId}' is not an existing file; " +
                // Creating it here would rotate a file the engine never reads and leave the old token valid.
                if (path.isAbsolute) "create it owner-only and readable by the engine's user, then run this again"
                else "its ref is a relative path, so run this from the folder the engine is started in"
        }
        val real = path.toRealPath()
        // The agent's own ref is one of the matches, so a second one means something else reads the file too.
        val users = fileRefs(raw).count { other ->
            runCatching { Files.isSameFile(Paths.get(other.removePrefix("file:")), real) }.getOrDefault(false)
        }
        require(users <= 1) {
            "token file ${path.toAbsolutePath()} is also used elsewhere in the config; give '${agent.agentId}' its own file first"
        }
        val token = newToken()
        val original = Files.readAllBytes(path)
        writeInPlace(path, token, original)
        return Rotation(configPath, config, token, agent, path)
    }

    /** Every `file:` string anywhere in [element]. */
    private fun fileRefs(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.values.flatMap(::fileRefs)
        is JsonArray -> element.flatMap(::fileRefs)
        is JsonPrimitive -> listOfNotNull(element.content.takeIf { element.isString && it.startsWith("file:") })
    }

    /** Runs [block] while every vault of the valid config at [configPath] that has a lock file is locked. */
    private fun <T> withVaultLocks(configPath: Path, block: () -> T): T {
        val locks = mutableListOf<VaultLock>()
        try {
            for (vault in SvodConfig.loadOrThrowValidated(configPath).resolvedVaults()) {
                val dir = Path.of(vault.path)
                // An engine running on the vault always has a lock file. Without one, acquire would leave a new
                // `.svod/lock` behind: `clone` then refuses the folder, and run as root it shuts the engine user out.
                // `notExists` is false when the folder cannot be read, so that case still fails in acquire.
                if (!Files.notExists(dir.resolve(".svod").resolve("lock"))) locks += VaultLock.acquire(dir)
            }
            return block()
        } finally {
            locks.forEach { it.close() }
        }
    }

    /**
     * Overwrites the existing file at [path] in place, so mode, owner and symlinks are kept; it is never created.
     * A failed write puts [original] back.
     */
    private fun writeInPlace(path: Path, text: String, original: ByteArray) {
        try {
            Files.writeString(path, text, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.write(path, original) }
            throw e
        }
    }

    /** True when the POSIX mode lets the group or anyone else read the file; false when the mode cannot be read (Windows). */
    internal fun readableByOthers(path: Path): Boolean = runCatching {
        Files.getPosixFilePermissions(path).any { it == PosixFilePermission.GROUP_READ || it == PosixFilePermission.OTHERS_READ }
    }.getOrDefault(false)

    /** `publicMcpUrl` when set, else the bind address (IPv6 in brackets), over https when `mcpTls` is set. */
    fun mcpUrl(config: SvodConfig): String {
        config.publicMcpUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val host = if (':' in config.host && !config.host.startsWith("[")) "[${config.host}]" else config.host
        return "${if (config.mcpTls != null) "https" else "http"}://$host:${config.mcpPort}/mcp"
    }

    /**
     * The web viewer's address for `reviewUrl` links, with the App API's bound [port]. Null when it is unknown or
     * useless: behind a proxy (`publicMcpUrl` set), a blank or wildcard bind address, or no viewer served (the
     * same rule as the App API's).
     */
    fun reviewViewerUrl(config: SvodConfig, port: Int): String? {
        if (!config.publicMcpUrl.isNullOrBlank()) return null
        if (config.webViewer == false) return null
        val served = config.webViewerPath?.let { java.io.File(it).isDirectory } ?: config.bundledViewerEnabled()
        if (!served) return null
        val host = config.host.removeSurrounding("[", "]")
        if (host.isBlank() || host in setOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0", "*")) return null
        val authority = if (':' in host) "[$host]" else host
        return "${if (config.appApiTls != null) "https" else "http"}://$authority:$port/"
    }

    /**
     * A JSON MCP client entry: `{ <root>: { svod-memory: { [type], <urlKey>: url, headers: { Authorization } } } }`.
     * The clients differ only in the root key, the URL key name and whether they want `type`.
     */
    private fun serverJson(root: String, urlKey: String, config: SvodConfig, token: String, type: String? = null): String =
        prettyJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                putJsonObject(root) { put(SERVER_NAME, serverEntry(urlKey, config, token, type)) }
            },
        )

    /** The inner server object `{ [type], <urlKey>: url, headers: { Authorization } }`, shared by snippets and links. */
    private fun serverEntry(urlKey: String, config: SvodConfig, token: String, type: String? = null): JsonObject =
        buildJsonObject {
            if (type != null) put("type", type)
            put(urlKey, mcpUrl(config))
            putJsonObject("headers") { put("Authorization", "Bearer $token") }
        }

    /**
     * Cursor's one-click install link: the `mcpServers` server entry as compact JSON, Base64- and then
     * URL-encoded. It uses Cursor's own `cursor://` scheme on purpose: the web-redirect form
     * (cursor.com/install-mcp) would send the bearer token through a third-party server in a query string.
     */
    fun cursorInstallLink(config: SvodConfig, token: String): String {
        val json = Json.encodeToString(JsonObject.serializer(), serverEntry("url", config, token))
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        return "cursor://anysphere.cursor-deeplink/mcp/install?name=$SERVER_NAME&config=" +
            URLEncoder.encode(b64, StandardCharsets.UTF_8)
    }

    /**
     * VS Code's one-click install link: `{name, type: http, url, headers}` as URL-encoded compact JSON,
     * spaces as `%20`. It uses VS Code's own `vscode:` scheme on purpose: the web-redirect form
     * (vscode.dev/redirect) would send the bearer token through a third-party server in a query string.
     */
    fun vscodeInstallLink(config: SvodConfig, token: String): String {
        val obj = buildJsonObject {
            put("name", SERVER_NAME)
            for ((k, v) in serverEntry("url", config, token, type = "http")) put(k, v)
        }
        val json = Json.encodeToString(JsonObject.serializer(), obj)
        return "vscode:mcp/install?" + URLEncoder.encode(json, StandardCharsets.UTF_8).replace("+", "%20")
    }

    /**
     * The line `init` prints above [installLinksText]. It points at the OS link opener, quoted: an unquoted
     * link in a shell is cut at `&`, and a browser address bar may send the token to its search provider.
     */
    const val INSTALL_LINKS_HEADING =
        "One-click install (they carry your token; open one quoted with your OS link opener, " +
            "e.g. open '<link>' on macOS or xdg-open '<link>' on Linux, not in a browser address bar):"

    /** The one-click install links `init` prints and the README shows: a `Cursor:` and a `VS Code:` line. */
    fun installLinksText(config: SvodConfig, token: String): String =
        "Cursor: ${cursorInstallLink(config, token)}\n" +
            "VS Code: ${vscodeInstallLink(config, token)}"

    /** The Cursor `mcpServers` entry. */
    fun mcpServersJson(config: SvodConfig, token: String): String = serverJson("mcpServers", "url", config, token)

    /** The launcher name printed when the running one cannot be named by a path (plain JVM, installDist). */
    const val DEFAULT_LAUNCHER = "svod-engine"

    /**
     * The absolute path of the launcher that is running: the jpackage app-image launcher, else the native
     * binary, else [DEFAULT_LAUNCHER]. Never throws. Symlinks are not resolved explicitly.
     */
    fun resolveLauncher(
        property: (String) -> String? = System::getProperty,
        processCommand: () -> String? = { ProcessHandle.current().info().command().orElse(null) },
    ): String {
        // Absolute, because the command may be reported as it was typed (./svod-engine-macos-arm64).
        fun existingFile(lookup: () -> String?): String? = runCatching {
            lookup()?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it).toAbsolutePath().normalize() }
                ?.takeIf { Files.isRegularFile(it) }
                ?.toString()
        }.getOrNull()

        return existingFile { property("jpackage.app-path") }
            // Only a native binary is its own launcher; on a JVM the process command is `java`.
            ?: existingFile {
                if (property("org.graalvm.nativeimage.imagecode") == "runtime") processCommand() else null
            }
            ?: DEFAULT_LAUNCHER
    }

    /**
     * The Claude Desktop `claude_desktop_config.json` entry: it starts `[launcher] stdio`, which forwards to
     * the running engine; the token goes in `env`, not on the command line. [launcher] is a raw path, not
     * shell-quoted: the JSON serializer does the escaping.
     */
    fun claudeDesktopJson(config: SvodConfig, token: String, launcher: String = DEFAULT_LAUNCHER): String =
        prettyJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                putJsonObject("mcpServers") {
                    putJsonObject(SERVER_NAME) {
                        put("command", launcher)
                        putJsonArray("args") { add("stdio") }
                        putJsonObject("env") {
                            put("SVOD_TOKEN", token)
                            put("SVOD_MCP_URL", mcpUrl(config))
                        }
                    }
                }
            },
        )

    /** One client's ready-to-paste setup: [where] names the config file or command, [lang] the code-fence language. */
    data class ClientSnippet(val client: String, val where: String, val lang: String, val body: String)

    /** The VS Code / GitHub Copilot `mcp.json` entry (`servers`, `type: http`). */
    fun vscodeJson(config: SvodConfig, token: String): String = serverJson("servers", "url", config, token, type = "http")

    /** The Windsurf `mcp_config.json` entry (`serverUrl`). */
    fun windsurfJson(config: SvodConfig, token: String): String = serverJson("mcpServers", "serverUrl", config, token)

    /** The Gemini CLI `settings.json` entry (`httpUrl` = streamable HTTP). */
    fun geminiJson(config: SvodConfig, token: String): String = serverJson("mcpServers", "httpUrl", config, token)

    /** A TOML basic string: `\`, `"` and control characters escaped, so any value stays one valid string. */
    private fun tomlString(s: String): String = buildString {
        append('"')
        for (c in s) {
            when {
                c == '\\' -> append("\\\\")
                c == '"' -> append("\\\"")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' || c == '\u007f' -> append("\\u%04X".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    /** The OpenAI Codex CLI `config.toml` table. */
    fun codexToml(config: SvodConfig, token: String): String =
        "[mcp_servers.$SERVER_NAME]\n" +
            "url = ${tomlString(mcpUrl(config))}\n" +
            "http_headers = { \"Authorization\" = ${tomlString("Bearer $token")} }"

    /** The Claude Code CLI line. */
    fun claudeCodeLine(config: SvodConfig, token: String): String =
        "claude mcp add --transport http $SERVER_NAME ${shellWord(mcpUrl(config))} --header \"Authorization: Bearer $token\""

    /**
     * Every supported client's setup, in the order `init` prints them and the README shows them.
     * [launcher] is the command of the Claude Desktop entry.
     */
    fun clientSnippets(config: SvodConfig, token: String, launcher: String = DEFAULT_LAUNCHER): List<ClientSnippet> = listOf(
        ClientSnippet("Claude Desktop", "add to claude_desktop_config.json", "json", claudeDesktopJson(config, token, launcher)),
        ClientSnippet("Cursor", "add to ~/.cursor/mcp.json", "json", mcpServersJson(config, token)),
        ClientSnippet("Claude Code", "run", "sh", claudeCodeLine(config, token)),
        ClientSnippet("Codex CLI", "add to ~/.codex/config.toml", "toml", codexToml(config, token)),
        ClientSnippet(
            "VS Code / GitHub Copilot",
            "add to .vscode/mcp.json or the user-level MCP config",
            "json",
            vscodeJson(config, token),
        ),
        ClientSnippet("Windsurf", "add to ~/.codeium/windsurf/mcp_config.json", "json", windsurfJson(config, token)),
        ClientSnippet("Gemini CLI", "add to ~/.gemini/settings.json", "json", geminiJson(config, token)),
    )

    /**
     * Everything a new user pastes to connect an agent: client configs, CLI line, the Cursor and
     * VS Code one-click install links ([installLinksText]), system prompt. [launcher] as in [clientSnippets].
     */
    fun clientSetup(config: SvodConfig, token: String, launcher: String = DEFAULT_LAUNCHER): String = buildString {
        for (s in clientSnippets(config, token, launcher)) {
            appendLine("${s.client} — ${s.where}:")
            appendLine()
            appendLine(if (s.lang == "sh") s.body.lines().joinToString("\n") { "  $it" } else s.body)
            appendLine()
        }
        appendLine(INSTALL_LINKS_HEADING)
        appendLine()
        appendLine(installLinksText(config, token))
        appendLine()
        appendLine("System prompt for your agent:")
        appendLine()
        appendLine(SYSTEM_PROMPT)
    }

    /** Characters a shell (sh, cmd, PowerShell) takes literally in an unquoted path or URL. */
    private val SHELL_SAFE = Regex("""[\p{L}\p{N}_./\\:@%+=,~-]+""")

    /** [s] for a shell command line, in double quotes when it holds whitespace or shell metacharacters. */
    private fun shellWord(s: String): String = if (SHELL_SAFE.matches(s)) s else "\"$s\""

    /** Characters a POSIX shell still interprets inside double quotes. */
    private val POSIX_DOUBLE_QUOTE_UNSAFE = charArrayOf('$', '`', '"', '\\', '!')

    private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("windows", ignoreCase = true)

    /**
     * [path] as one word of a command line. Windows keeps backslashes and uses double quotes, also for `,` and
     * `=`: cmd ends an unquoted command name there. A POSIX shell gets single quotes when double quotes would
     * not keep the path literal.
     */
    private fun quotePath(path: String, windows: Boolean): String = when {
        SHELL_SAFE.matches(path) && path.none { if (windows) it == ',' || it == '=' else it == '\\' } -> path
        windows || path.indexOfAny(POSIX_DOUBLE_QUOTE_UNSAFE) < 0 -> "\"$path\""
        else -> "'${path.replace("'", "'\\''")}'"
    }

    /** Absolute path for a shell command line, quoted by [quotePath]. */
    internal fun shellPath(path: Path, windows: Boolean = isWindows()): String =
        quotePath(path.toAbsolutePath().toString(), windows)

    /** Where the web viewer of a local engine answers. */
    fun viewerUrl(config: SvodConfig): String = "http://${config.host}:${config.appApiPort}/"

    /**
     * The short "Next steps" block `init` prints after the client snippets. Plain text; never contacts an engine.
     * Commands that need the engine stopped (doctor, lint) come before the start step, as in docs/solo-local-quickstart.md.
     * Every command runs [launcher], quoted for the shell of the platform ([windows]).
     */
    fun nextSteps(
        configPath: Path,
        demo: Boolean,
        config: SvodConfig = SvodConfig(),
        launcher: String = DEFAULT_LAUNCHER,
        windows: Boolean = isWindows(),
    ): String {
        val p = shellPath(configPath, windows)
        val run = quotePath(launcher, windows)
        // cmd and older PowerShell versions pass `~` on as it is, and init would create a folder with that name.
        val demoDir = if (windows) shellPath(Path.of(System.getProperty("user.home")).resolve("svod-demo"), windows) else "~/svod-demo"
        return buildString {
            appendLine("Next steps:")
            if (windows && run != launcher) appendLine("  (in PowerShell, put `& ` in front of the quoted launcher path)")
            if (windows && (run + p + demoDir).any { it == '$' || it == '`' }) {
                appendLine("  (in PowerShell, use single quotes instead of double quotes: a path here holds a dollar sign or a backtick)")
            }
            appendLine("  1. check the setup: $run doctor $p  (read-only; exits 1 on a failure; fixes in docs/troubleshooting.md)")
            if (demo) appendLine("     try the demo first: $run lint $p  (runs with the engine stopped)")
            appendLine("  2. start the engine: $run $p")
            appendLine("     then the web viewer is at ${viewerUrl(config)}")
            appendLine("  3. paste ONE client entry from above into your agent (all clients: docs/connect-clients.md)")
            if (demo) {
                appendLine("  then open ${viewerUrl(config)} and approve the waiting demo note in Memory review")
            } else {
                appendLine("  try sample notes in a separate folder: $run init $demoDir --demo")
            }
        }
    }

    /** Word for word the README's "Ready-to-paste system prompt". */
    val SYSTEM_PROMPT: String = """
        You have a persistent, git-backed memory called Svod, reached through its MCP tools. It is your
        durable long-term memory across sessions — auditable Markdown notes, not a black box.

        Recall first, then answer:
        - Before answering anything that might rely on earlier knowledge, call `context_pack` with a short
          query and a token budget (e.g. 1500) to pull the relevant notes assembled into one cited block.
          Use `search` (mode=hybrid) when you want raw hits to inspect, or filter-only (tags/pathPrefix) to
          browse. Use `link` / `graph_query` to follow connections between notes.

        Write durable facts as you learn them:
        - Use `write` to save a note as Markdown. Put it under a clear path (e.g. `projects/<x>/decisions.md`).
          Add YAML frontmatter `tags: [..]` for retrieval, and link related notes with `[[wikilinks]]`.
        - To UPDATE an existing note safely, first `read` it to get its `revision`, then `write` with
          `expectedRevision` set to that value. If you get a `conflict`, someone changed it meanwhile — re-read,
          merge, and retry. Never blindly overwrite.
        - Draft uncertain material under `messy/` and `promote` it into `vault/` once confirmed.
        - Deletes are soft (recoverable); use `delete` rather than overwriting with empty content.

        Principles:
        - Prefer small, well-titled, linked notes over one giant note. One fact per note where it helps recall.
        - Everything you write is attributed to you and versioned — write as if a human will read the diff.
        - If a tool returns `rate_limited` or `denied`, stop and report it; do not retry in a loop.
    """.trimIndent()
}
