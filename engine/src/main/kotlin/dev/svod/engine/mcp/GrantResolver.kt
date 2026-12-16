package dev.svod.engine.mcp

/**
 * Per-grant role enforcement for MCP tools (ADR-0020 Decision 2). The single tool -> required-role
 * table lives here; the only caller is the ADR-0014 resolver `routed()` in [SvodMcpServer]. Inputs
 * are the agent, the target vault id and the tool name, never a note path (NFR-S1).
 */
object GrantResolver {
    val REQUIRED: Map<String, GrantRole> = buildMap {
        listOf(
            "read", "search", "context_pack", "list", "tree", "grep", "history", "diff", "get_revision", "blame", "link",
            "recent_changes", "graph_query", "graph_communities", "graph_community", "graph_status",
        ).forEach { put(it, GrantRole.READER) }
        listOf("write", "edit", "move", "delete", "restore", "remember", "extract_memories").forEach { put(it, GrantRole.WRITER) }
        put("promote", GrantRole.MAINTAINER)
    }

    /** An agent opts in to role enforcement when it is bound to a user or has an explicit `{vault, role}` grant. */
    fun optedIn(agent: AgentIdentity): Boolean = agent.userId != null || agent.grantRoles.isNotEmpty()

    /**
     * Whether [tool] is offered to [agent] in tools/list at all. Only the global READ_ONLY role hides
     * tools: it sees just the READER tools (an unknown tool counts as MAINTAINER, so it stays hidden).
     * Per-vault grants never hide tools, because one token reaches several vaults; [deny] checks those per call.
     * An agent's optional [AgentIdentity.tools] allowlist then hides every tool it does not name. It only
     * removes tools: a listed tool the role does not allow stays hidden, and [deny] still applies to listed ones.
     */
    fun advertised(agent: AgentIdentity, tool: String): Boolean =
        (agent.role != AgentRole.READ_ONLY || REQUIRED[tool] == GrantRole.READER) &&
            (agent.tools == null || tool in agent.tools)

    /** null = allowed; otherwise the denial message. Call after the vault grant itself has passed. */
    fun deny(agent: AgentIdentity, vault: String, tool: String): String? {
        if (!optedIn(agent)) return null
        val grant = agent.grantRoles[vault] ?: GrantRole.WRITER
        val ceiling = if (agent.role == AgentRole.READ_ONLY) GrantRole.READER else GrantRole.MAINTAINER
        val effective = if (grant.ordinal <= ceiling.ordinal) grant else ceiling
        val required = REQUIRED[tool] ?: GrantRole.MAINTAINER
        return if (effective.covers(required)) null
        else "agent '${agent.agentId}' (role ${effective.label} in vault '$vault') may not call '$tool'"
    }

    /** null = allowed; otherwise the denial message for a non-reader tool on a vault published read-only. */
    fun denyReadOnly(vault: String, tool: String, readOnlyVaults: Set<String>): String? {
        if (vault !in readOnlyVaults || REQUIRED[tool] == GrantRole.READER) return null
        return "vault '$vault' is published read-only; '$tool' is not allowed"
    }
}
