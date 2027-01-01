package dev.svod.engine.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One optional prompt argument. */
internal class PromptArg(val name: String, val description: String, val required: Boolean = false)

/**
 * One MCP prompt, independent of the wire format: the session path registers these on the SDK's
 * `Server`, the stateless path serves `prompts/list` and `prompts/get` straight from them. Prompts
 * are static instructions: rendering one never touches a vault, so no vault routing, audit entry
 * or rate limit applies here; the tool calls the agent makes afterwards get all of those.
 */
internal class PromptDef(
    val name: String,
    val description: String,
    val arguments: List<PromptArg>,
    /** Every tool the text tells the agent to call; the prompt is offered only when all are advertised. */
    val requiredTools: Set<String>,
    val render: (Map<String, String>) -> String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonArray("arguments") {
            arguments.forEach { a ->
                addJsonObject { put("name", a.name); put("description", a.description); put("required", a.required) }
            }
        }
    }

    fun getResultJson(args: Map<String, String>): JsonObject = buildJsonObject {
        put("description", description)
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                putJsonObject("content") { put("type", "text"); put("text", render(args)) }
            }
        }
    }
}

private const val MAX_ARG_CHARS = 200

/** Control characters (C0/C1, so also `\r`, `\n`, `\t`, NEL) and Unicode line/paragraph separators. */
private val LINE_BREAKS = Regex("[\\p{Cc}\\u2028\\u2029]+")

/**
 * A cleaned argument value (trimmed, one line, capped, `\` and `"` escaped so it stays one quoted
 * value in the text), or null when absent or blank. The cap never splits a surrogate pair.
 */
private fun Map<String, String>.arg(key: String): String? {
    val cleaned = this[key]?.replace(LINE_BREAKS, " ")?.trim() ?: return null
    val capped = cleaned.take(MAX_ARG_CHARS).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
    return capped.trim().takeIf { it.isNotEmpty() }?.replace("\\", "\\\\")?.replace("\"", "\\\"")
}

private val SINCE_ARG = PromptArg(
    "since",
    "Where to catch up from: a commit id (the 'head' recent_changes returned last session) or an ISO date/instant.",
)
private val TOPIC_ARG = PromptArg("topic", "Optional subject to focus on.")

/**
 * The prompts offered to an agent: `recall` (session start) and `save` (session wrap-up). A prompt is
 * kept only when every tool it names is in [advertisedTools] (the agent's catalogue), so a READ_ONLY
 * agent or one with a `tools` allowlist is never told to call a tool it cannot reach.
 */
internal fun promptsFor(requireReview: Boolean, advertisedTools: Set<String>): List<PromptDef> {
    val recall = PromptDef(
        name = "recall",
        description = "Session start: catch up on recent vault changes and load the active rule book (policies and preferences).",
        arguments = listOf(SINCE_ARG, TOPIC_ARG),
        requiredTools = setOf("recent_changes", "context_pack"),
    ) { args ->
        val since = args.arg("since")
        val topic = args.arg("topic")
        buildString {
            append("Start this session by catching up with the Svod vault.\n")
            if (since != null) {
                append("1. Call recent_changes with since=\"$since\" and read what changed. ")
            } else {
                append("1. Call recent_changes with no since and read the first page. ")
            }
            append("Keep the 'head' it returns and pass it as since at the start of your next session. " +
                "Then look for paths with a 'decision'; when a path has several, only the newest counts. An approved " +
                "memory is in force unless a later change retired it; a reopened one waits for review again; for a " +
                "declined one, take the 'reason' into account and do not propose the same thing again unchanged. " +
                "'yourProposal' marks your own proposals.\n")
            append("2. Load the rule book: call context_pack with enumerate=true and type=policy, then with enumerate=true " +
                "and type=preference. Follow those rules for the rest of the session.\n")
            if (topic != null) append("3. Call context_pack with query=\"$topic\" to load what the vault knows about it.\n")
            append("${if (topic != null) 4 else 3}. Reply with a short summary of what changed and which rules apply, citing note paths.")
        }
    }

    val save = PromptDef(
        name = "save",
        description = "Session wrap-up: turn what this session learned into durable memories with remember.",
        arguments = listOf(SINCE_ARG, TOPIC_ARG),
        requiredTools = setOf("remember"),
    ) { args ->
        val topic = args.arg("topic")
        val since = args.arg("since")
        buildString {
            append("Wrap up this session: review what it taught you that will still matter later")
            if (since != null) append(" (the work since \"$since\")")
            append(".\n")
            if (topic != null) append("Focus on \"$topic\".\n")
            append("For each item call remember with the right type (policy, preference, fact, episode or procedure; " +
                "a procedure is ordered steps with a stable subject), a stable subject, and content that reads on its own " +
                "months later: name things instead of 'it', use absolute dates instead of 'today'. " +
                "Skip scratch notes and drafts.\n")
            append(SvodMcpServer.rememberReviewText(requireReview))
            append("\nFinish by listing what you saved, each with the classification remember returned.")
        }
    }

    return listOf(recall, save).filter { advertisedTools.containsAll(it.requiredTools) }
}
