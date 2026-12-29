package dev.svod.engine.mcp

import dev.svod.engine.core.takeWhole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.IOException
import java.io.PrintStream
import java.io.Writer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/**
 * `svod-engine stdio`: bridges newline-delimited JSON-RPC on [input]/[out] to a running engine's
 * streamable-HTTP `/mcp` endpoint, for MCP clients that only start local commands (Claude Desktop).
 *
 * Each request is POSTed with the bearer [token] and the `Mcp-Session-Id` the engine handed out; the
 * JSON answer is written back as one line. When the engine has forgotten the session (404, e.g. after
 * a restart) the bridge re-initializes once with the client's own `initialize` params and retries.
 * A timeout, an unreachable engine or an HTTP error without a JSON body becomes a JSON-RPC error for
 * that id, so the client never hangs. Notifications are POSTed and get no answer. Requests are handled
 * one at a time.
 *
 * Diagnostics go only to [err]: logging through SLF4J could reach stdout (logback's console appender)
 * and break the JSON-RPC stream.
 */
class StdioBridge(
    private val url: String,
    private val token: String,
    private val input: BufferedReader,
    private val out: Writer,
    private val err: PrintStream,
    private val timeout: Duration = Duration.ofSeconds(60),
) {
    /** The engine's session id for this client, once known. */
    internal var sessionId: String? = null

    /** The client's `initialize` params, replayed when the session has to be opened again. */
    private var initParams: JsonElement? = null

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(timeout)
        .build()

    private class Reply(val status: Int, val json: JsonElement?)

    /** Reads lines until EOF, answering every request on [out]. */
    fun run() {
        log("ready → $url (timeout ${timeout.toMillis()}ms)")
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) continue
            val msg = runCatching { Json.parseToJsonElement(line.trim()) as? JsonObject }.getOrNull()
            if (msg == null) {
                log("unparseable input dropped: ${line.takeWhole(120)}")
                continue
            }
            if ("method" !in msg) continue // a response to a server request; the engine sends none
            if ("id" in msg) handleRequest(msg) else handleNotification(msg)
        }
    }

    private fun handleRequest(msg: JsonObject) = send(answer(msg))

    /** The reply to one request: the engine's answer, or a JSON-RPC error saying why there is none. */
    internal fun answer(msg: JsonObject): JsonElement {
        val id = msg["id"] ?: JsonNull
        val method = msg["method"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
        if (method == "initialize") {
            initParams = msg["params"]
            // A new handshake opens a new session: sent with the old id it would be refused or
            // answered as "already initialized".
            sessionId = null
        }
        val answer: JsonElement = try {
            val sentSession = sessionId
            var r = post(msg)
            // Only a request that carried a session id can have lost it; a 404 without one means
            // the URL is wrong, and re-initializing would only hide that.
            if (r.status == 404 && sentSession != null) {
                log("404 for $method — session lost, re-initializing")
                reinitialize()
                r = post(msg)
            }
            val json = r.json
            when {
                // Forward only an answer the client can match to its request; an error body
                // without an id (e.g. a transport-level 400) would leave the client waiting.
                json is JsonObject && (json["id"] ?: JsonNull) != JsonNull -> json
                json != null || r.status >= 400 ->
                    rpcError(id, "HTTP ${r.status} from engine" + (engineMessage(json)?.let { ": $it" } ?: ""))
                else -> rpcError(id, "empty response (HTTP ${r.status})")
            }
        } catch (e: HttpTimeoutException) {
            log("$method id=$id failed: timed out")
            rpcError(id, "timed out after ${timeout.toMillis()}ms")
        } catch (e: IOException) {
            val why = e.message ?: e.javaClass.simpleName
            log("$method id=$id failed: $why")
            rpcError(id, why)
        } catch (e: IllegalArgumentException) {
            // A request the HTTP client refuses to build (bad URL or header value) must still get an answer.
            val why = e.message ?: e.javaClass.simpleName
            log("$method id=$id failed: $why")
            rpcError(id, why)
        }
        return answer
    }

    /** The `error.message` of a JSON-RPC error body, if [json] is one. */
    private fun engineMessage(json: JsonElement?): String? =
        (((json as? JsonObject)?.get("error") as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull

    internal fun handleNotification(msg: JsonObject) {
        try {
            post(msg)
        } catch (e: IOException) {
            log("notification dropped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Opens a new session with the stored (or default) initialize params. */
    private fun reinitialize() {
        sessionId = null
        val params = initParams ?: buildJsonObject {
            put("protocolVersion", McpProtocol.V2025_11_25)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", "svod-bridge")
                put("version", "1.0")
            }
        }
        val init = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "bridge-reinit")
            put("method", "initialize")
            put("params", params)
        }
        val r = post(init)
        if (r.status != 200 || sessionId == null) throw IOException("re-initialize failed: HTTP ${r.status}")
        runCatching {
            post(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") })
        }
        log("session re-initialized")
    }

    /** POSTs one JSON-RPC message; keeps any session id the engine hands back. */
    private fun post(msg: JsonObject): Reply {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.ofString(msg.toString()))
        sessionId?.let { builder.header("Mcp-Session-Id", it) }
        val res = try {
            http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        res.headers().firstValue("mcp-session-id").ifPresent { sessionId = it }
        val text = res.body().orEmpty()
        if (text.isBlank()) return Reply(res.statusCode(), null)
        // The engine answers with plain JSON; tolerate an SSE-framed body.
        val data = text.lineSequence().firstOrNull { it.startsWith("data: ") }?.removePrefix("data: ") ?: text
        val json = runCatching { Json.parseToJsonElement(data) }.getOrNull()
        return Reply(res.statusCode(), json)
    }

    private fun rpcError(id: JsonElement, message: String): JsonObject = jsonRpcError(id, -32001, "svod-bridge: $message")

    private fun send(obj: JsonElement) {
        out.write(obj.toString())
        out.write("\n")
        out.flush()
    }

    private fun log(msg: String) = err.println("[svod-bridge] $msg")
}
