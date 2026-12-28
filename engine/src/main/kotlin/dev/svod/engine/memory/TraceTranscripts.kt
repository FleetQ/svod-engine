package dev.svod.engine.memory

import dev.svod.engine.core.takeWhole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Turns a run exported from a tracing platform (LangSmith runs, Braintrust log rows) into the plain
 * `role: text` transcript `extract_memories` takes. The export may be one JSON object, a JSON array
 * of them, or JSONL (one object per line). Roles are normalised to user/assistant/system/tool.
 * Only plain text is kept: tool-call arguments, images and other non-text parts are dropped.
 * `github-pr` reads the JSON of `gh pr view <n> --json number,title,body,author,comments,reviews`
 * and gives the title, description, then human comments and reviews in time order, each labelled
 * `<kind> by <login> (<ROLE>):`. Bot, empty, minimized and template-only entries are dropped.
 * `claude-code` reads the contents of a Claude Code session file (JSONL) and keeps only user
 * prompts and assistant text; tool calls and results, thinking, sidechain (subagent), meta,
 * compact-summary, summary, system and local command output lines are dropped, and streamed chunks
 * of one assistant message are merged.
 * Never throws; an export it cannot read is a [Result.failure] with a readable reason. Reasons
 * never quote the export, which has not been secret-scanned yet.
 */
object TraceTranscripts {

    /** The export formats [toTranscript] reads. */
    val FORMATS = listOf("langsmith", "braintrust", "github-pr", "claude-code")

    /** "text, a, b or c": the formats as a readable list for error messages. */
    val formatList: String = (listOf("text") + FORMATS).let { all ->
        all.dropLast(1).joinToString(", ") + " or " + all.last()
    }

    private val json = Json { isLenient = true }

    private data class Msg(val role: String, val text: String)

    fun toTranscript(format: String, export: String): Result<String> = runCatching {
        val fmt = format.trim().lowercase()
        if (fmt !in FORMATS) fail("unknown format '${format.trim().takeWhole(40)}'; use $formatList")
        val records = parseRecords(export)
        if (fmt == "github-pr") {
            val lines = records.flatMap { githubPr(it) }
            if (lines.isEmpty()) fail("no description, comments or reviews in the github-pr export")
            return@runCatching lines.joinToString("\n")
        }
        if (fmt == "claude-code") {
            // Session lines are the conversation itself, not replayed history: no appendWithoutReplay.
            val messages = claudeCode(records)
            if (messages.isEmpty()) fail("no messages found in the claude-code export")
            return@runCatching messages.joinToString("\n") { "${it.role}: ${it.text}" }
        }
        val emitted = mutableListOf<Msg>()
        for (record in records) {
            val messages = when (fmt) {
                "langsmith" -> langsmith(record)
                else -> braintrust(record)
            }
            appendWithoutReplay(emitted, messages)
        }
        if (emitted.isEmpty()) fail("no messages found in the $fmt export")
        emitted.joinToString("\n") { "${it.role}: ${it.text}" }
    }.recoverCatching { e -> throw (e as? ReadFailure ?: ReadFailure("unreadable export (${e::class.simpleName})")) }

    private class ReadFailure(message: String) : IllegalArgumentException(message)

    private fun fail(reason: String): Nothing = throw ReadFailure(reason)

    // ---- input shapes ----

    private fun parseRecords(export: String): List<JsonObject> {
        val text = export.trim()
        if (text.isEmpty()) fail("the export is empty")
        val whole = runCatching { json.parseToJsonElement(text) }.getOrNull()
        val elements: List<JsonElement> = when {
            whole is JsonArray -> whole.toList()
            whole != null -> listOf(whole)
            else -> text.lines().mapIndexedNotNull { i, line ->
                if (line.isBlank()) null
                else runCatching { json.parseToJsonElement(line.trim()) }.getOrNull()
                    ?: fail("not valid JSON or JSONL (line ${i + 1} does not parse)")
            }
        }
        val records = elements.filterIsInstance<JsonObject>()
        if (records.isEmpty()) fail("the export holds no JSON objects")
        return records
    }

