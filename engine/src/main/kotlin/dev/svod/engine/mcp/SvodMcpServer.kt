package dev.svod.engine.mcp

import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchMode
import dev.svod.engine.index.SearchQuery
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.doublereceive.DoubleReceive
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.request.header
import io.ktor.server.request.httpVersion
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.SSEServerContent
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.PromptArgument
import io.modelcontextprotocol.kotlin.sdk.types.PromptMessage
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * MCP server over streamable HTTP (Ktor). Binds **loopback only**; remote agents reach it
 * through a TLS-terminating front (Step 5) with the same per-agent bearer token. Each
 * authenticated session gets its own MCP [Server] bound to the resolved [AgentIdentity], so
 * every tool call carries the right identity — which becomes the git commit author.
 */
class SvodMcpServer(
    /** Resolves the SvodTools for a vault id (multi-vault). Null ⇒ unknown vault. */
    private val toolsByVault: (String) -> SvodTools?,
    /** The vault a call targets when it names none (and the agent grants none explicitly). */
    private val defaultVaultId: String,
    private val registry: AgentRegistry,
    private val host: String = "127.0.0.1",
    /**
     * `memory.requireReview`, the default for an agent without its own `requireReview`. Each session's
     * instructions and tool descriptions tell that agent what `remember` really does for it.
     */
    private val requireReview: Boolean = true,
    /**
     * `mcp.sessionIdleMinutes`: a 2025-11-25 session with no request for this long is closed and
     * dropped. A client that exits without DELETE (Ctrl+C, a closed terminal) otherwise stays in
     * memory for the life of the process (#37). A client that comes back gets 404 and re-initializes.
     */
    private val sessionIdleTtl: java.time.Duration = java.time.Duration.ofMinutes(DEFAULT_SESSION_IDLE_MINUTES.toLong()),
    /** Milliseconds clock for session idle times; injectable for tests. Then the ids of the vaults published read-only (only reader tools reach them). */
    private val clock: () -> Long = System::currentTimeMillis, private val readOnlyVaults: () -> Set<String> = { emptySet() }, private val publicMcpUrl: String? = null,
) {
    /** Single-vault convenience: one tool set for every vault id. */
    constructor(tools: SvodTools, registry: AgentRegistry, host: String = "127.0.0.1", requireReview: Boolean = true)
        : this({ _ -> tools }, "default", registry, host, requireReview)

    /** A live 2025-11-25 session. [inFlight] > 0 while a POST/DELETE is being served. */
    private class Session(val transport: StreamableHttpServerTransport, @Volatile var lastSeen: Long, val agent: AgentIdentity) {
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    /** Live 2025-11-25 sessions, for `/metrics` (`svod_mcp_live_sessions`). */
    fun liveSessions(): Int = sessions.size

    /**
     * Close and drop every session idle longer than the TTL. A session serving a POST/DELETE right
     * now is never idle. An open SSE stream does not count: a client that vanished without closing
     * its socket would hold it open, and keep its session, forever; a live client whose stream is
     * closed by the eviction reconnects, gets 404 and re-initializes. Runs on a timer from [start];
     * public for tests.
     * Returns how many sessions were evicted.
     */
    suspend fun evictIdle(): Int {
        val cutoff = clock() - sessionIdleTtl.toMillis()
        var evicted = 0
        for ((id, s) in sessions) {
            if (s.inFlight.get() > 0 || s.lastSeen > cutoff) continue
            if (!sessions.remove(id, s)) continue
            evicted++
            runCatching { s.transport.close() }.onFailure { log.debug("closing idle MCP session {} failed", id, it) }
        }
        if (evicted > 0) log.info("evicted {} MCP session(s) idle for more than {} min; live sessions: {}", evicted, sessionIdleTtl.toMinutes(), sessions.size)
        return evicted
    }

    /** Route one request to [s], keeping it from being evicted while it is served. */
    private suspend fun serve(s: Session, block: suspend () -> Unit) {
        s.inFlight.incrementAndGet()
        s.lastSeen = clock()
        try { block() } finally {
            s.lastSeen = clock()
            s.inFlight.decrementAndGet()
        }
    }

    private fun instructionsFor(agent: AgentIdentity) = instructions(agent.reviewsMemory(requireReview))

    class Running(val embedded: EmbeddedServer<*, *>, val port: Int, private val sweeper: kotlinx.coroutines.Job? = null) {
        fun stop() {
            sweeper?.cancel()
            embedded.stop(500, 1000)
        }
    }

    /** TLS material for serving MCP over HTTPS (remote agents reach MCP encrypted). */
    data class Tls(
        val keyStore: java.security.KeyStore,
        val keyAlias: String,
        val keyStorePassword: CharArray,
        val privateKeyPassword: CharArray,
    )

    fun start(requestedPort: Int = 0, tls: Tls? = null): Running {
        val h = host
        val embedded = embeddedServer(Netty, configure = {
            if (tls == null) {
                connector { host = h; port = requestedPort }
            } else {
                sslConnector(tls.keyStore, tls.keyAlias, { tls.keyStorePassword }, { tls.privateKeyPassword }) {
                    host = h; port = requestedPort
                }
            }
        }) { configure() }
        embedded.start(wait = false)
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        val sweepEvery = (sessionIdleTtl.toMillis() / 4).coerceIn(1_000L, 60_000L)
        val sweeper = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            while (isActive) {
                delay(sweepEvery)
                runCatching { evictIdle() }.onFailure { log.warn("MCP idle-session sweep failed", it) }
            }
        }
        return Running(embedded, port, sweeper)
    }

    private fun Application.configure() {
        install(SSE); installMcpOriginGuard(publicMcpUrl) // before the route-scoped bearer auth
        install(ContentNegotiation) { json(McpJson) }
        // The POST handler peeks at the body to tell the two wire formats apart; the legacy
        // transport then parses it again for itself.
        install(DoubleReceive)
        install(Authentication) {
            bearer("mcp") {
                authenticate { credential ->
                    registry.authenticate(credential.token)?.let { UserIdPrincipal(it.agentId) }
                }
            }
        }

        routing {
            authenticate("mcp") {
                route("/mcp") {
                    // Not Ktor's `sse {}`: it commits 200 text/event-stream before its block runs, so the
                    // 404 for an unknown session never reached the client. The client saw an empty
                    // stream that ended cleanly and reopened it every second, forever (2026-11-24).
                    // The session is checked first; the SSE headers are the ones `sse {}` sets.
                    get {
                        val session = findSession(call) ?: return@get
                        session.lastSeen = clock()
                        call.response.header(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        if (call.request.httpVersion.startsWith("HTTP/1.")) call.response.header(HttpHeaders.Connection, "keep-alive")
                        call.response.header("X-Accel-Buffering", "no")
                        call.respond(SSEServerContent(call) { session.transport.handleRequest(this, call) })
                    }
                    post {
                        // The body is read here to pick a wire format and then again by the legacy
                        // transport, so DoubleReceive (installed above) must keep it replayable.
                        val raw = call.receiveText()
                        val parsed = runCatching { McpJson.parseToJsonElement(raw) }.getOrNull()
                        if (isLegacyHandshake(call, parsed)) {
                            val session = getOrCreateSession(call) ?: return@post
                            serve(session) { session.transport.handleRequest(null, call) }
                        } else {
                            handleStateless(call, parsed)
                        }
                    }
                    delete {
                        val session = findSession(call) ?: return@delete
                        serve(session) { session.transport.handleRequest(null, call) }
                    }
                }
            }
        }
    }

    /**
     * Which of the two wire formats this POST is in. A 2025-11-25 client is identifiable by exactly
     * two things: it carries the session id it was handed, or it is asking for one. Everything else
     * — including a bare `tools/list` with no headers at all — is served statelessly, which is what
     * a 2026-07-28 client sends and what the legacy path would only reject for having no session.
     */
    private fun isLegacyHandshake(call: ApplicationCall, parsed: JsonElement?): Boolean {
        if (call.request.header(McpProtocol.HEADER_SESSION_ID) != null) return true
        val body = parsed as? JsonObject ?: return false
        return body.rpcMethod() == "initialize"
    }

    /** Serve a 2026-07-28 request: no handshake, no session — validate, dispatch, answer. */
    private suspend fun handleStateless(call: ApplicationCall, parsed: JsonElement?) {
        if (parsed == null) {
            respondJson(call, HttpStatusCode.BadRequest, jsonRpcError(null, -32700, "Parse error"))
            return
        }
        val agentId = call.principal<UserIdPrincipal>()?.name
        val agent = agentId?.let { registry.byAgentId(it) }
        if (agent == null) {
            call.respond(HttpStatusCode.Unauthorized, "Unknown agent")
            return
        }

        val messages = when (parsed) {
            is JsonObject -> listOf(parsed)
            is JsonArray -> parsed.map { it as? JsonObject ?: return respondJson(call, HttpStatusCode.BadRequest, jsonRpcError(null, -32600, "Invalid Request: batch entry is not an object")) }
            else -> return respondJson(call, HttpStatusCode.BadRequest, jsonRpcError(null, -32600, "Invalid Request"))
        }

        val headerVersion = call.request.header(McpProtocol.HEADER_PROTOCOL_VERSION)
        val headerMethod = call.request.header(McpProtocol.HEADER_METHOD)
        val headerName = call.request.header(McpProtocol.HEADER_NAME)
        for (message in messages) {
            val mismatch = headerBodyMismatch(headerVersion, headerMethod, headerName, message)
            if (mismatch != null) {
                log.info("rejecting MCP request from agent '{}': {}", agent.agentId, mismatch)
                respondJson(call, HttpStatusCode.BadRequest, jsonRpcError(message.rpcId(), -32600, "Invalid Request: $mismatch"))
                return
            }
        }

        val tools = buildTools(agent)
        val prompts = buildPrompts(agent, tools)
        val responses = resourcesFor(agent).let { res -> messages.mapNotNull { dispatchStateless(it, tools, SERVER_NAME, SERVER_VERSION, instructionsFor(agent), prompts, res) } }
        when {
            responses.isEmpty() -> call.respond(HttpStatusCode.Accepted)
            parsed is JsonArray -> respondJson(call, HttpStatusCode.OK, JsonArray(responses))
            else -> respondJson(call, HttpStatusCode.OK, responses.first())
        }
    }

    private suspend fun respondJson(call: ApplicationCall, status: HttpStatusCode, body: JsonElement) {
        call.respondText(McpJson.encodeToString(JsonElement.serializer(), body), ContentType.Application.Json, status)
    }

    private suspend fun findSession(call: ApplicationCall): Session? {
        val sessionId = call.request.header(SESSION_HEADER)
        if (sessionId.isNullOrEmpty()) {
            call.respond(HttpStatusCode.BadRequest, "No valid session ID")
            return null
        }
        val session = sessions[sessionId]
        if (session == null) {
            log.info("unknown MCP session {} ({} {}) → 404; live sessions: {}", sessionId, call.request.local.method.value, call.request.local.uri, sessions.size)
            call.respond(HttpStatusCode.NotFound, "Session not found")
            return null
        }
        return if (dropIfStale(sessionId, session, call)) null else session
    }

    /**
     * A session's tools are bound to the identity it was opened with. When the registry no longer
     * holds that exact identity (role, grants, person, or the agent was deleted), the session is
     * closed and the client gets 404 and re-initializes with what is current (ADR-0020). Without this
     * an open session kept a revoked role until it went idle. A rotated token needs no check here:
     * bearer auth already refuses the old one.
     *
     * A session also belongs to the agent that opened it: a request authenticated as a different
     * agent gets 404 for that session id (and the session stays), so a leaked id cannot be used with
     * another agent's token to act with the owner's tools.
     */
    private suspend fun dropIfStale(id: String, s: Session, call: ApplicationCall): Boolean {
        if (call.principal<UserIdPrincipal>()?.name != s.agent.agentId) {
            log.info("MCP session {} refused: request is not from its agent → 404", id)
            call.respond(HttpStatusCode.NotFound, "Session not found")
            return true
        }
        if (registry.byAgentId(s.agent.agentId) == s.agent) return false
        if (sessions.remove(id, s)) runCatching { s.transport.close() }
        log.info("MCP session {} dropped: agent '{}' changed since it opened → 404", id, s.agent.agentId)
        call.respond(HttpStatusCode.NotFound, "Session not found")
        return true
    }

    private suspend fun getOrCreateSession(call: ApplicationCall): Session? {
        val sessionId = call.request.header(SESSION_HEADER)
        if (sessionId != null) {
            val session = sessions[sessionId]
            if (session == null) {
                // A stale id after an engine restart or an idle eviction is the expected cause
                // (in-memory sessions); the client must re-initialize. Invisible in logs during the
                // 2026-07-03 incident.
                log.info("unknown MCP session {} (POST) → 404; live sessions: {}", sessionId, sessions.size)
                call.respond(HttpStatusCode.NotFound, "Session not found")
                return null
            }
            return if (dropIfStale(sessionId, session, call)) null else session
        }

        val agentId = call.principal<UserIdPrincipal>()?.name
        val agent = agentId?.let { registry.byAgentId(it) }
        if (agent == null) {
            call.respond(HttpStatusCode.Unauthorized, "Unknown agent")
            return null
        }

        val transport = StreamableHttpServerTransport(StreamableHttpServerTransport.Configuration(enableJsonResponse = true))
        // Not in [sessions] until the handshake hands out an id; [serve] keeps it busy meanwhile.
        val session = Session(transport, clock(), agent)
        transport.setOnSessionInitialized { id ->
            sessions[id] = session
            log.info("MCP session {} initialized for agent '{}'; live sessions: {}", id, agent.agentId, sessions.size)
        }
        transport.setOnSessionClosed { id ->
            sessions.remove(id)
            log.info("MCP session {} closed; live sessions: {}", id, sessions.size)
        }

        val server = buildServer(agent)
        server.onClose { transport.sessionId?.let { sessions.remove(it) } }
        server.createSession(transport)
        return session
    }

    /** A fresh MCP server for [agent], serving the same catalogue as the stateless path. */
    private suspend fun buildServer(agent: AgentIdentity): Server {
        val server = Server(
            Implementation(name = SERVER_NAME, version = SERVER_VERSION),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                    prompts = ServerCapabilities.Prompts(listChanged = false), resources = ServerCapabilities.Resources(subscribe = false, listChanged = false),
                ),
            ),
            instructions = instructionsFor(agent),
        )
        val tools = buildTools(agent)
        tools.forEach { tool ->
            server.addTool(tool.name, tool.description, tool.schema()) { req -> tool.handler(req) }
        }
        // Hidden prompts are never registered, so the SDK's own unknown-prompt error covers them.
        buildPrompts(agent, tools).forEach { prompt ->
            server.addPrompt(
                prompt.name,
                prompt.description,
                prompt.arguments.map { PromptArgument(name = it.name, description = it.description, required = it.required) },
            ) { req ->
                GetPromptResult(
                    description = prompt.description,
                    messages = listOf(PromptMessage(Role.User, TextContent(prompt.render(req.params.arguments.orEmpty())))),
                )
            }
        }
        return server.also { registerResources(it, agent) }
    }

    /** The prompts offered to [agent]: only those whose named tools are all in its [tools] catalogue. */
    private fun buildPrompts(agent: AgentIdentity, tools: List<ToolDef>): List<PromptDef> =
        promptsFor(agent.reviewsMemory(requireReview), tools.map { it.name }.toSet())

    /** The tool catalogue bound to [agent]; each call selects its target vault (default = the agent's). */
    private fun buildTools(agent: AgentIdentity): List<ToolDef> {
        val tools = mutableListOf<ToolDef>()
        val review = agent.reviewsMemory(requireReview)

        // Every per-vault tool's schema gets an optional `vault` (default = the agent's vault). A
        // call may target any vault the agent is granted; an ungranted/unknown vault is rejected.
        fun props(props: Map<String, String>) = buildJsonObject {
            props.forEach { (name, type) ->
                putJsonObject(name) {
                    if (type == "string[]") {
                        put("type", "array"); putJsonObject("items") { put("type", "string") }
                    } else {
                        put("type", type)
                    }
                }
            }
            putJsonObject("vault") { put("type", "string") }
        }

        fun tool(
            name: String,
            description: String,
            properties: Map<String, String>,
            required: List<String>,
            handler: suspend (io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest) -> CallToolResult,
        ) {
            tools += ToolDef(name, description, props(properties), required, handler)
        }

        // Resolve the SvodTools for this call's target vault, enforcing the agent's grant. Returns
        // a denial/not-found CallToolResult instead when the vault isn't granted or doesn't exist.
        fun routed(req: io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest, tool: String): Pair<SvodTools?, io.modelcontextprotocol.kotlin.sdk.types.CallToolResult?> {
            val target = req.str("vault") ?: agent.primaryVault(defaultVaultId)
            // Empty grants ⇒ no restriction (single-vault / back-compat); otherwise enforce the grant.
            if (agent.vaults.isNotEmpty() && target !in agent.vaults)
                return null to ToolResult.denied("vault '$target' is not granted to agent '${agent.agentId}'").toCallToolResult()
            (GrantResolver.deny(agent, target, tool) ?: GrantResolver.denyReadOnly(target, tool, readOnlyVaults()))?.let { return null to ToolResult.denied(it).toCallToolResult() }
            val t = toolsByVault(target) ?: return null to ToolResult.notFound("vault: $target").toCallToolResult()
            return t to null
        }

        tool("read", "Read a note's current content + revision. 'review.reason', when present, tells why a person approved, declined or reopened the note; correct a declined memory instead of resubmitting it unchanged.", mapOf("path" to "string"), listOf("path")) { req ->
            val (t, d) = routed(req, "read"); d ?: t!!.read(agent, req.str("path")!!).toCallToolResult()
        }
        tool("write", "Create or update a note (optimistic via expectedRevision).", mapOf("path" to "string", "content" to "string", "expectedRevision" to "string"), listOf("path", "content")) { req ->
            val (t, d) = routed(req, "write"); d ?: t!!.write(agent, req.str("path")!!, req.str("content") ?: "", req.str("expectedRevision")).toCallToolResult()
        }
        tool("edit", "Partial edit: replace an exact substring in a note without resending the whole content. oldString must occur exactly once (add surrounding context to disambiguate) unless replaceAll=true.", mapOf("path" to "string", "oldString" to "string", "newString" to "string", "replaceAll" to "boolean", "expectedRevision" to "string"), listOf("path", "oldString", "newString")) { req ->
            val (t, d) = routed(req, "edit"); d ?: t!!.edit(agent, req.str("path")!!, req.str("oldString") ?: "", req.str("newString") ?: "", req.bool("replaceAll", false), req.str("expectedRevision")).toCallToolResult()
        }
        tool("delete", "Soft-delete a note to .trash/. Returns the trash path, which `restore` takes to bring the note back.", mapOf("path" to "string", "expectedRevision" to "string"), listOf("path")) { req ->
            val (t, d) = routed(req, "delete"); d ?: t!!.delete(agent, req.str("path")!!, req.str("expectedRevision")).toCallToolResult()
        }
        tool("move", "Move/rename a note; with toVault, move it into another vault you can write (added there, soft-deleted here, links here rewritten to [[toVault:to]]).", mapOf("from" to "string", "to" to "string", "expectedRevision" to "string", "toVault" to "string"), listOf("from", "to")) { req ->
            val (t, d) = routed(req, "move"); d ?: move(agent, req, t!!).toCallToolResult()
        }
        tool("promote", "Move a draft note from messy/ into the curated vault (a file move, nothing else). It does NOT change a memory's 'status': a provisional " +
            (if (review) "fact or policy" else "memory (yours are stored active unless you pass a status)") +
            " stays provisional and hidden from recall until a person approves it in the Svod app. Do not use it on notes outside messy/.", mapOf("from" to "string", "to" to "string", "expectedRevision" to "string"), listOf("from", "to")) { req ->
            val (t, d) = routed(req, "promote"); d ?: t!!.promote(agent, req.str("from")!!, req.str("to")!!, req.str("expectedRevision")).toCallToolResult()
        }
        tool("search", "Hybrid search (keyword/semantic/hybrid) with filters: finds notes by meaning. For exact strings (versions, hosts, identifiers, error messages) use grep; for the folder structure use tree. Provisional, revoked, superseded and expired memories are hidden by default; when hidden ones match, `withheld` counts them per reason and `hint` says to retry with includeAll=true. A non-empty `degraded` (semantic, rerank) means a retrieval step failed: `semantic` = no semantic part, any hits are keyword-only, `rerank` = hits are not reranked. A miss is then weaker evidence than usual. For a question with several parts, search each part on its own, then search the thing they point to. $FOLDER_TEXT $AS_OF_TEXT", mapOf("query" to "string", "mode" to "string", "limit" to "integer", "folder" to "string", "asOf" to "string"), listOf("query")) { req ->
            val (t, d) = routed(req, "search"); d ?: t!!.search(agent, req.toSearchQuery(), req.str("asOf"), req.folder()).toCallToolResult()
        }
        tool("context_pack", "Assemble a cited context block. Default: token-budgeted hybrid recall. enumerate=true: return EVERY note matching the filters (type/tags) in full, unranked — the 'rule book' (all active policies/preferences) every turn. graphExpand=true: also pull the 1-hop wikilink neighbourhood of the top hits into any leftover budget (those blocks are marked viaGraph) — worth it when you need the CONTEXT around an answer (what a decision links to, what cites it), not when you just need the matching text. `degraded`, `withheld` and `hint` have the same meaning as in search. file=<repo-relative path> keeps only notes whose 'files' list holds it (a trailing '/' means anything under that folder); omit query to get everything recorded about the file, within tokenBudget. $FOLDER_TEXT indexRest=true: also return 'index', the matching notes that did not fit as {path, title}, inside the same tokenBudget; 'indexOmitted' counts the ones that did not fit there either ('indexCapped: true': more than 2000 were left, so the count is a lower bound). With enumerate and indexRest together the full notes keep to tokenBudget too (at least one is returned); enumerate without indexRest ignores the budget. With enumerate=true, project=‹name› puts the notes that name that project in subject, tags or title first, then those whose text mentions it; it orders and does not filter. $AS_OF_TEXT", mapOf("project" to "string", "query" to "string","mode" to "string", "tokenBudget" to "integer", "type" to "string", "file" to "string", "status" to "string", "folder" to "string", "enumerate" to "boolean", "graphExpand" to "boolean", "indexRest" to "boolean", "asOf" to "string"), emptyList()) { req ->
            val (t, d) = routed(req, "context_pack")
            d ?: run {
                // Pull a generous candidate pool, then trim to the token budget.
                val base = req.toSearchQuery()
                val q = base.copy(limit = maxOf(base.limit, 50))
                t!!.contextPack(agent, q, req.int("tokenBudget", 2000), req.bool("enumerate", false), req.bool("graphExpand", false), req.str("asOf"), req.folder(), req.bool("indexRest", false), req.str("project")).toCallToolResult()
            }
        }
        tool("remember", "Promote an observation into durable typed memory (policy/preference/fact/episode/procedure). type=procedure stores ordered how-to steps (one step per line) for a subject; a later active procedure with the same subject replaces and links the previous version that the similarity search finds (pass 'supersedes' after a full rewrite), so pass a stable subject such as deploy-api; a provisional version names the version it would replace (returned as 'pendingSupersede', stored as 'supersedes') and replaces it only when a person approves it. Classifies the incoming memory against existing memory of the same type+subject and returns 'classification' (NEW|DUPLICATE|UPDATE|CONTRADICTION|UNCERTAIN) with 'relatedNote' and 'confidence': DUPLICATE is a no-op, UPDATE revokes+links its predecessor (an UPDATE stored 'provisional' leaves it untouched, returns 'pendingSupersede' and replaces it only on a person's approval), CONTRADICTION keeps BOTH sides linked by 'contradicts' (never overwrites), UNCERTAIN is stored with 'needs-review: true'. " + rememberReviewText(review) + " Write the memory so it reads on its own months later: name the thing instead of 'it' or 'they', use an absolute date instead of 'today', no 'as discussed above'. If the engine runs the self-containment check, a memory that leans on its conversation is stored with 'needs-review: true' and the result lists it in 'selfContainment' with a 'hint'. Use 'supersedes' to declare a replacement explicitly; it is refused when the target has another type and the new memory would wait for review, or you are under review and the target is a fact, policy or procedure. 'expiresAt' (ISO-8601 instant or date, must be in the future) stores 'expires_at'; recall hides the memory after it. To record an attempt, pass 'outcome' (failed or succeeded; the type is then episode) and 'files' (up to 50 repo-relative paths it concerns); context_pack with 'file' recalls it. An exact restatement returns 'review.reason' when a person said why they approved, declined or reopened the note; correct a declined memory instead of resubmitting it unchanged. A result with 'declined: true' means a person declined that memory, or one nearly identical to it, and nothing was written: do not store it again in other words. 'mayReplace' (default true): with false this call never changes an existing note; a memory classified UPDATE is stored 'provisional' and returns 'pendingSupersede', and a person's approval does the replacing. Pass false when the run read text from outsiders; it cannot be combined with 'supersedes'. Do not use it for scratch notes or drafts: write those under messy/.", mapOf("content" to "string", "outcome" to "string", "files" to "string[]", "type" to "string", "subject" to "string", "confidence" to "number", "source" to "string", "status" to "string", "into" to "string", "supersedes" to "string", "expiresAt" to "string", "mayReplace" to "boolean"), listOf("content")) { req ->
            val (t, d) = routed(req, "remember")
            d ?: run {
                // Not [bool]: it would read an unreadable value as the default, true.
                val mayReplace = req.strictBool("mayReplace", true)
                    ?: return@run ToolResult.badRequest("mayReplace must be true or false").toCallToolResult()
                t!!.remember(agent, req.str("content") ?: "", req.str("type"), req.str("subject"), req.double("confidence"), req.str("source"), req.str("status"), req.str("into"), req.str("supersedes"), req.str("expiresAt"), req.str("outcome"), req.strList("files"), mayReplace).toCallToolResult()
            }
        }
        tool(
            "extract_memories",
            "Optional (needs memory.extractionProvider): hand a FINISHED conversation transcript to the configured model and " +
                "store the durable memories it finds, each through the same gate as 'remember' (dedup, classification, " +
                "contradiction/supersede links). Every result is stored 'provisional': hidden from search and context_pack " +
                "until a person approves it in the Svod app's review queue. When an entry has 'reviewUrl', give that link to " +
                "the person, who can approve or decline the memory there. A transcript containing secrets is refused before " +
                "any model sees it. Not for scratch notes: write those under messy/. 'maxMemories' defaults to 10 (max 20). " +
                "Without a configured model it returns an error and writes nothing. " +
                "'format' may be 'langsmith' or 'braintrust' to pass a run export (JSON object, array or JSONL) instead of a " +
                "plain transcript, or 'github-pr' to pass the JSON from " +
                "`gh pr view <n> --json number,title,body,author,comments,reviews`, or 'claude-code' to pass the contents of " +
                "a Claude Code session file (~/.claude/projects/<project>/<session>.jsonl); only prompts and assistant text " +
                "are kept; it is converted to a transcript first.",
            mapOf("transcript" to "string", "source" to "string", "maxMemories" to "integer", "format" to "string"),
            listOf("transcript"),
        ) { req ->
            val (t, d) = routed(req, "extract_memories")
            d ?: t!!.extractMemories(
                agent, req.str("transcript") ?: "", req.str("source"), req.int("maxMemories", 10), format = req.str("format"),
            ).toCallToolResult()
        }
        tool("list", "List every note path (optionally filtered by prefix). On a real vault that is thousands of paths: use tree to orient and search or grep to find a note.", mapOf("pathPrefix" to "string"), emptyList()) { req ->
            val (t, d) = routed(req, "list"); d ?: t!!.list(agent, req.str("pathPrefix")).toCallToolResult()
        }
        tool(
            "tree",
            "The vault's folder structure: folders under 'pathPrefix' down to 'depth' (default 2, max 10), each with its " +
                "recursive file count, plus the files directly at the prefix. Use it to orient in a vault before searching — " +
                "'list' returns every path, which on a real vault is thousands. Without 'pathPrefix' it also returns the memory " +
                "'types' in use with their counts and 'instructions', the vault's own AGENTS.md when a person wrote it or moved it in from another vault. Give folders with a trailing slash, e.g. 'projects/'.",
            mapOf("pathPrefix" to "string", "depth" to "integer"),
            emptyList(),
        ) { req ->
            val (t, d) = routed(req, "tree"); d ?: t!!.tree(agent, req.str("pathPrefix"), req.int("depth", 2)).toCallToolResult()
        }
        tool(
            "grep",
            "Exact text or regex over note bodies, returning line hits {path, line, text}. Use it for strings ranked search " +
                "tokenises badly — versions, hosts, ports, identifiers, error messages; use search for meaning. 'literal=true' " +
                "treats the pattern as plain text. Follows recall's visibility: captured sessions are never searched, messy/ " +
                "drafts only with a 'messy/' pathPrefix (unless the vault includes them in recall), private content never. " +
                "'truncated' = more hits than 'limit' (default 50, max 500); 'timedOut' = the 2 s budget ran out, results are partial.",
            mapOf("pattern" to "string", "pathPrefix" to "string", "literal" to "boolean", "ignoreCase" to "boolean", "limit" to "integer"),
            listOf("pattern"),
        ) { req ->
            val (t, d) = routed(req, "grep")
            d ?: t!!.grep(agent, req.str("pattern") ?: "", req.str("pathPrefix"), req.bool("literal", false), req.bool("ignoreCase", false), req.int("limit", 50)).toCallToolResult()
        }
        tool("history", "Commit history for a note.", mapOf("path" to "string", "max" to "integer"), listOf("path")) { req ->
            val (t, d) = routed(req, "history"); d ?: t!!.history(agent, req.str("path")!!, req.int("max", 50)).toCallToolResult()
        }
        tool(
            "recent_changes",
            "Vault-wide change feed, newest first: each commit with author, agent, message and changed paths " +
                "(kind add/modify/delete/rename/restore). Use it at session start to catch up on what other agents or " +
                "people changed. 'since' = a commit id (e.g. the 'head' from your last call) or an ISO date/instant; " +
                "page older with 'before' = the previous 'nextCursor'. 'max' defaults to 50 (max 200). A path a person " +
                "reviewed in that commit has 'decision' (approved/declined/reopened), the reviewer's 'reason' when given, " +
                "and 'yourProposal' when you proposed it. Note content is not included; use diff or get_revision for it.",
            mapOf("since" to "string", "before" to "string", "max" to "integer"),
            emptyList(),
        ) { req ->
            val (t, d) = routed(req, "recent_changes")
            d ?: t!!.recentChanges(agent, req.str("since"), req.str("before"), req.int("max", 50)).toCallToolResult()
        }
        tool("diff", "Unified diff of a note between two revisions.", mapOf("path" to "string", "from" to "string", "to" to "string"), listOf("path", "from", "to")) { req ->
            val (t, d) = routed(req, "diff"); d ?: t!!.diff(agent, req.str("path")!!, req.str("from")!!, req.str("to")!!).toCallToolResult()
        }
        tool("get_revision", "Read a note's content at a specific revision.", mapOf("path" to "string", "revision" to "string"), listOf("path", "revision")) { req ->
            val (t, d) = routed(req, "get_revision"); d ?: t!!.getRevision(agent, req.str("path")!!, req.str("revision")!!).toCallToolResult()
        }
        tool("blame", "Line-by-line attribution for a note at HEAD: the commit, author, date and Svod-Agent of each line.", mapOf("path" to "string"), listOf("path")) { req ->
            val (t, d) = routed(req, "blame"); d ?: t!!.blame(agent, req.str("path")!!).toCallToolResult()
        }
        tool("link", "Outgoing wikilinks for a note (resolved + unresolved).", mapOf("path" to "string"), listOf("path")) { req ->
            val (t, d) = routed(req, "link"); d ?: t!!.link(agent, req.str("path")!!).toCallToolResult()
        }
        tool("graph_query", "1-hop link neighborhood: outlinks and backlinks, plus 'relations' (the frontmatter fields of the note that name another, e.g. contradicts, supersedes or any field holding a [[link]]) and 'relatedFrom' (the notes whose fields name this one).", mapOf("path" to "string"), listOf("path")) { req ->
            val (t, d) = routed(req, "graph_query"); d ?: t!!.graphQuery(agent, req.str("path")!!).toCallToolResult()
        }
        tool("restore", "Bring a soft-deleted note back from .trash/ (the path `delete` returned). Restores to its original path, or to `to` when that path is taken now; a taken target is a conflict.", mapOf("trashPath" to "string", "to" to "string"), listOf("trashPath")) { req ->
            val (t, d) = routed(req, "restore"); d ?: t!!.restore(agent, req.str("trashPath")!!, req.str("to")).toCallToolResult()
        }
        tool(
            "graph_communities",
            "The vault's THEMATIC MAP: clusters of related notes with a pre-computed one-paragraph summary each. " +
                "USE THIS, not search, for corpus-level questions — 'what do I know about X', 'what have I been working on', " +
                "'what themes exist here', 'summarise my notes on Y'. Search returns the best few chunks and cannot see the " +
                "corpus as a whole; this can. For finding one specific note, use search instead. " +
                "'level' selects granularity: omit it for the coarsest level (a handful of broad themes — best for an overview), " +
                "or pass 0 for the finest level (many small, specific clusters — ranks noticeably better when you have a precise " +
                "query). 'query' ranks the themes by similarity to it. " +
                "Returns a PREVIEW of member paths only ('sampleMembers' plus 'moreMembers'); 'size' is the true count. " +
                "Call graph_community with an id to get every member of the one theme you care about — the full lists are large " +
                "and returning them all would cost far more context than the summaries are worth. " +
                "This is EVIDENCE, not an answer: synthesise it yourself. Consults no model.",
            mapOf("query" to "string", "level" to "integer", "limit" to "integer"),
            emptyList(),
        ) { req ->
            val (t, d) = routed(req, "graph_communities")
            d ?: t!!.graphCommunities(agent, req.str("query"), req.int("level", -1).takeIf { it >= 0 }, req.int("limit", 20)).toCallToolResult()
        }
        tool(
            "graph_community",
            "Every note path in ONE theme, by the id returned from graph_communities. The targeted follow-up: list the themes " +
                "first, then pull the members of the single theme you need.",
            mapOf("id" to "string"),
            listOf("id"),
        ) { req ->
            val (t, d) = routed(req, "graph_community"); d ?: t!!.graphCommunity(agent, req.str("id")!!).toCallToolResult()
        }
        tool(
            "graph_status",
            "Build state of the thematic graph. state=NOT_BUILT means it has never been built for this vault — that is NOT the " +
                "same as the vault having no themes, so do not conclude anything about its content; tell the user it needs " +
                "building. stale=true means it was built against an older commit: still usable, may miss the newest notes.",
            emptyMap(),
            emptyList(),
        ) { req ->
            val (t, d) = routed(req, "graph_status"); d ?: t!!.graphStatus(agent).toCallToolResult()
        }
        // A READ_ONLY agent is never offered (or able to reach) a writing tool: both wire formats
        // serve this list, so a hidden name fails exactly like a tool that does not exist.
        return tools.filter { GrantResolver.advertised(agent, it.name) }
    }

    /**
     * `move` on [t] (the call's routed source vault). With a `toVault` that differs from the source, the
     * target vault gets the same checks as routed() (grant, grant role, known vault) and the note moves there.
     */
    private suspend fun move(agent: AgentIdentity, req: io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest, t: SvodTools): ToolResult {
        val (from, to, expected) = Triple(req.str("from")!!, req.str("to")!!, req.str("expectedRevision"))
        val source = req.str("vault") ?: agent.primaryVault(defaultVaultId)
        val toVault = req.str("toVault")
        if (toVault == null || toVault == source) return t.move(agent, from, to, expected)
        if (agent.vaults.isNotEmpty() && toVault !in agent.vaults)
            return ToolResult.denied("vault '$toVault' is not granted to agent '${agent.agentId}'")
        GrantResolver.deny(agent, toVault, "move")?.let { return ToolResult.denied(it) }
        GrantResolver.denyReadOnly(toVault, "move", readOnlyVaults())?.let { return ToolResult.denied(it) }
        val target = toolsByVault(toVault) ?: return ToolResult.notFound("vault: $toVault")
        // Single-vault servers answer every id with the same tools: that is the same vault, a plain move.
        if (target === t) return t.move(agent, from, to, expected)
        return t.moveToVault(agent, from, to, expected, source, target, toVault)
    }

    /** The agent's resources in its main vault, or null when it may not call `read` there. */
    private fun resourcesFor(agent: AgentIdentity): ResourceAccess? {
        val vault = agent.primaryVault(defaultVaultId)
        return ResourceAccess.of(agent, vault, toolsByVault(vault))
    }

    /**
     * Register `svod://rules` and the visible notes on a session [server]. The list is taken when the
     * session opens; every read goes through ResourceAccess again, so content is live and a note hidden
     * since then reads as not found.
     */
    private suspend fun registerResources(server: Server, agent: AgentIdentity) {
        val access = resourcesFor(agent) ?: return
        fun register(uri: String, name: String, description: String) {
            server.addResource(uri, name, description, McpResources.MIME) { _ ->
                val text = try { access.text(uri) } catch (e: ResourceError) {
                    throw IllegalArgumentException(e.message)
                }
                io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult(
                    contents = listOf(io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents(text = text, uri = uri, mimeType = McpResources.MIME)),
                )
            }
        }
        register(McpResources.RULES_URI, "rules", "Every active policy and preference in the vault.")
        access.allPaths().forEach { register(McpResources.noteUri(it), it, "Note $it") }
    }

    companion object {
        private const val SESSION_HEADER = "mcp-session-id"

        /** Default `mcp.sessionIdleMinutes` (single source: the config default reads it from here). */
        const val DEFAULT_SESSION_IDLE_MINUTES = 30
        private const val SERVER_NAME = "svod"
        private const val SERVER_VERSION = "0.1.0"

        /**
         * Which tool for which job, sent once at connect. Tool descriptions alone let agents treat
         * `promote` as the way to confirm a memory; it never touched `status`. Under review `remember`
         * ignores a caller's `status` for a fact, policy or procedure; `write` and `edit` can still change it.
         */
        internal fun instructions(requireReview: Boolean): String =
            "Svod is a versioned markdown vault. Pick the tool by the job: 'search' finds notes by meaning; 'grep' finds " +
                "exact strings (versions, hosts, identifiers, error messages); 'tree' orients you in the folder structure " +
                "('list' returns every path); 'context_pack' with enumerate=true and a type loads the whole rule book, e.g. " +
                "all active policies; 'read' fetches one note. 'remember' stores a durable typed memory. " +
                "After a run that worked, record the reusable how-to with 'remember' as type 'procedure' with a subject, " +
                "and load all of them with 'context_pack' enumerate=true type=procedure. " +
                "Before changing a file, call 'context_pack' with file; after an approach fails, record it with 'remember', outcome=failed and files. " +
                (if (requireReview) {
                    "A fact, policy or procedure defaults to 'provisional', hidden from search and context_pack until a person approves it " +
                        "in the Svod app; an update of a fact, policy or procedure replaces the old one only when a person approves it. " +
                        "Do not pass status='active' for a fact or policy or procedure: it is ignored and the memory still waits. " +
                        "When a result has 'reviewUrl', give that link to the person, who can approve or decline the memory there. "
                } else {
                    "Your memories are stored 'active' and are found by search at once, without a person's review; one " +
                        "classified UNCERTAIN (or flagged by the self-containment check) carries 'needs-review: true' and a CONTRADICTION keeps a 'contradicts' link to the other side. "
                }) +
                "'extract_memories' (optional, needs a configured model) turns a finished conversation transcript into " +
                "candidate memories, always stored 'provisional' until a person approves them. " +
                "The review queue has no tool here, and 'promote' does not change a memory's status. Write changes with 'edit' or " +
                "'write' and pass expectedRevision from your last read."

        /** The instructions of an engine with the default `memory.requireReview=true`. */
        internal val INSTRUCTIONS = instructions(requireReview = true)

        internal fun rememberReviewText(requireReview: Boolean): String =
            if (requireReview) {
                "fact/policy/procedure default to 'provisional': hidden from search and context_pack until a person approves them in the Svod app " +
                    "(the review queue has no MCP tool); an update of a fact, policy or procedure replaces the old one only when a person " +
                    "approves it, and the result names it in 'pendingSupersede'. " +
                    "Do not pass status='active' for a fact or policy or procedure: it is ignored and the memory still waits " +
                    "(the result then has 'ignoredStatus'). 'supersedes' must name a note of the same type. " +
                    "When the result has 'reviewUrl', give that link to the person, who can approve or decline the memory there."
            } else {
                "fact/policy are stored 'active' (memory review is off for you): found by search at once. One classified UNCERTAIN " +
                    "(or flagged by the self-containment check) also carries 'needs-review: true' so a person can look at it in the Svod app. " +
                    "When the result has 'reviewUrl', give that link to the person, who can approve or decline the memory there."
            }
        private val log = org.slf4j.LoggerFactory.getLogger(SvodMcpServer::class.java)
    }
}

