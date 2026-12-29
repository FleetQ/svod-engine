package dev.svod.engine.mcp

import dev.svod.engine.core.takeWhole
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.memory.TraceTranscripts
import dev.svod.engine.security.SecretScanner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.io.StringReader
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

/**
 * `svod-engine hook session-start|session-end`: the two Claude Code hooks, speaking MCP to a running engine
 * through [StdioBridge]. [sessionStart] prints the vault's active rules on [out] (Claude Code adds it to the
 * context); [sessionEnd] sends the newest part of the finished session to `extract_memories`, whose results
 * wait as provisional in the review queue. Neither throws: a failure is one line on [err].
 */
internal class ClaudeCodeHook(
    private val url: String,
    private val token: String,
    private val input: InputStream,
    private val out: PrintStream,
    private val err: PrintStream,
    /** Per request; null ⇒ 5 s for session-start and 180 s for session-end (the model may take 120 s). */
    private val timeout: Duration? = null,
    private val limits: Limits = Limits(),
) {
    data class Limits(
        val maxRuleBookChars: Int = 6_000,
        /** The engine's `memory.extractionMaxTranscriptChars`; its raw export limit is 10 times this. */
        val maxTranscriptChars: Int = 20_000,
        val maxInputBytes: Int = 1 shl 20,
    )

    /** A failure whose message is safe to print. */
    private class Failed(message: String) : RuntimeException(message)

    private class Rule(val type: String, val path: String, val body: String)

    fun sessionStart() = guarded("session-start") {
        val call = connect(timeout ?: Duration.ofSeconds(5))
        val rules = ArrayList<Rule>()
        var omitted = 0
        var atLeast = false
        for (type in RULE_TYPES) {
            val data = call("context_pack", buildJsonObject {
                put("type", type)
                put("enumerate", true)
                put("indexRest", true)
                put("tokenBudget", 1500)
            })
            for (block in (data["blocks"] as? JsonArray).orEmpty()) {
                val o = block as? JsonObject ?: continue
                val body = MarkdownChunker.parse(o.string("content").orEmpty()).body.trim()
                rules += Rule(type, o.string("path").orEmpty(), body)
            }
            omitted += (data["index"] as? JsonArray)?.size ?: 0
            omitted += data.string("indexOmitted")?.toIntOrNull() ?: 0
            if (data.string("indexCapped") == "true") atLeast = true
        }
        val text = ruleBook(rules, omitted, atLeast)
        out.print(text)
        out.flush()
    }

    /** The rules that fit in [Limits.maxRuleBookChars], with a notice about the ones cut or left out. */
    private fun ruleBook(rules: List<Rule>, notPacked: Int, atLeast: Boolean): String {
        if (rules.isEmpty() && notPacked == 0) return ""
        val text = StringBuilder("# Svod: active policies, preferences and procedures from the vault\n")
        val room = limits.maxRuleBookChars - NOTICE_ROOM
        var omitted = notPacked
        var cut = 0
        for (rule in rules) {
            val entry = "\n## ${rule.type}: ${rule.path}\n${rule.body}\n"
            val free = room - text.length
            when {
                entry.length <= free -> text.append(entry)
                // Only a rule that could never fit is cut; a shorter one is left out whole.
                entry.length > room / 2 && free > MIN_CUT_CHARS -> {
                    text.append(entry.takeWhole(free - CUT_MARK.length)).append(CUT_MARK)
                    cut++
                }
                else -> omitted++
            }
        }
        if (cut > 0 || omitted > 0) {
            val more = (if (atLeast) "at least " else "") + omitted
            text.append("\nNot all rules are shown: $cut cut, $more left out. Call context_pack with enumerate=true ")
                .append("and type=policy, preference or procedure to read them.\n")
        }
        return text.toString()
    }

    fun sessionEnd() = guarded("session-end") {
        val session = readSession(transcriptPath())
        if (session.jsonl.isEmpty()) throw Failed("no user or assistant text in the session; nothing to send")
        val transcript = TraceTranscripts.toTranscript(FORMAT, session.jsonl).getOrElse { throw Failed("cannot read the session") }
        // Here, before any request: the engine's own secretScanning is opt-in.
        val secrets = SecretScanner(enabled = true).scan(transcript).map { it.rule }.distinct()
        if (secrets.isNotEmpty()) {
            throw Failed("not sent: the session holds what looks like a secret (${secrets.joinToString(", ")})")
        }
        if (session.leftOut) log("session-end", "older turns or oversized messages were left out (limit ${limits.maxTranscriptChars} characters)")
        val call = connect(timeout ?: Duration.ofSeconds(180))
        val data = call("extract_memories", buildJsonObject {
            put("transcript", session.jsonl)
            put("format", FORMAT)
        })
        val statuses = (data["memories"] as? JsonArray).orEmpty()
            .groupingBy { (it as? JsonObject)?.string("status") ?: "unknown" }.eachCount()
        val counts = statuses.entries.joinToString(", ") { "${it.value} ${it.key}" }
        log(
            "session-end",
            "sent ${transcript.length} characters; ${data.string("extracted") ?: "0"} candidate memories" +
                (if (counts.isEmpty()) "" else " ($counts)"),
        )
    }

    private fun transcriptPath(): Path {
        val bytes = input.readNBytes(limits.maxInputBytes + 1)
        if (bytes.size > limits.maxInputBytes) throw Failed("hook input is larger than ${limits.maxInputBytes} bytes")
        // The parser's message would quote the input.
        val hook = runCatching { Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull()
            ?: throw Failed("hook input is not a JSON object")
        val raw = hook.string("transcript_path") ?: throw Failed("hook input has no transcript_path")
        val path = runCatching { Paths.get(raw) }.getOrNull()
        if (path == null || !Files.isRegularFile(path)) throw Failed("transcript_path is not a file")
        return path
    }

    private class Session(val jsonl: String, val leftOut: Boolean)

    /** The minimal records of one message; streamed chunks of an assistant message share its id. */
    private class Message(val id: String?) {
        val records = StringBuilder()
        var oversized = false
        var chars = 0
    }

    /**
     * The newest whole messages of the session file that fit the engine's limits, as minimal JSONL: type,
     * flags, message id, role and text only, so tool input and output never leave this process. The file is
     * streamed and only what may still be sent is held.
     */
    private fun readSession(path: Path): Session {
        val maxRaw = limits.maxTranscriptChars.toLong() * 10
        val kept = ArrayDeque<Message>()
        var chars = 0L
        var raw = 0L
        var leftOut = false
        var current: Message? = null

        fun finish() {
            val message = current ?: return
            current = null
            if (!message.oversized) {
                message.chars = TraceTranscripts.toTranscript(FORMAT, message.records.toString()).getOrNull()?.length ?: return
            }
            if (message.oversized || message.chars > limits.maxTranscriptChars || message.records.length > maxRaw) {
                leftOut = true
                return
            }
            kept.addLast(message)
            // Plus one for the line break that will join a message to the next.
            chars += message.chars + 1
            raw += message.records.length + 1
            while (chars - 1 > limits.maxTranscriptChars || raw - 1 > maxRaw) {
                val oldest = kept.removeFirst()
                chars -= oldest.chars + 1
                raw -= oldest.records.length + 1
                leftOut = true
            }
        }

        Files.newInputStream(path).bufferedReader().useLines { lines ->
            for (line in lines) {
                val record = minimal(line) ?: continue
                val text = record.toString()
                // A record the engine would drop (flagged, local command output) is not sent at all.
                if (TraceTranscripts.toTranscript(FORMAT, text).isFailure) continue
                val id = (record["message"] as JsonObject).string("id")
                    ?.takeIf { (record["message"] as JsonObject).string("role")?.trim()?.lowercase() == "assistant" }
                if (id == null || current?.id != id) {
                    finish()
                    current = Message(id)
                }
                val message = current!!
                if (message.oversized) continue
                if (message.records.length + text.length > maxRaw) {
                    message.oversized = true
                    message.records.setLength(0)
                } else {
                    if (message.records.isNotEmpty()) message.records.append('\n')
                    message.records.append(text)
                }
            }
        }
        finish()
        return Session(kept.joinToString("\n") { it.records }, leftOut)
    }

    /** [line] reduced to what the engine's `claude-code` reader needs; null for any other or unreadable line. */
    private fun minimal(line: String): JsonObject? {
        val record = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        val type = record.string("type")?.takeIf { it == "user" || it == "assistant" } ?: return null
        val message = record["message"] as? JsonObject ?: return null
        val texts = when (val content = message["content"]) {
            is JsonPrimitive -> listOfNotNull(content.takeIf { it.isString }?.content)
            is JsonArray -> content.mapNotNull { part ->
                when {
                    part is JsonPrimitive && part.isString -> part.content
                    part is JsonObject && part.string("type").let { it == null || it in TEXT_PARTS } -> part.string("text")
                    else -> null
                }
            }
            else -> emptyList()
        }.filter { it.isNotBlank() }
        if (texts.isEmpty()) return null
        return buildJsonObject {
            put("type", type)
            SKIP_FLAGS.forEach { flag -> record[flag]?.let { if ((it as? JsonPrimitive)?.content == "true") put(flag, true) } }
            putJsonObject("message") {
                message.string("id")?.let { put("id", it) }
                put("role", message.string("role") ?: type)
                putJsonArray("content") { texts.forEach { addJsonObject { put("type", "text"); put("text", it) } } }
            }
        }
    }

    /** Opens an MCP session and returns the tool caller; the first failure ends the hook. */
    private fun connect(timeout: Duration): (String, JsonObject) -> JsonObject {
        // The bridge's own diagnostics are dropped: a failure is reported once, from its answer.
        val bridge = StdioBridge(
            url, token, BufferedReader(StringReader("")), Writer.nullWriter(),
            PrintStream(OutputStream.nullOutputStream()), timeout,
        )
        var nextId = 0

        fun request(method: String, params: JsonObject): JsonObject {
            val answer = bridge.answer(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", ++nextId)
                put("method", method)
                put("params", params)
            }) as? JsonObject ?: throw Failed("unreadable answer from the engine")
            (answer["error"] as? JsonObject)?.let { throw Failed(it.string("message") ?: "the engine answered with an error") }
            return answer["result"] as? JsonObject ?: throw Failed("unreadable answer from the engine")
        }

        request("initialize", buildJsonObject {
            put("protocolVersion", McpProtocol.V2025_11_25)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "svod-hook"); put("version", "1.0") }
        })
        bridge.handleNotification(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") })

        return { name, arguments ->
            val result = request("tools/call", buildJsonObject { put("name", name); put("arguments", arguments) })
            val text = ((result["content"] as? JsonArray)?.firstOrNull() as? JsonObject)?.string("text").orEmpty()
            val data = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val status = data?.string("status")
            if (status == "not_configured") {
                throw Failed("memory.extractionProvider is not set on the engine; nothing was saved")
            }
            if (data == null || status != "ok" || result.string("isError") == "true") {
                throw Failed("$name failed: ${status.orEmpty()} ${data?.string("message") ?: text}")
            }
            data
        }
    }

    private fun guarded(event: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Failed) {
            log(event, e.message.orEmpty())
        } catch (e: Throwable) {
            // A hook must not fail the session it runs in, whatever went wrong.
            log(event, "failed: ${e.javaClass.simpleName}")
        }
    }

    private fun log(event: String, message: String) {
        // An HTTP client's message may quote the header it refused.
        val safe = if (token.isEmpty()) message else message.replace(token, "***")
        val line = safe.replace(Regex("\\s+"), " ").trim()
        err.println("svod-engine hook $event: ${line.takeWhole(300)}")
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private companion object {
        const val FORMAT = "claude-code"
        val RULE_TYPES = listOf("policy", "preference", "procedure")
        val TEXT_PARTS = setOf("text", "input_text", "output_text")
        val SKIP_FLAGS = listOf("isSidechain", "isMeta", "isCompactSummary", "isVisibleInTranscriptOnly")

        /** Room kept for the notice about cut or omitted rules. */
        const val NOTICE_ROOM = 300
        const val MIN_CUT_CHARS = 200
        const val CUT_MARK = " […cut]\n"
    }
}
