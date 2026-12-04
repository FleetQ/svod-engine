package dev.svod.engine.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
 * `svod-engine stdio`: bridges newline-delimited JSON-RPC on [input]/[out] to the engine's
 * streamable-HTTP MCP endpoint at [url], for clients that only start local commands (Claude Desktop).
 *
 * Every request is POSTed with `Authorization: Bearer <token>` and the session id once known, and
 * always gets exactly one answer line: the engine's JSON-RPC response, or a `-32001` error when the
 * engine is unreachable, times out after [timeout] or answers without a JSON-RPC response. A 404 means
 * the session is gone (engine restarted, idle eviction): the bridge re-initializes with the client's
 * own `initialize` params and retries once. Notifications are forwarded and never answered.
 *
 * Diagnostics go only to [err]: [out] is the protocol stream, so nothing else may be written to it
 * (which is also why this class does not log through SLF4J, whose console appender writes to stdout).
 * Requests are handled one at a time.
 */
class StdioBridge(
    private val url: String,
    private val token: String,
    private val input: BufferedReader,
    private val out: Writer,
    private val err: PrintStream,
    private val timeout: Duration = Duration.ofSeconds(60),
) {
    /** The `Mcp-Session-Id` the engine handed out, or null before initialize / after a lost session. */
    internal var sessionId: String? = null

    private var initParams: JsonElement? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(timeout)
        .build()

    private class Reply(val status: Int, val body: JsonObject?)

    /** Reads lines until EOF, answering each request on [out]. */
    fun run() {
        log("ready → $url (timeout ${timeout.toMillis()}ms)")
        while (true) {
            val line = input.readLine() ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val msg = try {
                json.parseToJsonElement(trimmed) as? JsonObject ?: throw IllegalArgumentException("not a JSON object")
            } catch (_: Exception) {
                log("unparseable input dropped: ${trimmed.take(120)}")
                continue
            }
            val method = (msg["method"] as? JsonPrimitive)?.contentOrNull
            when {
                method != null && "id" in msg -> handleRequest(msg, method, msg["id"]!!)
                method != null -> handleNotification(msg, method)
                // A response from the client would answer a server request; the engine sends none.
            }
        }
    }

    private fun handleRequest(msg: JsonObject, method: String, id: JsonElement) {
        if (method == "initialize") {
            // A new handshake opens a new session; sending the old id would get 404 and a replayed initialize.
            initParams = msg["params"]
            sessionId = null
        }
        val answer: JsonElement = try {
            val sentSession = sessionId != null
            var r = post(msg)
            // Only a request that carried a session id can have lost it; a 404 without one is a wrong URL.
            if (r.status == 404 && sentSession) {
                log("404 for $method — session lost, re-initializing")
                reinitialize()
                r = post(msg)
            }
            val body = r.body
            when {
                // Only a JSON-RPC response answers the client; it carries the client's id even when the
                // engine could not echo one (a parse error answers with id null), or the client would wait forever.
                body != null && "method" !in body && ("result" in body || "error" in body) ->
                    if (body["id"] == id) body else JsonObject(body + ("id" to id))
                r.status >= 400 -> rpcError(id, "HTTP ${r.status} from engine")
                body != null -> rpcError(id, "no JSON-RPC response from engine (HTTP ${r.status})")
                else -> rpcError(id, "empty response (HTTP ${r.status})")
            }
        } catch (_: HttpTimeoutException) {
            log("$method id=$id failed: timed out after ${timeout.toMillis()}ms")
            rpcError(id, "timed out after ${timeout.toMillis()}ms")
        } catch (e: IOException) {
            val why = e.message ?: e::class.simpleName ?: "I/O error"
            log("$method id=$id failed: $why")
            rpcError(id, why)
        } catch (e: IllegalArgumentException) { // e.g. a token with characters not allowed in a header
            log("$method id=$id failed: ${e.message}")
            rpcError(id, e.message ?: "failed")
        }
        out.write(answer.toString())
        out.write("\n")
        out.flush()
    }

    private fun handleNotification(msg: JsonObject, method: String) {
        try {
            val r = post(msg)
            if (r.status >= 400) log("notification $method dropped: HTTP ${r.status} from engine")
        } catch (e: IOException) {
            log("notification $method dropped: ${e.message}")
        } catch (e: IllegalArgumentException) {
            log("notification $method dropped: ${e.message}")
        }
    }

    /** Drops the lost session, replays initialize (client params or defaults) and `notifications/initialized`. */
    private fun reinitialize() {
        sessionId = null
        val params = initParams ?: buildJsonObject {
            put("protocolVersion", "2025-06-18")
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
        log("session re-initialized: $sessionId")
    }

    /** POSTs one JSON-RPC message; the body is parsed as JSON (or the first SSE `data:` line), null if neither. */
    private fun post(msg: JsonObject): Reply {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer $token")
            .apply { sessionId?.let { header("Mcp-Session-Id", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(msg.toString()))
            .build()
        val res = try {
            http.send(req, HttpResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        res.headers().firstValue("mcp-session-id").ifPresent { sid ->
            if (sid != sessionId) log("session: $sid")
            sessionId = sid
        }
        val text = res.body().orEmpty()
        if (text.isBlank()) return Reply(res.statusCode(), null)
        // An SSE stream may carry notifications before the response: answer with the event that has an
        // id and no method. `data:` may or may not be followed by a space.
        val events = text.lineSequence().filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").removePrefix(" ") }.toList().ifEmpty { listOf(text) }
        val parsed = events.mapNotNull { runCatching { json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        val body = parsed.firstOrNull { "id" in it && "method" !in it } ?: parsed.firstOrNull()
        return Reply(res.statusCode(), body)
    }

    private fun rpcError(id: JsonElement, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", -32001)
            put("message", "svod-bridge: $message")
        }
    }

    private fun log(msg: String) = err.println("[svod-bridge] $msg")
}