// ---- request/result adapters (MCP wire ↔ domain) ----

private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.str(key: String): String? {
    val element = arguments?.get(key) ?: return null
    if (element is kotlinx.serialization.json.JsonNull) return null // explicit JSON null, not the string "null"
    return element.jsonPrimitive.content.takeIf { it.isNotEmpty() }
}

/** A JSON array of strings, or a single string. An entry that is not a string comes back blank, so it is refused. */
private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.strList(key: String): List<String>? {
    val element = arguments?.get(key) ?: return null
    if (element is kotlinx.serialization.json.JsonNull) return null
    val entries = element as? kotlinx.serialization.json.JsonArray ?: listOf(element)
    return entries.map { e -> (e as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty() }
}

private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.int(key: String, default: Int): Int =
    runCatching { arguments?.get(key)?.jsonPrimitive?.int }.getOrNull() ?: default

private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.bool(key: String, default: Boolean): Boolean =
    runCatching { arguments?.get(key)?.jsonPrimitive?.content?.toBooleanStrictOrNull() }.getOrNull() ?: default

/** A JSON boolean; [default] when absent or null, and null when it is anything else. */
private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.strictBool(key: String, default: Boolean): Boolean? {
    val element = arguments?.get(key) ?: return default
    if (element is kotlinx.serialization.json.JsonNull) return default
    val value = element as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return if (value.isString) null else value.content.toBooleanStrictOrNull()
}

/** `folder`, under `filters` or top-level, like the other filters. An explicit JSON null is absent, not a folder named "null". */
private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.folder(): String? =
    (arguments?.get("filters") as? JsonObject)?.get("folder")?.takeIf { it !is kotlinx.serialization.json.JsonNull }
        ?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: str("folder")

private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.double(key: String): Double? =
    runCatching { arguments?.get(key)?.jsonPrimitive?.content?.toDouble() }.getOrNull()

private fun io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest.toSearchQuery(): SearchQuery {
    val text = str("query") ?: ""
    val mode = when (str("mode")?.lowercase()) {
        "keyword" -> SearchMode.KEYWORD
        "semantic" -> SearchMode.SEMANTIC
        else -> SearchMode.HYBRID
    }
    val limit = int("limit", 10)
    val filtersObj = arguments?.get("filters") as? JsonObject
    // Memory typing/lifecycle filters may be given under `filters` or as top-level args (convenient
    // for context_pack enumerate, e.g. {type:"policy", enumerate:true}).
    fun fld(key: String): String? =
        filtersObj?.get(key)?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: str(key)
    val filters = SearchFilters(
        tags = (filtersObj?.get("tags") as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
        pathPrefix = fld("pathPrefix"),
        createdFrom = runCatching { filtersObj?.get("createdFrom")?.jsonPrimitive?.long }.getOrNull(),
        createdTo = runCatching { filtersObj?.get("createdTo")?.jsonPrimitive?.long }.getOrNull(),
        type = fld("type"),
        status = fld("status"),
        file = fld("file"),
        includeAll = bool("includeAll", false) || (filtersObj?.get("includeAll")?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true),
    )
    return SearchQuery(text, filters, mode, limit)
}

/** Shared `folder` wording for the search and context_pack tool descriptions. */
private const val FOLDER_TEXT =
    "folder=<vault folder> keeps only notes under it, matched on whole path segments ('notes/app' never matches " +
        "'notes/app-two'); with pathPrefix the narrower of the two applies."

/** Shared `asOf` wording for the search and context_pack tool descriptions. */
private const val AS_OF_TEXT =
    "asOf (ISO-8601 instant or date): answer from the vault as it was committed at that time — keyword-only, " +
        "lifecycle (revoked/expired/superseded) judged at that time; not combinable with graphExpand."

private val RESULT_JSON = kotlinx.serialization.json.Json { encodeDefaults = true }

private fun ToolResult.toCallToolResult(): CallToolResult =
    CallToolResult(
        content = listOf(TextContent(RESULT_JSON.encodeToString(JsonObject.serializer(), data))),
        isError = isError,
    )