    /** A later run repeats the conversation so far as its history: emit only what is new. */
    private fun appendWithoutReplay(emitted: MutableList<Msg>, messages: List<Msg>) {
        val max = minOf(emitted.size, messages.size)
        var skip = 0
        for (k in max downTo 1) {
            val head = messages.subList(0, k)
            if (head == emitted.subList(0, k) || head == emitted.subList(emitted.size - k, emitted.size)) { skip = k; break }
        }
        emitted += messages.drop(skip)
    }

    // ---- LangSmith ----

    private fun langsmith(run: JsonObject): List<Msg> {
        val out = mutableListOf<Msg>()
        (run["inputs"] as? JsonObject)?.let { inputs ->
            val msgs = inputs["messages"]
            when {
                msgs is JsonArray -> out += messageList(msgs, "user")
                else -> (inputs["input"] ?: inputs["question"])?.let { out += anyAsMessages(it, "user") }
            }
        }
        // LangGraph-style outputs carry the whole message state, inputs included: keep only what is new.
        (run["outputs"] as? JsonObject)?.let { outputs ->
            appendWithoutReplay(out, when {
                outputs["messages"] is JsonArray -> messageList(outputs["messages"] as JsonArray, "assistant")
                (outputs["message"] ?: JsonNull) !is JsonNull -> anyAsMessages(outputs["message"]!!, "assistant")
                outputs["generations"] is JsonArray -> generations(outputs["generations"] as JsonArray)
                outputs["choices"] is JsonArray -> choices(outputs["choices"] as JsonArray)
                else -> (outputs["output"] ?: outputs["answer"])?.let { anyAsMessages(it, "assistant") } ?: emptyList()
            })
        }
        return out
    }

