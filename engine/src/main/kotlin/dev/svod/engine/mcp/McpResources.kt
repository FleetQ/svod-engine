package dev.svod.engine.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Read-only MCP resources: `svod://rules` (the active policies and preferences) and one
 * `svod://note/{path}` per note recall would show in the agent's main vault. Visibility follows
 * recall (SvodTools.resourcePaths), not the `read` tool; access follows the `read` tool's gates.
 */
internal object McpResources {
    const val RULES_URI = "svod://rules"
    const val NOTE_PREFIX = "svod://note/"
    const val TEMPLATE = "svod://note/{path}"
    const val PAGE_SIZE = 100
    const val MIME = "text/markdown"

    /** JSON-RPC error code for a resource that does not exist or is hidden from this agent. */
    const val NOT_FOUND = -32002
    const val INVALID_PARAMS = -32602

    sealed interface Target {
        data object Rules : Target
        data class Note(val path: String) : Target
    }

    /** The resource [uri] names, or null for another scheme, an empty path or a path with `.`/`..`/empty segments. */
    fun parseUri(uri: String): Target? {
        if (uri == RULES_URI) return Target.Rules
        if (!uri.startsWith(NOTE_PREFIX)) return null
        val raw = uri.removePrefix(NOTE_PREFIX)
        if (raw.isEmpty()) return null
        val path = runCatching {
            java.net.URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8)
        }.getOrNull() ?: return null
        if (path.isEmpty() || path.contains('\\') || path.contains('\u0000')) return null
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return Target.Note(path)
    }

    /** `svod://note/‹path›`, each segment percent-encoded. */
    fun noteUri(path: String): String =
        NOTE_PREFIX + path.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20")
        }

    fun encodeCursor(lastPath: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(lastPath.toByteArray(Charsets.UTF_8))

    /** The last path of the previous page, or null when [cursor] is not one this server handed out. */
    fun decodeCursor(cursor: String): String? = runCatching {
        String(java.util.Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotEmpty() && encodeCursor(it) == cursor.trimEnd('=') }
}

/** A failed resources request, answered as a JSON-RPC error with [code]. */
internal class ResourceError(val code: Int, override val message: String) : Exception(message)

/**
 * The resources one agent may see in one vault. Built only when the agent may call `read` there
 * ([of]); every list and read goes through SvodTools again, so content and visibility are live.
 */
internal class ResourceAccess private constructor(
    private val agent: AgentIdentity,
    private val tools: SvodTools,
) {
    /** One page of `resources/list`; `svod://rules` leads the first page. */
    suspend fun list(cursor: String?, pageSize: Int = McpResources.PAGE_SIZE): JsonObject {
        val after = cursor?.let {
            McpResources.decodeCursor(it) ?: throw ResourceError(McpResources.INVALID_PARAMS, "Invalid params: bad cursor")
        }
        val size = pageSize.coerceAtLeast(1)
        val page = tools.resourcePaths(agent, after, size + 1) ?: throw rateLimited()
        val shown = page.take(size)
        return buildJsonObject {
            putJsonArray("resources") {
                if (after == null) addJsonObject {
                    put("uri", McpResources.RULES_URI)
                    put("name", "rules")
                    put("title", "Rule book")
                    put("description", "Every active policy and preference in the vault.")
                    put("mimeType", McpResources.MIME)
                }
                shown.forEach { p ->
                    addJsonObject {
                        put("uri", McpResources.noteUri(p))
                        put("name", p)
                        put("mimeType", McpResources.MIME)
                    }
                }
            }
            if (page.size > size) put("nextCursor", McpResources.encodeCursor(shown.last()))
        }
    }

    /** Every visible note path (up to the enumerate cap), for registering resources on a session. */
    suspend fun allPaths(): List<String> = tools.resourcePaths(agent, null, Int.MAX_VALUE).orEmpty()

    /** The `contents` of `resources/read` for [uri]; a hidden or unknown note is [McpResources.NOT_FOUND]. */
    suspend fun read(uri: String): JsonObject {
        val text = text(uri)
        return buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    put("uri", uri)
                    put("mimeType", McpResources.MIME)
                    put("text", text)
                }
            }
        }
    }

    /** The text behind [uri]; throws [ResourceError] when it is not a resource this agent can see. */
    suspend fun text(uri: String): String = when (val target = McpResources.parseUri(uri)) {
        null -> throw notFound(uri)
        McpResources.Target.Rules -> tools.ruleBook(agent) ?: throw rateLimited()
        is McpResources.Target.Note -> tools.resourceNote(agent, target.path).let { r ->
            when (r.status) {
                "ok" -> (r.data["text"] as? JsonPrimitive)?.content ?: throw notFound(uri)
                "rate_limited" -> throw rateLimited()
                else -> throw notFound(uri)
            }
        }
    }

    companion object {
        /** The `resources/templates/list` result; the same for every agent. */
        fun templates(): JsonObject = buildJsonObject {
            putJsonArray("resourceTemplates") {
                addJsonObject {
                    put("uriTemplate", McpResources.TEMPLATE)
                    put("name", "note")
                    put("description", "A note in the vault, as recall shows it (no sessions, private notes or hidden memories).")
                    put("mimeType", McpResources.MIME)
                }
            }
        }

        /** An empty `resources/list` result, for an agent that may not read. */
        fun emptyList(): JsonObject = buildJsonObject { putJsonArray("resources") { } }

        fun notFound(uri: String) = ResourceError(McpResources.NOT_FOUND, "Resource not found: $uri")

        private fun rateLimited() = ResourceError(-32603, "rate limited")

        /**
         * Access for [agent] in [vault], or null when it may not call `read` there: hidden by its role
         * or `tools` allowlist, vault not granted, grant role refused, or an unknown vault.
         */
        fun of(agent: AgentIdentity, vault: String, tools: SvodTools?): ResourceAccess? {
            if (!GrantResolver.advertised(agent, "read")) return null
            if (agent.vaults.isNotEmpty() && vault !in agent.vaults) return null
            if (GrantResolver.deny(agent, vault, "read") != null) return null
            return tools?.let { ResourceAccess(agent, it) }
        }
    }
}
