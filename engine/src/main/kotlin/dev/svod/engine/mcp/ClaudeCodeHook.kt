package dev.svod.engine.mcp

import dev.svod.engine.core.takeWhole
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.TraceTranscripts
import dev.svod.engine.security.SecretScanner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.io.StringWriter
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * `svod-engine hook session-start|session-end`: the two Claude Code hooks, as an MCP client of a running
 * engine (through [StdioBridge]).
 *
 * [sessionStart] writes the vault's active rules to [out], those about the project of the hook input's `cwd`
 * first. [sessionEnd] reads the hook JSON from [input]
 * and hands the newest messages of that session to `extract_memories`, which stores every candidate
 * `provisional`. Neither throws: a failure is one line on [err], and nothing more is asked of the engine.
 */
class ClaudeCodeHook(
    private val url: String,
    private val token: String,
    private val input: InputStream,
    private val out: Writer,
    private val err: PrintStream,
    /** Per request; null takes the default of the event. */
    private val timeout: Duration? = null,
    /** The engine's `memory.extractionMaxTranscriptChars`. */
    private val maxTranscriptChars: Int = DEFAULT_MAX_TRANSCRIPT_CHARS,
) {
    private class Failure(message: String) : Exception(message)

    fun sessionStart() = guarded {
        val project = projectName()
        val call = connect(timeout ?: START_TIMEOUT)
        // Each rule's text with its relevance to the project.
        val rules = ArrayList<Pair<Int, String>>()
        var omitted = 0
        var more = false
        for (type in RULE_TYPES) {
            val data = call("context_pack", buildJsonObject {
                put("type", type); put("enumerate", true); put("indexRest", true); put("tokenBudget", RULE_TOKEN_BUDGET)
                if (project != null) put("project", project)
            })
            for (block in (data["blocks"] as? JsonArray).orEmpty()) {
                val o = block as? JsonObject ?: continue
                val path = str(o, "path") ?: continue
                val doc = MarkdownChunker.parse(str(o, "content").orEmpty())
                val body = doc.body.trim()
                if (body.isEmpty()) continue
                val relevance = project?.let { MemoryReview.projectRelevance(path, doc, it) } ?: 0
                rules += relevance to "\n## $type: $path\n$body\n"
            }
            omitted += (data["index"] as? JsonArray)?.size ?: 0
            omitted += str(data, "indexOmitted")?.toIntOrNull() ?: 0
            if (str(data, "indexCapped") == "true") more = true
        }
        if (rules.isEmpty() && omitted == 0) return@guarded

        val text = StringBuilder(HEADING)
        var cut = 0
        var shown = 0
        for ((_, rule) in rules.sortedByDescending { it.first }) {
            val room = MAX_RULE_BOOK_CHARS - NOTICE_RESERVE - text.length
            when {
                rule.length <= room -> { text.append(rule); shown++ }
                shown == 0 -> { text.append(rule.takeWhole(room - 1)).append('\n'); shown++; cut++ }
                else -> omitted++
            }
        }
        if (omitted > 0 || cut > 0) {
            val left = if (more) "at least $omitted" else "$omitted"
            text.append("\n($left rule(s) left out and $cut cut to keep this short; load them with context_pack, ")
                .append("enumerate=true and type=policy, preference or procedure.)\n")
        }
        out.write(text.toString())
        out.flush()
    }

    fun sessionEnd() = guarded {
        val session = readSession(transcriptFile())
        if (session.leftOut > 0) log("${session.leftOut} older or oversized message(s) left out to fit the transcript limit")
        if (session.records.isEmpty()) {
            log("no messages to send; nothing was saved")
            return@guarded
        }
        val jsonl = session.records.joinToString("\n")
        val transcript = TraceTranscripts.toTranscript(FORMAT, jsonl).getOrThrow()
        // Checked here because the engine's own secretScanning is opt-in.
        val secrets = SecretScanner(enabled = true).scan(transcript).map { it.rule }.distinct()
        if (secrets.isNotEmpty()) {
            log("possible secret(s) in the session (${secrets.joinToString(", ")}); nothing was sent or saved")
            return@guarded
        }
        val data = connect(timeout ?: END_TIMEOUT)("extract_memories", buildJsonObject {
            put("transcript", jsonl); put("format", FORMAT)
        })
        val memories = (data["memories"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val written = memories.count { str(it, "status") == "written" }
        val failed = memories.count { str(it, "error") == "true" }
        log(
            "sent ${session.records.size} record(s): ${memories.size} memory candidate(s), $written written " +
                "(provisional, waiting for review), $failed refused",
        )
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Failure) {
            log(e.message.orEmpty())
        } catch (e: Exception) {
            // The class only: the message of a parse error can quote the session.
            log("failed: ${e.javaClass.simpleName}")
        }
    }

    private fun log(message: String) = err.println("svod-engine hook: ${message.replace('\n', ' ')}")

    // ---- MCP ----

    /** Opens a session; the returned function calls one tool and gives its `ok` result. */
    private fun connect(timeout: Duration): (String, JsonObject) -> JsonObject {
        // The bridge's own diagnostics are dropped: a failure reaches [err] once, from here.
        val bridge = StdioBridge(
            url, token, "".reader().buffered(), StringWriter(), PrintStream(OutputStream.nullOutputStream()), timeout,
        )
        var id = 0

        fun request(method: String, params: JsonObject): JsonObject {
            val reply = bridge.answer(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", ++id); put("method", method); put("params", params)
            }) as? JsonObject ?: throw Failure("unreadable answer from the engine")
            (reply["error"] as? JsonObject)?.let { throw Failure(str(it, "message").orEmpty().takeWhole(300)) }
            return reply["result"] as? JsonObject ?: throw Failure("unreadable answer from the engine")
        }

        request("initialize", buildJsonObject {
            put("protocolVersion", McpProtocol.V2025_11_25)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "svod-hook"); put("version", "1.0") }
        })
        bridge.notify(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") })

        return { tool, arguments ->
            val result = request("tools/call", buildJsonObject { put("name", tool); put("arguments", arguments) })
            val text = ((result["content"] as? JsonArray)?.firstOrNull() as? JsonObject)?.let { str(it, "text") }.orEmpty()
            val data = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val status = data?.let { str(it, "status") }
            if (status == "not_configured") {
                throw Failure("memory extraction is not configured (memory.extractionProvider is not set); nothing was saved")
            }
            if (data == null || status != "ok" || str(result, "isError") == "true") {
                val why = data?.let { str(it, "message") } ?: text
                throw Failure("$tool failed: ${status.orEmpty()} ${why.takeWhole(300)}")
            }
            data
        }
    }

    // ---- the session file ----

    private fun hookInput(): JsonObject {
        val bytes = input.readNBytes(MAX_HOOK_INPUT_BYTES + 1)
        if (bytes.size > MAX_HOOK_INPUT_BYTES) throw Failure("the hook input is larger than 1 MiB")
        return runCatching { Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull()
            ?: throw Failure("the hook input is not a JSON object")
    }

    private fun transcriptFile(): Path {
        val hook = hookInput()
        val raw = str(hook, "transcript_path")?.takeIf { it.isNotBlank() }
            ?: throw Failure("the hook input has no transcript_path")
        val path = Paths.get(raw)
        if (!Files.isRegularFile(path)) throw Failure("transcript_path is not a file")
        return path
    }

    // ---- the project ----

    /**
     * The project of the session: the folder name of the repository around the hook input's `cwd`, else of
     * `cwd` itself. Null, without a message, for any input that does not give one within [INPUT_WAIT_MS].
     */
    private fun projectName(): String? {
        // A daemon thread: a read of an input that never ends cannot be interrupted.
        val task = FutureTask {
            val cwd = (hookInput()["cwd"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            cwd?.takeIf { it.isNotBlank() }?.let { raw ->
                val dir = Paths.get(raw)
                val root = generateSequence(dir) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) }
                (root ?: dir).fileName?.toString()?.takeIf { name -> name.any(Char::isLetterOrDigit) }
            }
        }
        Thread(task).apply { isDaemon = true }.start()
        return runCatching { task.get(INPUT_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private class Session(val records: List<String>, val leftOut: Int)

    /** One message: a record, or the streamed chunks of one assistant message. */
    private class Message(val id: String?) {
        val records = ArrayList<String>()
        var chars = 0L
        var rawChars = 0L
    }

    /**
     * The newest whole messages of the session file that fit both of `extract_memories`' limits: the converted
     * text, and ten times that for the JSONL itself. A message too large on its own is skipped. Read line by
     * line, keeping only what can still be sent.
     */
    private fun readSession(file: Path): Session {
        val maxRaw = maxTranscriptChars.toLong() * 10
        val kept = ArrayDeque<Message>()
        var chars = 0L
        var rawChars = 0L
        var leftOut = 0
        var current: Message? = null

        fun flush() {
            val message = current ?: return
            current = null
            // Each message is followed by one newline, except the last.
            if (message.chars - 1 > maxTranscriptChars || message.rawChars - 1 > maxRaw) {
                leftOut++
                return
            }
            kept.addLast(message)
            chars += message.chars
            rawChars += message.rawChars
            while (chars - 1 > maxTranscriptChars || rawChars - 1 > maxRaw) {
                val oldest = kept.removeFirst()
                chars -= oldest.chars
                rawChars -= oldest.rawChars
                leftOut++
            }
        }

        // The stream reader replaces bad bytes instead of failing on them.
        Files.newInputStream(file).bufferedReader().useLines { lines ->
            for (line in lines) {
                val (record, id) = minimalRecord(line) ?: continue
                // What the engine would drop (flags, local command output) is not sent at all.
                val text = TraceTranscripts.toTranscript(FORMAT, record).getOrNull() ?: continue
                if (current == null || id == null || current?.id != id) {
                    flush()
                    current = Message(id)
                }
                val message = current!!
                // A message already over the limit is only counted, not held.
                if (message.chars <= maxTranscriptChars + 1L && message.rawChars <= maxRaw + 1) message.records += record
                message.chars += text.length + 1
                message.rawChars += record.length + 1
            }
        }
        flush()
        return Session(kept.flatMap { it.records }, leftOut)
    }

    /** [line] with only its type, flags, role, message id and text parts, and the id of an assistant message. */
    private fun minimalRecord(line: String): Pair<String, String?>? {
        val source = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        val type = str(source, "type")?.takeIf { it == "user" || it == "assistant" } ?: return null
        val message = source["message"] as? JsonObject ?: return null
        val role = str(message, "role") ?: type
        val id = str(message, "id")?.takeIf { type == "assistant" }
        val parts = when (val content = message["content"]) {
            is JsonPrimitive -> listOfNotNull(content.takeIf { it.isString }?.content)
            is JsonArray -> content.mapNotNull { part ->
                when (part) {
                    is JsonPrimitive -> part.takeIf { it.isString }?.content
                    is JsonObject -> str(part, "text")
                        ?.takeIf { str(part, "type").let { t -> t == null || t in TEXT_PART_TYPES } }
                    else -> null
                }
            }
            else -> emptyList()
        }
        if (parts.isEmpty()) return null
        val record = buildJsonObject {
            put("type", type)
            SKIP_FLAGS.forEach { flag -> if (str(source, flag) == "true") put(flag, true) }
            putJsonObject("message") {
                if (id != null) put("id", id)
                put("role", role)
                putJsonArray("content") { parts.forEach { addJsonObject { put("type", "text"); put("text", it) } } }
            }
        }
        return record.toString() to id
    }

    private fun str(o: JsonObject, key: String): String? = (o[key] as? JsonPrimitive)?.content

    companion object {
        const val DEFAULT_MAX_TRANSCRIPT_CHARS = 20_000
        private val START_TIMEOUT: Duration = Duration.ofSeconds(5)
        /** The extraction model may take 120 s. */
        private val END_TIMEOUT: Duration = Duration.ofSeconds(180)
        private val RULE_TYPES = listOf("policy", "preference", "procedure")
        private const val RULE_TOKEN_BUDGET = 1500
        private const val MAX_RULE_BOOK_CHARS = 6000
        private const val NOTICE_RESERVE = 250
        private const val HEADING = "# Svod rules\nActive policies, preferences and procedures from the Svod memory vault.\n"
        private const val MAX_HOOK_INPUT_BYTES = 1024 * 1024
        /** How long session start waits for the hook input. */
        private const val INPUT_WAIT_MS = 1000L
        private const val FORMAT = "claude-code"
        private val SKIP_FLAGS = listOf("isSidechain", "isMeta", "isCompactSummary", "isVisibleInTranscriptOnly")
        private val TEXT_PART_TYPES = setOf("text", "input_text", "output_text")
    }
}