    private fun generations(gens: JsonArray): List<Msg> = gens.flatMap { g ->
        val items = (g as? JsonArray)?.toList() ?: listOf(g)
        items.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            o["message"]?.let { message(it, "assistant") } ?: textOf(o["text"])?.let { Msg("assistant", it) }
        }
    }

    // ---- Braintrust ----

    private fun braintrust(row: JsonObject): List<Msg> {
        val out = mutableListOf<Msg>()
        row["input"]?.let { out += anyAsMessages(it, "user") }
        row["output"]?.let { appendWithoutReplay(out, anyAsMessages(it, "assistant")) }
        return out
    }

    // ---- Claude Code session (~/.claude/projects/<project>/<session>.jsonl) ----

    /**
     * User prompts and assistant text, in order. Tool calls, tool results, thinking, sidechain
     * (subagent), meta, compact-summary, summary and system lines are dropped, and so are the
     * outputs of local `!` / slash commands and interruption markers Claude Code writes as user
     * lines. Streamed chunks of one assistant message (same `message.id`) become one entry. Every
     * line after the first is indented, so a message cannot start a line that reads as another
     * speaker's entry.
     */
    private fun claudeCode(records: List<JsonObject>): List<Msg> {
        val out = mutableListOf<Msg>()
        var lastAssistantId: String? = null
        for (record in records) {
            val type = str(record, "type")
            if (type != "user" && type != "assistant") continue
            if (CLAUDE_CODE_SKIP_FLAGS.any { flag(record, it) }) continue
            val message = record["message"] as? JsonObject ?: continue
            val role = (str(message, "role") ?: type).trim().lowercase()
            if (role != "user" && role != "assistant") continue
            val text = indented(textOf(message["content"])) ?: continue
            if (role == "user" && CLAUDE_CODE_SYNTHETIC_USER.any { text.startsWith(it) }) continue
            val id = if (role == "assistant") str(message, "id") else null
            if (id != null && id == lastAssistantId && out.lastOrNull()?.role == "assistant") {
                out[out.size - 1] = Msg("assistant", out.last().text + "\n  " + text)
            } else {
                out += Msg(role, text)
            }
            lastAssistantId = id
        }
        return out
    }

    /** Lines that are not the live conversation: subagents, injected meta, and the `/compact` summary of earlier turns. */
    private val CLAUDE_CODE_SKIP_FLAGS = listOf("isSidechain", "isMeta", "isCompactSummary", "isVisibleInTranscriptOnly")

    /** User lines Claude Code writes itself: local command output and interruption markers, not prompts. */
    private val CLAUDE_CODE_SYNTHETIC_USER = listOf(
        "<local-command-stdout>", "<local-command-stderr>", "<bash-stdout>", "<bash-stderr>", "[Request interrupted by user",
    )

    // ---- GitHub PR (`gh pr view <n> --json number,title,body,author,comments,reviews`) ----

    private val AUTHOR_ROLES = setOf(
        "OWNER", "MEMBER", "COLLABORATOR", "CONTRIBUTOR", "FIRST_TIME_CONTRIBUTOR", "FIRST_TIMER", "MANNEQUIN", "NONE",
    )
    private val REVIEW_STATES = setOf("APPROVED", "CHANGES_REQUESTED", "COMMENTED", "DISMISSED", "PENDING")
    private val HTML_COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val LINE_BREAKS = Regex("\\s*[\\r\\n]+\\s*")

    private data class PrEntry(val time: Instant?, val kind: String, val speaker: String, val body: String)

    /** The PR's transcript lines, or none when it has nothing readable beyond its title. */
    private fun githubPr(pr: JsonObject): List<String> {
        val lines = mutableListOf<String>()
        val title = str(pr, "title")?.replace(LINE_BREAKS, " ")?.trim().orEmpty()
        val number = (pr["number"] as? JsonPrimitive)?.content?.toLongOrNull()
        lines += if (number != null) "pull request #$number: $title".trimEnd() else "pull request: $title".trimEnd()

        val author = pr["author"] as? JsonObject
        val description = cleanBody(pr["body"])
        if (description != null && !isBot(author)) {
            lines += "description by ${speaker(author, pr["authorAssociation"])}: $description"
        }

        val entries = mutableListOf<PrEntry>()
        (pr["comments"] as? JsonArray)?.forEach { c ->
            val o = c as? JsonObject ?: return@forEach
            if ((o["isMinimized"] as? JsonPrimitive)?.content == "true") return@forEach
            val a = o["author"] as? JsonObject
            val body = cleanBody(o["body"]) ?: return@forEach
            if (isBot(a)) return@forEach
            entries += PrEntry(instant(str(o, "createdAt")), "comment", speaker(a, o["authorAssociation"]), body)
        }
        (pr["reviews"] as? JsonArray)?.forEach { r ->
            val o = r as? JsonObject ?: return@forEach
            val a = o["author"] as? JsonObject
            val body = cleanBody(o["body"]) ?: return@forEach
            if (isBot(a)) return@forEach
            val state = str(o, "state")?.trim()?.uppercase()?.takeIf { it in REVIEW_STATES }
            val kind = if (state != null) "review $state" else "review"
            entries += PrEntry(instant(str(o, "submittedAt") ?: str(o, "createdAt")), kind, speaker(a, o["authorAssociation"]), body)
        }
        entries.sortedWith(compareBy(nullsLast()) { it.time }).forEach { lines += "${it.kind} by ${it.speaker}: ${it.body}" }
        return if (lines.size == 1) emptyList() else lines
    }

    private fun instant(raw: String?): Instant? =
        raw?.let { runCatching { OffsetDateTime.parse(it.trim()).toInstant() }.getOrNull() }

    /**
     * The text of a body with HTML comments removed. Every line after the first is indented and
     * blank lines are dropped, so a body cannot start a line that reads as another speaker's entry.
     */
    private fun cleanBody(e: JsonElement?): String? = indented(textOf(e)?.replace(HTML_COMMENT, ""))

    private fun isBot(author: JsonObject?): Boolean {
        if (author == null) return false
        if ((author["is_bot"] as? JsonPrimitive)?.content == "true") return true
        val login = str(author, "login")?.trim()?.lowercase() ?: return false
        // REST-style logins end in "[bot]"; gh prints GitHub App authors as "app/<name>".
        return login.endsWith("[bot]") || login.startsWith("app/")
    }

    /** `login (ROLE)`: the login keeps only GitHub's own characters, the role only known values. */
    private fun speaker(author: JsonObject?, association: JsonElement?): String {
        val login = author?.let { str(it, "login") }.orEmpty().filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            .take(39).ifEmpty { "unknown" }
        val role = (association as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.uppercase()?.takeIf { it in AUTHOR_ROLES }
        return if (role != null) "$login ($role)" else login
    }

    // ---- shared message shapes ----

    /** A string, a message, a messages array, or an object holding `messages` or OpenAI `choices`. */
    private fun anyAsMessages(e: JsonElement, defaultRole: String): List<Msg> = when (e) {
        is JsonNull -> emptyList()
        is JsonPrimitive -> textOf(e)?.let { listOf(Msg(defaultRole, it)) } ?: emptyList()
        is JsonArray -> messageList(e, defaultRole)
        is JsonObject -> when {
            e["choices"] is JsonArray -> choices(e["choices"] as JsonArray)
            e["messages"] is JsonArray -> messageList(e["messages"] as JsonArray, defaultRole)
            else -> listOfNotNull(message(e, defaultRole))
        }
    }

    private fun choices(choices: JsonArray): List<Msg> = choices.mapNotNull { c ->
        val o = c as? JsonObject ?: return@mapNotNull null
        o["message"]?.let { message(it, "assistant") } ?: textOf(o["text"])?.let { Msg("assistant", it) }
    }

    /** A list of messages, or a list of such lists (LangSmith chat-model inputs). Only one level deep. */
    private fun messageList(list: JsonArray, defaultRole: String): List<Msg> = list.flatMap { item ->
        val items = (item as? JsonArray)?.toList() ?: listOf(item)
        items.mapNotNull { message(it, defaultRole) }
    }

    private fun message(e: JsonElement, defaultRole: String): Msg? {
        if (e is JsonPrimitive) return textOf(e)?.let { Msg(defaultRole, it) }
        val o = e as? JsonObject ?: return null
        // Serialized LangChain message: {lc, type: "constructor", id: [..., "HumanMessage"], kwargs: {content}}.
        val kwargs = o["kwargs"] as? JsonObject
        if (kwargs != null && o["id"] is JsonArray) {
            val cls = ((o["id"] as JsonArray).lastOrNull() as? JsonPrimitive)?.content.orEmpty()
            val role = (kwargs["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: cls
            return textOf(kwargs["content"])?.let { Msg(normaliseRole(role, defaultRole), it) }
        }
        // An OpenAI choice ({index, message, finish_reason}), e.g. a Braintrust output logged as `choices`.
        val inner = o["message"]
        if (inner is JsonObject && o["content"] == null && o["role"] == null) return message(inner, "assistant")
        // {type: "human", data: {content}} (LangChain message dict).
        val data = o["data"] as? JsonObject
        val role = str(o, "role") ?: str(o, "type") ?: data?.let { str(it, "role") ?: str(it, "type") }
        val content = o["content"] ?: data?.get("content") ?: o["text"]
        return textOf(content)?.let { Msg(normaliseRole(role, defaultRole), it) }
    }

    /**
     * [text] with blank lines dropped and every line after the first indented, so it cannot start a
     * line that reads as another speaker's entry; null when nothing is left.
     */
    private fun indented(text: String?): String? =
        text?.lines()?.map { it.trimEnd() }?.filter { it.isNotBlank() }?.joinToString("\n  ")?.trim()?.takeIf { it.isNotEmpty() }

    private fun flag(o: JsonObject, key: String): Boolean = (o[key] as? JsonPrimitive)?.content == "true"

    private fun str(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    /** Plain text of a content value: a string, or the text parts of a parts array. */
    private fun textOf(e: JsonElement?): String? {
        val text = when (e) {
            null, is JsonNull -> null
            is JsonPrimitive -> if (e.isString) e.content else null
            is JsonArray -> e.mapNotNull { part ->
                when (part) {
                    is JsonPrimitive -> if (part.isString) part.content else null
                    is JsonObject -> {
                        val type = str(part, "type")
                        if (type == null || type == "text" || type == "input_text" || type == "output_text") str(part, "text") else null
                    }
                    else -> null
                }
            }.joinToString("\n").takeIf { it.isNotEmpty() }
            is JsonObject -> null
        }
        return text?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun normaliseRole(raw: String?, defaultRole: String): String {
        val r = raw?.trim()?.lowercase()?.removeSuffix("chunk")?.takeIf { it.isNotEmpty() } ?: return defaultRole
        return when (r) {
            "user", "human", "humanmessage" -> "user"
            "assistant", "ai", "aimessage", "model", "bot" -> "assistant"
            "system", "systemmessage", "developer" -> "system"
            "tool", "toolmessage", "function", "functionmessage" -> "tool"
            // Anything else (a part type like "text", a custom role, one with line breaks) must not
            // reach the transcript as its own "role:" prefix.
            else -> defaultRole
        }
    }
}
