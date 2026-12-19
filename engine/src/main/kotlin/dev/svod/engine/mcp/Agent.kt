package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.VaultPath

/** What an agent is allowed to do. */
enum class AgentRole {
    /** May call read-only tools only. */
    READ_ONLY,

    /** May call every tool, including mutations. */
    WRITE,
    ;

    val canWrite: Boolean get() = this == WRITE
}

/**
 * What an agent may do in ONE granted vault (ADR-0020). Ordered: each role includes the one before.
 * A bare vault id in `agents[].vaults` means [WRITER]; `{vault, role}` names the role. The global
 * [AgentRole] stays a ceiling: READ_ONLY caps every grant at [READER].
 */
enum class GrantRole {
    /** read / search / graph / history. */
    READER,

    /** + write / edit / move / delete / remember. */
    WRITER,

    /** + promote (and, on the App API side, nothing new: maintainer is an MCP grant role). */
    MAINTAINER,
    ;

    /** Lower-case label used in config and DTOs. */
    val label: String get() = name.lowercase()

    fun covers(required: GrantRole): Boolean = ordinal >= required.ordinal

    companion object {
        val LABELS: List<String> = entries.map { it.label }

        /** Case-insensitive parse of a config/DTO label; null when unknown. */
        fun parse(label: String): GrantRole? = entries.firstOrNull { it.label.equals(label, ignoreCase = true) }
    }
}

/**
 * An authenticated agent. The [author] flows to git as the commit author, so every
 * mutation is attributable in history to the agent that made it.
 */
data class AgentIdentity(
    val agentId: String,
    val role: AgentRole,
    val author: Author,
    /** Vault ids this agent may access. Empty ⇒ the default vault only. */
    val vaults: List<String> = emptyList(),
    /** This agent's own `requireReview`; null ⇒ the engine's `memory.requireReview`. */
    val requireReview: Boolean? = null,
    /** The person this agent acts for (`users[].userId`, ADR-0020); null ⇒ an unbound agent, as before. */
    val userId: String? = null,
    /** Explicit per-vault roles from `{vault, role}` grants. A granted vault absent here is a bare grant. */
    val grantRoles: Map<String, GrantRole> = emptyMap(),
    /** Optional MCP tool allowlist (`agents[].tools`); null ⇒ every tool the role allows. Never widens the role. */
    val tools: Set<String>? = null,
    /** Folders this agent may write in (`agents[].writePaths`), normalised; null ⇒ anywhere. Never widens the role. */
    val writePaths: List<String>? = null,
) {
    /** Whether a mutation of [path] is inside [writePaths] (always true when unset; an invalid path is refused). */
    fun mayWrite(path: String): Boolean {
        val folders = writePaths ?: return true
        val p = VaultPath.ofOrNull(path)?.value ?: return false
        return folders.any { f -> p == f || p.startsWith("$f/") }
    }

    /** The vault this agent's MCP session is bound to (its first grant, else [default]). */
    fun primaryVault(default: String): String = vaults.firstOrNull() ?: default

    /** Whether this agent's fact/policy memories wait for a person, given the engine-wide [default]. */
    fun reviewsMemory(default: Boolean): Boolean = requireReview ?: default
}

/**
 * Maps bearer tokens to agent identities. In-memory and immutable; the lifecycle/config
 * layer (Step 5) will load these from validated config / a secret store. Token comparison
 * is constant-time to avoid leaking validity via timing.
 */
class AgentRegistry(
    agents: List<AgentSpec>,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(AgentRegistry::class.java)

    data class AgentSpec(
        val token: String,
        val agentId: String,
        val role: AgentRole,
        val name: String = agentId,
        val email: String = "$agentId@agents.svod.local",
        val vaults: List<String> = emptyList(),
        val requireReview: Boolean? = null,
        /** `users[].userId` this agent is bound to (ADR-0020); null ⇒ unbound. */
        val userId: String? = null,
        /** Explicit `{vault, role}` grant roles; bare grants are absent. */
        val grantRoles: Map<String, GrantRole> = emptyMap(),
        /** Optional MCP tool allowlist; null ⇒ every tool the role allows. */
        val tools: List<String>? = null,
        /** Optional folders the agent may write in; null ⇒ anywhere. */
        val writePaths: List<String>? = null,
        /** When the token stops working (now >= expiresAt); null ⇒ never expires. */
        val expiresAt: java.time.Instant? = null,
    )

    @Volatile private var byToken: Map<String, AgentIdentity> = buildByToken(agents)
    @Volatile private var expiries: Map<String, java.time.Instant?> = buildExpiries(agents)
    @Volatile private var agentIds: Map<String, AgentIdentity> = buildByAgentId(agents)

    /**
     * Swap in a new agent set without restarting. Build the new maps fully first, then assign them
     * atomically so readers never see a partially-updated state.
     */
    fun reload(agents: List<AgentSpec>) {
        val newByToken = buildByToken(agents)
        val newByAgentId = buildByAgentId(agents)
        val newExpiries = buildExpiries(agents)
        byToken = newByToken
        expiries = newExpiries
        agentIds = newByAgentId
    }

    /** When a bearer token last resolved to an agent (any agent, either transport); null since process start until then. */
    @Volatile var lastAuthenticatedAt: java.time.Instant? = null
        private set

    /** Resolve a bearer token to an agent, or null if unknown. Constant-time over tokens. */
    fun authenticate(token: String?): AgentIdentity? {
        if (token.isNullOrEmpty()) return null
        val map = byToken // read volatile field once
        val expiry = expiries
        var match: AgentIdentity? = null
        var matchedToken: String? = null
        for ((known, identity) in map) {
            if (constantTimeEquals(known, token)) { match = identity; matchedToken = known }
        }
        if (match == null) return null
        val expiresAt = matchedToken?.let { expiry[it] }
        val now = clock()
        if (expiresAt != null && now >= expiresAt) {
            log.info("agent '{}' token refused: expired at {}", match.agentId, expiresAt)
            return null
        }
        lastAuthenticatedAt = now
        return match
    }

    fun byAgentId(agentId: String): AgentIdentity? = agentIds[agentId]

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(); val bb = b.toByteArray()
        var diff = ab.size xor bb.size
        for (i in bb.indices) diff = diff or (ab.getOrElse(i) { 0 }.toInt() xor bb[i].toInt())
        return diff == 0
    }

    private companion object {
        fun buildByToken(agents: List<AgentSpec>): Map<String, AgentIdentity> =
            agents.associate { it.token to it.identity() }

        fun buildExpiries(agents: List<AgentSpec>): Map<String, java.time.Instant?> =
            agents.associate { it.token to it.expiresAt }

        fun buildByAgentId(agents: List<AgentSpec>): Map<String, AgentIdentity> =
            agents.associate { it.agentId to it.identity() }

        fun AgentSpec.identity() = AgentIdentity(agentId, role, Author(name, email, agent = if (userId != null) agentId else null), vaults, requireReview, userId, grantRoles, tools?.toSet(), writePaths?.map { VaultPath.ofOrNull(it)?.value ?: it })
    }
}
