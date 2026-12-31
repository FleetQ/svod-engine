package dev.svod.engine.lifecycle

import dev.svod.engine.core.takeWhole
import dev.svod.engine.lifecycle.Doctor.Check
import dev.svod.engine.lifecycle.Doctor.Status
import dev.svod.engine.mcp.GrantResolver
import dev.svod.engine.mcp.GrantRole
import dev.svod.engine.mcp.McpProtocol
import dev.svod.engine.mcp.SvodMcpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

/**
 * `svod-engine doctor <config.json> --connect [--agent ID]`: logs in to the running engine's MCP endpoint with one
 * agent's token and reports what that agent gets, as [Doctor] checks named `connect`. It calls only `initialize`,
 * `tools/list` and `graph_status`, so it changes no note or config. The audit log grows only when the agent is over
 * its rate limit: the engine then records `rate_limited` for the refused `graph_status`, and for the note listing it
 * does itself at `initialize` (tool `read`), as for any client. The token never appears in a check:
 * exception texts and response bodies are not printed, because either may quote a header value.
 */
object DoctorConnect {

    private const val NAME = "connect"
    private const val MAX_NAME = 64
    private const val MAX_TOOLS = 100
    private val WILDCARD_HOSTS = setOf("", "0.0.0.0", "::", "[::]", "0:0:0:0:0:0:0:0", "*")
    private val WRITER_TOOLS = GrantResolver.REQUIRED.filterValues { it.covers(GrantRole.WRITER) }.keys

    /** A failure that ends the run; its check is already worded. */
    private class Stop(val check: Check) : Exception()

    private fun fail(message: String, fix: String) = Check(Status.FAIL, NAME, message, fix)
    private fun ok(message: String) = Check(Status.OK, NAME, message)

    /** [sslContext] exists only so tests can trust their certificate; the CLI never sets it. */
    fun run(
        config: SvodConfig,
        agentId: String?,
        env: Doctor.Env = Doctor.Env(),
        sslContext: SSLContext? = null,
        timeout: Duration = Duration.ofSeconds(10),
    ): List<Check> {
        val checks = mutableListOf<Check>()
        try {
            val agent = agent(config, agentId)
            val token = token(agent, env)
            val url = url(config, env)
            Session(url, token, agent, env, sslContext, timeout).use { report(config, agent, url, it, checks) }
        } catch (e: Stop) {
            checks += e.check
        }
        return checks
    }

    private fun agent(config: SvodConfig, agentId: String?): SvodConfig.AgentSettings {
        val ids = config.agents.joinToString { it.agentId }
        if (config.agents.isEmpty()) throw Stop(fail("no agents configured, so there is no token to log in with", "add one to agents[] in the config"))
        if (agentId == null) {
            return config.agents.singleOrNull()
                ?: throw Stop(fail("several agents are configured: $ids", "name one with --agent ID"))
        }
        return config.agents.firstOrNull { it.agentId == agentId }
            ?: throw Stop(fail("no agent '${clean(agentId)}' in the config; configured: $ids", "name one of them with --agent ID"))
    }

    // Only this agent's token is resolved: another agent's broken ref must not matter here.
    private fun token(agent: SvodConfig.AgentSettings, env: Doctor.Env): String {
        val ref = agent.token
        if (SvodConfig.SECRET_REF_PREFIXES.none { ref.startsWith(it) }) return ref
        return runCatching { env.resolveSecret(ref) }.getOrElse {
            throw Stop(fail("agent '${agent.agentId}' token '$ref' does not resolve", "set it for this shell as it is set for the engine, or fix the ref"))
        }
    }

    private fun url(config: SvodConfig, env: Doctor.Env): URI {
        var effective = config
        if (config.publicMcpUrl.isNullOrBlank()) {
            if (config.host in WILDCARD_HOSTS) effective = effective.copy(host = if (config.mcpTls != null) "localhost" else "127.0.0.1")
            if (config.mcpPort == 0) {
                val port = Doctor.runningEngine(env)?.mcpPort
                    ?: throw Stop(fail("mcpPort is 0 and the running engine's port is unknown", "start the engine, or set a fixed mcpPort in the config"))
                effective = effective.copy(mcpPort = port)
            }
        }
        val uri = runCatching { URI(ConfigInit.mcpUrl(effective)) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || scheme !in setOf("http", "https") || uri.host.isNullOrEmpty() || uri.rawUserInfo != null) {
            throw Stop(fail("the MCP address from the config is not an http(s) URL with a host and no user info", "fix publicMcpUrl or host in the config"))
        }
        // URI accepts any port number; the HTTP client throws on one that is not a port.
        if (uri.port > 65535) throw Stop(fail("port ${uri.port} in the MCP address is out of range", "fix publicMcpUrl or mcpPort in the config"))
        if (scheme == "http" && uri.host.lowercase().removeSurrounding("[", "]") !in SvodConfig.LOOPBACK) {
            throw Stop(fail("${shown(uri)} is plain http to another host; the token was not sent", "set publicMcpUrl to an https address, or set mcpTls"))
        }
        return uri
    }

    private fun report(
        config: SvodConfig,
        agent: SvodConfig.AgentSettings,
        url: URI,
        session: Session,
        checks: MutableList<Check>,
    ) {
        val init = session.request(
            "initialize",
            buildJsonObject {
                put("protocolVersion", McpProtocol.V2025_11_25)
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "svod-doctor")
                    put("version", SvodNode.ENGINE_VERSION)
                }
            },
        )
        session.notify("notifications/initialized")
        checks += ok("logged in as '${agent.agentId}' at ${shown(url)}")

        val tools = (session.request("tools/list", JsonObject(emptyMap()))["tools"] as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull }
            ?: throw Stop(wrongUrl(shown(url)))
        checks += ok("${tools.size} tools offered: ${tools.take(MAX_TOOLS).joinToString { clean(it) }}")

        val configured = config.resolvedVaults().map { it.id }.toSet()
        val vaults = agent.vaults.ifEmpty { listOf(config.defaultVaultId()) }.filter { it in configured }
        val writerOffered = tools.any { it in WRITER_TOOLS }
        // The engine reads the config at start, so an edited role or tools list is not in force until a restart.
        val stale = writerOffered != Doctor.offersWriterTools(config, agent)
        for (vault in vaults) {
            val access = when {
                !writerOffered -> "read-only"
                stale -> "write access unknown"
                Doctor.canWrite(config, agent, vault) ->
                    "read and write" + (agent.writePaths?.let { " (writes limited to ${it.joinToString()})" } ?: "")
                else -> "read-only"
            }
            checks += vault(agent, vault, access, "graph_status" in tools, session)
        }

        if (stale) {
            checks += Check(
                Status.WARN, NAME,
                if (writerOffered) "the running engine offers writer tools, but the config makes this agent read-only"
                else "the config gives this agent writer tools, but the running engine offers none",
                "restart the engine so that it uses this config, or check that this is the config it was started with",
            )
        }
        if (!writerOffered) {
            checks += ok("no writer tools are offered: this agent is read-only")
        } else if (!stale && vaults.none { Doctor.canWrite(config, agent, it) }) {
            // Vault grants never hide a tool, so `remember` may be offered and still be denied everywhere.
            checks += ok("writer tools are offered, but the config lets this agent write no vault: it is read-only")
        } else if ("remember" in tools) {
            checks += ok(review(config, agent, (init["instructions"] as? JsonPrimitive)?.contentOrNull))
        }
    }

    private fun vault(
        agent: SvodConfig.AgentSettings,
        vault: String,
        access: String,
        canCheck: Boolean,
        session: Session,
    ): Check {
        if (!canCheck) return ok("vault '$vault': granted in the config but not checked (graph_status is not in this agent's tools)")
        val result = session.request(
            "tools/call",
            buildJsonObject {
                put("name", "graph_status")
                putJsonObject("arguments") { put("vault", vault) }
            },
        )
        val text = (((result["content"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
        val body = text?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        return when (val status = (body?.get("status") as? JsonPrimitive)?.contentOrNull) {
            "ok" -> ok("vault '$vault': reached, $access")
            "rate_limited" -> Check(Status.WARN, NAME, "vault '$vault': not checked, the agent is rate limited", "run it again in a moment")
            else -> fail(
                "vault '$vault': the engine answered ${clean(status ?: "with an error")}",
                "check that the running engine has this vault and grants it to '${agent.agentId}'; restart it after config changes",
            )
        }
    }

    // The engine says at login which way `remember` works; the config is only a fallback for another version.
    private fun review(config: SvodConfig, agent: SvodConfig.AgentSettings, instructions: String?): String {
        val fromEngine = when (instructions) {
            SvodMcpServer.instructions(true) -> true
            SvodMcpServer.instructions(false) -> false
            else -> null
        }
        val waits = fromEngine ?: agent.requireReview ?: config.memory.requireReview
        val text = if (waits) "remembered facts, policies and procedures wait for a person; direct `write` and `edit` do not"
        else "remembered facts, policies and procedures are stored active"
        return if (fromEngine != null) text else "$text (from the config; the running engine's answer was not recognised)"
    }

    /** [url] for a report that people paste elsewhere: a proxy key may stand in the query. */
    private fun shown(url: URI): String = url.toString().substringBefore('#').substringBefore('?')

    private fun wrongUrl(url: String) = fail("$url is not the engine's MCP endpoint", "point publicMcpUrl, or host and mcpPort, at the engine's /mcp")

    /** A server-supplied name on one line, without control or format characters, and not overlong. */
    private fun clean(s: String): String = buildString {
        for (c in s.takeWhole(MAX_NAME)) {
            val hidden = c.isISOControl() || c.category in setOf(
                CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR,
            )
            if (hidden) append("\\u%04x".format(c.code)) else append(c)
        }
    }

    /** One 2025-11-25 MCP session, as clients open it; [close] ends it on the engine. */
    private class Session(
        private val address: URI,
        private val token: String,
        private val agent: SvodConfig.AgentSettings,
        private val env: Doctor.Env,
        sslContext: SSLContext?,
        private val timeout: Duration,
    ) : AutoCloseable {
        private val http: HttpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .apply { sslContext?.let { sslContext(it) } }
            .build()
        private val url = shown(address) // for messages only
        private var sessionId: String? = null
        private var nextId = 0

        /** The `result` object of the answer to [method]. */
        fun request(method: String, params: JsonObject): JsonObject {
            val response = post(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", ++nextId)
                    put("method", method)
                    put("params", params)
                },
            )
            val body = response.body().orEmpty()
            val data = body.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim() ?: body
            val json = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull()
            if ((json?.get("jsonrpc") as? JsonPrimitive)?.contentOrNull != "2.0") throw Stop(wrongUrl(url))
            return json["result"] as? JsonObject
                ?: throw Stop(fail("the engine at $url answered $method with an error", "see the engine log"))
        }

        fun notify(method: String) {
            post(buildJsonObject { put("jsonrpc", "2.0"); put("method", method) })
        }

        private fun builder(): HttpRequest.Builder {
            val builder = HttpRequest.newBuilder(address)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
            try {
                builder.header("Authorization", "Bearer $token")
            } catch (_: IllegalArgumentException) {
                // The JDK's message quotes the value.
                throw Stop(fail("agent '${agent.agentId}' token holds characters an HTTP header cannot carry", "remove line breaks and control characters from the token"))
            }
            sessionId?.let { builder.header("Mcp-Session-Id", it) }
            return builder
        }

        /**
         * The request's own timeout stops at the response headers, so a body that never ends is cut off here. Twice
         * [timeout], so that a failed connect or a missing answer is still reported as what it is.
         */
        private fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
            val future = http.sendAsync(request, handler)
            try {
                return future.get(timeout.multipliedBy(2).toMillis(), TimeUnit.MILLISECONDS)
            } finally {
                future.cancel(true) // no effect once it is done
            }
        }

        private fun post(message: JsonObject): HttpResponse<String> {
            val request = builder().POST(HttpRequest.BodyPublishers.ofString(message.toString())).build()
            val response = try {
                send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: ExecutionException) {
                throw Stop(failure(e.cause ?: e))
            } catch (_: TimeoutException) {
                throw Stop(noAnswer())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw Stop(fail("interrupted while waiting for $url", "run it again"))
            }
            response.headers().firstValue("mcp-session-id").ifPresent { sessionId = it }
            val status = response.statusCode()
            if (status in 200..299) return response
            throw Stop(
                when {
                    status == 401 -> unauthorized()
                    status == 404 || status in 300..399 -> wrongUrl(url)
                    else -> fail("$url answered HTTP $status", "see the engine log, or the log of the proxy in front of it")
                },
            )
        }

        private fun unauthorized(): Check {
            val expired = agent.expiresAt?.let { SvodConfig.parseExpiresAt(it) }?.takeIf { !it.isAfter(env.now) }
            if (expired != null) {
                return fail("401 at $url: the token of '${agent.agentId}' expired at $expired", "rotate the token and set a new expiresAt")
            }
            return fail(
                "401 at $url: the token of '${agent.agentId}' was not accepted",
                "the running engine may have been started with another token or config: restart it, or compare the two",
            )
        }

        private fun noAnswer() =
            fail("no complete answer from $url in time", "check the engine log and anything between this machine and the engine")

        private fun failure(e: Throwable): Check {
            val causes = generateSequence<Throwable>(e) { it.cause }.take(20).toList()
            return when {
                causes.any { it is SSLException } -> fail(
                    "TLS failure at $url (Java's trust store is used, so a client with its own CA setup may still connect)",
                    "trust the certificate with JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=<file> (read by a Java runtime, " +
                        "not by the native binary), or set publicMcpUrl to the name in the certificate",
                )
                causes.any { it is UnresolvedAddressException || it is UnknownHostException } ->
                    fail("cannot connect: host '${address.host}' does not resolve", "fix publicMcpUrl or host in the config, or this machine's DNS")
                causes.any { it is ConnectException || it is HttpConnectTimeoutException } ->
                    fail("cannot connect to $url: the engine is not running there", "start it: svod-engine <config.json>")
                causes.any { it is HttpTimeoutException } -> noAnswer()
                else -> fail("the request to $url failed (${e.javaClass.simpleName})", "check that the address uses the right scheme (http or https) and port")
            }
        }

        override fun close() {
            if (sessionId == null) return
            // Best effort: the engine also drops an idle session by itself.
            runCatching { send(builder().DELETE().build(), HttpResponse.BodyHandlers.discarding()) }
        }
    }
}
