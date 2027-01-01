package dev.svod.engine.api

import dev.svod.engine.core.Attribution
import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.events.EventTypes
import dev.svod.engine.events.SvodEvent
import dev.svod.engine.graph.LinkGraph
import dev.svod.engine.graph.LinkResolver
import dev.svod.engine.graph.Relations
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.RecallExclusions
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchMode
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.index.SearchResult
import dev.svod.engine.memory.MemoryClusters
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.MemoryStore
import dev.svod.engine.memory.Proposal
import dev.svod.engine.memory.SESSIONS_PREFIX
import dev.svod.engine.memory.SessionMeta
import dev.svod.engine.memory.SessionNotes
import dev.svod.engine.sync.ConflictStore
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.http.content.staticFiles
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.http.withCharset
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * The UI-facing App API: REST + WebSocket over Ktor. It is the contract surface defined by
 * `contract/openapi.yaml`. Bound to 127.0.0.1 by default (invariant 7), where a request without a
 * key is the trusted local UI; a shared engine (ADR-0019) binds to the network over TLS and every
 * caller presents a personal key that [AppApiAuth] resolves to a [Principal] with per-vault roles.
 *
 * Multi-vault: every per-vault route resolves an optional `?vault=` (default vault when omitted)
 * via the [VaultRouter]. An unknown vault id is a 404. The single-vault convenience constructor
 * preserves the original behavior for tests and simple embeds.
 */
class AppApiServer(
    private val vaults: VaultRouter,
    private val eventBus: EventBus,
    private val config: Config = Config(),
    private val readiness: () -> Boolean = { true },
    /** Per-vault off-site backup; null ⇒ backup unconfigured (POST /backup/now is a graceful no-op). */
    private val backup: dev.svod.engine.sync.BackupService? = null,
    /** Per-vault sync + backup configuration for GET /sync/config; default ⇒ solo, no peers/backup. */
    private val syncConfig: (VaultView) -> SyncConfigDto = { SyncConfigDto(role = "solo") },
    /** Per-vault sync status for the GET /vaults `sync` field; null ⇒ no sync/backup dot. */
    private val vaultStatus: (VaultView) -> SyncStatusDto? = { null },
    /** Run one real reconcile cycle for a synced vault (or join the running one); null ⇒ not a synced vault. */
    private val syncNow: suspend (VaultView) -> dev.svod.engine.sync.SyncEngine.Result? = { null },
    /** Start a cycle without waiting (or join the running one); false ⇒ not a synced vault. */
    private val syncStart: (VaultView) -> Boolean = { false },
    /** Live sync state for GET /sync/status and the async POST /sync/now answer. */
    private val syncRunStatus: (VaultView) -> SyncRunStatusDto = { SyncRunStatusDto(vault = it.id) },
    /** Live: is a filesystem watcher currently running for this (vault, source)? Default false. */
    private val sourceWatching: (VaultView, String) -> Boolean = { _, _ -> false },
    /** Called after a source register/PATCH/remove so the watcher set is reconciled (no restart). */
    private val reconcileSourceWatchers: (VaultView) -> Unit = { },
    /** Runtime embedder control; null ⇒ PUT /embedder & POST /embedder/test return 501. */
    private val embedderControl: EmbedderControl? = null,
    /** Runtime vault creation; null ⇒ POST /vaults returns 501. */
    private val vaultCreator: VaultCreator? = null,
    /** Runtime vault removal; null ⇒ DELETE /vaults/{id} returns 501. */
    private val vaultRemover: VaultRemover? = null,
    /** Runtime agent management; null ⇒ /agents endpoints return 501. */
    private val agentAdmin: AgentAdmin? = null,
    /** Runtime self-update; null ⇒ /update endpoints return 501. */
    private val updateAdmin: UpdateAdmin? = null,
    /** Personal-key principals (ADR-0019); null ⇒ only the local UI can call (a key is always 401). */
    private val users: UserRegistry? = null,
    /** Runtime user management; null ⇒ /users endpoints return 501. */
    private val userAdmin: UserAdmin? = null,
    /** Stores a secret on the engine host for a remote UI; null ⇒ POST /secrets returns 501. */
    private val secrets: SecretSink? = null,
    /** Last use of each personal key (`lastUsedAt` in /users and /me); null ⇒ never reported. */
    private val activity: UserActivity? = null,
    /** Per-request audit of keyed principals; null ⇒ off. */
    private val audit: ApiAuditLog? = null,
    /** Accepts an OIDC ID token as a bearer credential (ADR-0022); null ⇒ off. */
    private val oidc: dev.svod.engine.security.OidcVerifier? = null,
    /** The two-way sync engine of a synced vault, for the sync-age gauges in `/metrics`; null ⇒ not synced. */
    private val syncEngineOf: (VaultView) -> dev.svod.engine.sync.SyncEngine? = { null },
    /** Live MCP sessions for `/metrics`; null ⇒ the gauge is not emitted (no MCP server in this process). */
    private val mcpLiveSessions: (() -> Int)? = null,
    /** Newest successful MCP authentication by any agent since process start, for `/stats`; null ⇒ none yet. */
    private val lastAgentRequestAt: () -> java.time.Instant? = { null },
) {
    private val startedAt: java.time.Instant = java.time.Instant.now()

    /** Back-compat single-vault constructor (one engine/index, optional conflicts + sync status). */
    constructor(
        svod: SvodEngine,
        index: IndexService,
        eventBus: EventBus,
        config: Config = Config(),
        readiness: () -> Boolean = { true },
        conflicts: ConflictStore? = null,
        syncStatus: () -> SyncStatusDto? = { null },
        vaultCreator: VaultCreator? = null,
        vaultRemover: VaultRemover? = null,
    ) : this(SingleVaultRouter(svod, index, conflicts, syncStatus), eventBus, config, readiness, vaultCreator = vaultCreator, vaultRemover = vaultRemover)

    data class Config(
        val host: String = "127.0.0.1",
        /**
         * The App API contract version advertised to clients (the macOS app feature-detects on it).
         * Derived from [ApiCompatibility.CURRENT_CONTRACT_VERSION] rather than repeated as a literal:
         * when this was its own hardcoded string, bumping the contract for 1.12.0 moved the
         * self-update gate to 0.23.0 while `/settings` kept advertising 0.22.0.
         */
        val apiVersion: String = dev.svod.engine.lifecycle.ApiCompatibility.CURRENT_CONTRACT_VERSION,
        val embedderProvider: String = "onnx-local",
        /** Effective embedder model/endpoint for the read-only settings view (null endpoint = in-process). */
        val embedderModel: String = "none",
        val embedderEndpoint: String? = null,
        val uiAuthor: Author = Author("svod-ui", "ui@svod.local"),
        /** When set to a directory, the reference web viewer is served same-origin at `/`. */
        val webViewerPath: String? = null,
        /** A loopback request without a key is the local UI (admin). Off for a shared engine. */
        val localAdmin: Boolean = true,
        /** Serve over HTTPS (Netty) instead of plain HTTP (CIO). */
        val tls: Tls? = null,
        /** `memory.requireReview`, for the read-only settings view. */
        val memoryRequireReview: Boolean = true,
        /** Externally reachable MCP URL for `GET /agents`; null = derive it from the bind address. */
        val publicMcpUrl: String? = null,
        /** Hosted engine: a backup remote given as a Secrets ref must be a `git-remote-…` secret from POST /secrets. */
        val denyPrivateRemotes: Boolean = false,
        /** Serve the viewer packed into the engine at `/` when [webViewerPath] is null. */
        val bundledViewer: Boolean = false,
        /** `memory.separateReviewer`: a person cannot approve what their own agent wrote. */
        val memorySeparateReviewer: Boolean = false,
        /** `memory.approvers`: vault folder -> user ids who, besides admins, may review its memories. */
        val memoryApprovers: Map<String, List<String>> = emptyMap(),
    )

    private val reviewApprovers = dev.svod.engine.memory.ReviewApprovers(config.memoryApprovers)

    /** TLS material for serving the App API over HTTPS (same shape as the MCP server's). */
    data class Tls(
        val keyStore: java.security.KeyStore,
        val keyAlias: String,
        val keyStorePassword: CharArray,
        val privateKeyPassword: CharArray,
    )

    class Running(val embedded: EmbeddedServer<*, *>, val port: Int, private val onStop: () -> Unit = {}) {
        fun stop() { try { embedded.stop(500, 1000) } finally { onStop() } }
    }

    // explicitNulls=false so optional fields (e.g. a file node's `children`) are omitted, not
    // emitted as null — which the contract's non-nullable arrays would reject.
    private val jsonFormat = Json { encodeDefaults = true; explicitNulls = false }
    private val log = org.slf4j.LoggerFactory.getLogger(AppApiServer::class.java)

    fun start(requestedPort: Int = 0): Running {
        eventBus.publish(EventTypes.ENGINE_STATUS) { put("status", "ready") }

        val tls = config.tls
        // CIO cannot serve TLS; Netty (already here for MCP) does. Plain HTTP keeps the CIO path unchanged.
        val embedded: EmbeddedServer<*, *> = if (tls == null) {
            embeddedServer(CIO, host = config.host, port = requestedPort) { module() }
        } else {
            val h = config.host
            embeddedServer(Netty, configure = {
                sslConnector(tls.keyStore, tls.keyAlias, { tls.keyStorePassword }, { tls.privateKeyPassword }) {
                    host = h; port = requestedPort
                }
            }) { module() }
        }
        embedded.start(wait = false)
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        return Running(embedded, port) { linkIndexes.values.forEach { runCatching { it.close() } } }
    }

    /** Resolve the request's target vault (`?vault=`, default when omitted); null ⇒ unknown id. */
    private fun RoutingContext.vault(): VaultView? = vaults.resolve(call.request.queryParameters["vault"])

    private val localPrincipal: Principal get() = Principal.local(config.uiAuthor)

    /** The authenticated caller ([AppApiAuth] sets it on every /api call; the local UI otherwise). */
    /** Set by [AppApiAuth] on every /api call; a route reached without one is a wiring bug, and it fails CLOSED. */
    private fun RoutingContext.principal(): Principal = call.attributes.getOrNull(AppApiAuth.PrincipalKey)
        ?: error("no principal on ${call.request.path()} — AppApiAuth did not run")

    private fun Application.module() {
        install(ContentNegotiation) { json(jsonFormat) }
        install(WebSockets)
        AppApiAuth.install(this, users, config.localAdmin, localPrincipal, { id -> vaults.resolve(id)?.id }, activity, audit, oidc)

        routing {
            get("/health") { call.respond(HealthDto()) }
            get("/ready") {
                val r = readiness()
                val ready = ReadyDto(ready = r, engine = true, index = vaults.resolve(null)!!.index.docCount() >= 0)
                call.respond(if (r) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable, ready)
            }

            // Prometheus scrape endpoint (loopback ops surface). Deliberately OUTSIDE the versioned
            // /api/v1 contract — it is for monitoring, not the UI, so it carries no apiVersion and is
            // not part of contract/openapi.yaml. The JSON /api/v1/metrics remains the UI-facing view.
            get("/metrics") {
                // Vault ids, document counts and queue depths of EVERY vault: open on a single-user
                // engine, an ADMIN key on a shared one (localAdmin=false) — a grant-less key would
                // otherwise read the vault ids the 404 rule hides. /health and /ready carry no vault
                // data and stay open.
                if (!config.localAdmin) {
                    val p = AppApiAuth.authenticate(call, users, false, localPrincipal)
                    if (p == null) return@get call.respond(HttpStatusCode.Unauthorized, ErrorDto("unauthorized", "a personal API key is required for /metrics on a shared engine"))
                    call.attributes.put(AppApiAuth.PrincipalKey, p)   // so the audit line names them
                    if (!p.admin) return@get call.respond(HttpStatusCode.Forbidden, ErrorDto("forbidden", "/metrics describes every vault: engine admin only"))
                }
                call.respondText(prometheusExposition(), ContentType.Text.Plain)
            }

            get("/api/v1/stats") {
                val perVault = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    vaults.all().map { v ->
                        val d = v.engine.diskStats()
                        VaultStatsDto(v.id, d.notes, d.bytes, v.engine.headCommitEpochSeconds()?.let { java.time.Instant.ofEpochSecond(it).toString() })
                    }
                }
                call.respond(StatsDto(
                    version = dev.svod.engine.lifecycle.SvodNode.ENGINE_VERSION,
                    contract = config.apiVersion,
                    startedAt = startedAt.toString(),
                    vaults = perVault,
                    agents = agentAdmin?.list()?.agents?.size ?: 0,
                    lastAgentRequestAt = lastAgentRequestAt()?.toString(),
                ))
            }
            get("/api/v1/vaults") {
                // A person sees only the vaults they have a role in; the row says which role.
                val p = principal()
                call.respond(VaultsDto(vaults.all().filter { p.canRead(it.id) }.map {
                    VaultInfoDto(it.id, it.name, it.id == vaults.defaultId(), vaultStatus(it), role = p.roleLabel(it.id))
                }))
            }
            post("/api/v1/vaults") {
                val creator = vaultCreator ?: return@post call.notImplemented("vault creation")
                val req = call.receive<CreateVaultRequest>()
                try {
                    val v = creator.create(req)
                    // Same row shape as a GET /vaults item (default flag + sync status computed identically).
                    call.respond(HttpStatusCode.Created, VaultInfoDto(v.id, v.name, v.id == vaults.defaultId(), vaultStatus(v)))
                } catch (e: VaultCreator.InvalidRequest) {
                    call.respond(HttpStatusCode.BadRequest, ErrorDto("bad_request", e.message ?: "invalid vault request"))
                } catch (e: VaultCreator.Conflict) {
                    call.respond(HttpStatusCode.Conflict, ErrorDto("conflict", e.message ?: "vault already exists"))
                } catch (e: VaultCreator.NotWritable) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("not_writable", e.message ?: "vault path not writable"))
                }
            }
            delete("/api/v1/vaults/{id}") {
                val remover = vaultRemover ?: return@delete call.notImplemented("vault deletion")
                val id = call.parameters["id"] ?: return@delete call.badRequest("missing vault id")
                val deleteFiles = call.request.queryParameters["deleteFiles"]?.toBooleanStrictOrNull() ?: false
                try {
                    // The engine does the logical removal (lock/handles released) before responding; the
                    // caller disposes of `path` (e.g. moves it to the OS Trash) unless deleteFiles=true.
                    call.respond(remover.delete(id, deleteFiles))
                } catch (e: VaultRemover.UnknownVault) {
                    call.notFound(e.message ?: "unknown vault")
                } catch (e: VaultRemover.Conflict) {
                    call.respond(HttpStatusCode.Conflict, ErrorDto("conflict", e.message ?: "vault cannot be deleted"))
                }
            }

            get("/api/v1/agents") {
                val admin = agentAdmin ?: return@get call.notImplemented("agent management")
                val view = admin.list()
                val effectiveHost = if (config.host == "0.0.0.0") "127.0.0.1" else config.host
                val mcpUrl = config.publicMcpUrl ?: "http://$effectiveHost:${view.mcpPort}"
                call.respond(AgentsDto(view.agents.map { it.toDto() }, view.mcpPort, mcpUrl))
            }
            post("/api/v1/agents") {
                val admin = agentAdmin ?: return@post call.notImplemented("agent management")
                val req = call.receive<CreateAgentRequest>()
                try {
                    call.respond(HttpStatusCode.Created, admin.create(req).toDto())
                } catch (e: AgentAdmin.InvalidRequest) {
                    call.badRequest(e.message ?: "invalid agent request")
                } catch (e: AgentAdmin.Conflict) {
                    call.respond(HttpStatusCode.Conflict, ErrorDto("conflict", e.message ?: "agent already exists"))
                } catch (e: AgentAdmin.NotARef) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("not_a_ref", e.message ?: "tokenRef must be a Secrets ref"))
                }
            }
            put("/api/v1/agents/{id}") {
                val admin = agentAdmin ?: return@put call.notImplemented("agent management")
                val id = call.parameters["id"] ?: return@put call.badRequest("missing agent id")
                val req = call.receive<UpdateAgentRequest>()
                try {
                    call.respond(admin.update(id, req).toDto())
                } catch (e: AgentAdmin.UnknownAgent) {
                    call.notFound(e.message ?: "unknown agent")
                } catch (e: AgentAdmin.InvalidRequest) {
                    call.badRequest(e.message ?: "invalid agent request")
                } catch (e: AgentAdmin.NotARef) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("not_a_ref", e.message ?: "tokenRef must be a Secrets ref"))
                }
            }
            delete("/api/v1/agents/{id}") {
                val admin = agentAdmin ?: return@delete call.notImplemented("agent management")
                val id = call.parameters["id"] ?: return@delete call.badRequest("missing agent id")
                try {
                    admin.delete(id)
                    call.respond(kotlinx.serialization.json.buildJsonObject { put("agentId", id) })
                } catch (e: AgentAdmin.UnknownAgent) {
                    call.notFound(e.message ?: "unknown agent")
                }
            }

            // ---- People (ADR-0019): who may reach this engine, with which role per vault ----

            get("/api/v1/me") {
                val p = principal()
                call.respond(MeDto(p.userId, p.author.name, p.admin, p.local, p.grants.map { (v, r) -> VaultGrantDto(v, r.name.lowercase()) },
                    lastUsedAt = if (p.local) null else activity?.lastUsedIso(p.userId)))
            }
            get("/api/v1/users") {
                val admin = userAdmin ?: return@get call.notImplemented("user management")
                call.respond(UsersDto(admin.list().map { it.toDto() }))
            }
            post("/api/v1/users") {
                val admin = userAdmin ?: return@post call.notImplemented("user management")
                val req = call.receive<CreateUserRequest>()
                try {
                    val created = admin.create(req)
                    call.respond(HttpStatusCode.Created, CreatedUserDto(created.user.toDto(), created.key))
                } catch (e: UserAdmin.InvalidRequest) {
                    call.badRequest(e.message ?: "invalid user request")
                } catch (e: UserAdmin.Conflict) {
                    call.respond(HttpStatusCode.Conflict, ErrorDto("conflict", e.message ?: "user already exists"))
                }
            }
            put("/api/v1/users/{id}") {
                val admin = userAdmin ?: return@put call.notImplemented("user management")
                val id = call.parameters["id"] ?: return@put call.badRequest("missing user id")
                val req = call.receive<UpdateUserRequest>()
                try {
                    call.respond(admin.update(id, req).toDto())
                } catch (e: UserAdmin.UnknownUser) {
                    call.notFound(e.message ?: "unknown user")
                } catch (e: UserAdmin.InvalidRequest) {
                    call.badRequest(e.message ?: "invalid user request")
                }
            }
            delete("/api/v1/users/{id}") {
                val admin = userAdmin ?: return@delete call.notImplemented("user management")
                val id = call.parameters["id"] ?: return@delete call.badRequest("missing user id")
                try {
                    admin.delete(id)
                    call.respond(buildJsonObject { put("userId", id) })
                } catch (e: UserAdmin.UnknownUser) {
                    call.notFound(e.message ?: "unknown user")
                }
            }
            post("/api/v1/users/{id}/key") {
                val admin = userAdmin ?: return@post call.notImplemented("user management")
                val id = call.parameters["id"] ?: return@post call.badRequest("missing user id")
                try {
                    call.respond(RotatedKeyDto(id, admin.rotateKey(id)))
                } catch (e: UserAdmin.UnknownUser) {
                    call.notFound(e.message ?: "unknown user")
                }
            }
            post("/api/v1/secrets") {
                val sink = secrets ?: return@post call.notImplemented("secret storage")
                val req = call.receive<CreateSecretRequest>()
                try {
                    call.respond(HttpStatusCode.Created, SecretRefDto(sink.store(req.name, req.value)))
                } catch (e: SecretSink.InvalidName) {
                    call.badRequest(e.message ?: "invalid secret")
                }
            }

            get("/api/v1/update/check") {
                val admin = updateAdmin ?: return@get call.notImplemented("update")
                call.respond(admin.check())
            }
            post("/api/v1/update/apply") {
                val admin = updateAdmin ?: return@post call.notImplemented("update")
                try {
                    call.respond(HttpStatusCode.Accepted, admin.apply())
                } catch (e: UpdateAdmin.NotApplicable) {
                    call.respond(HttpStatusCode.Conflict, ErrorDto("conflict", e.message ?: ""))
                } catch (e: UpdateAdmin.NotSupported) {
                    call.respond(HttpStatusCode.NotImplemented, ErrorDto("not_implemented", e.message ?: "update is not available"))
                }
            }

            get("/api/v1/tree") {
                val vc = vault() ?: return@get call.notFound("vault")
                call.respond(buildTree(vc.engine.list(), types = vc.index.noteTypes()))
            }

            // The soft-deleted files, as a tree rooted at the vault with the `.trash/` prefix kept on every path.
            get("/api/v1/trash") {
                val vc = vault() ?: return@get call.notFound("vault")
                val trash = vc.engine.listTrash()
                call.respond(buildTree(trash.map { it.path }, trash.associateBy { it.path }))
            }

            get("/api/v1/file") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val f = vc.engine.read(path) ?: return@get call.notFound(path)
                val (created, modified) = vc.engine.attribution(path)
                fun Attribution.dto() = AttributionDto(name, email, agent)
                call.respond(FileContentDto(f.path, f.revision, f.text, created?.dto(), modified?.dto(), recallExclusions(vc, f.path, f.text)))
            }
            put("/api/v1/file") {
                val vc = vault() ?: return@put call.notFound("vault")
                val path = call.path() ?: return@put call.badRequest("missing path")
                val body = call.receive<WriteRequestDto>()
                respondOutcome(vc, vc.engine.write(path, body.content, body.expectedRevision, principal().author), "write")
            }
            delete("/api/v1/file") {
                val vc = vault() ?: return@delete call.notFound("vault")
                val path = call.path() ?: return@delete call.badRequest("missing path")
                val rev = call.request.queryParameters["expectedRevision"]
                // A path under .trash/ is a hard purge, for vault admins only; anything else soft-deletes as before.
                if (path.replace('\\', '/').trimStart('/').startsWith(".trash/")) {
                    if (!principal().admin) return@delete call.respond(HttpStatusCode.Forbidden, ErrorDto("forbidden", "purging from the trash requires an admin"))
                    val purged = try { vc.engine.purge(path, rev, principal().author) } catch (e: IllegalArgumentException) {
                        return@delete call.badRequest(e.message ?: "invalid path")
                    }
                    return@delete respondOutcome(vc, purged, "purge")
                }
                respondOutcome(vc, vc.engine.delete(path, rev, principal().author), "delete")
            }

            post("/api/v1/file/move") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<MoveRequestDto>()
                if (req.toVault != null && req.toVault != vc.id) {
                    // Into another vault: added there, soft-deleted here, links here rewritten to [[toVault:to]].
                    // Two attributed commits (not atomic across repos); a failed source step soft-deletes the copy.
                    val p = principal()
                    val tv = vaults.resolve(req.toVault)?.takeIf { p.canRead(it.id) } ?: return@post call.notFound("vault")
                    if (!p.canWrite(tv.id)) {
                        return@post call.respond(HttpStatusCode.Forbidden, ErrorDto("forbidden", "no write access to vault '${tv.id}'"))
                    }
                    // CrossVaultMove reads and checks the source itself and moves exactly the bytes it checked
                    // (null content = the source's own text; binaries are copied as bytes).
                    val r = dev.svod.engine.core.CrossVaultMove.apply(
                        vc.engine, tv.engine, tv.id, req.from, req.to, null, req.expectedRevision, p.author,
                    )
                    when (val o = r.outcome) {
                        is WriteOutcome.Success -> {
                            publishCommit(tv, o, "move", p.author)
                            // Success means the source matched expectedRevision, so it is the moved blob's revision.
                            publishCommit(vc, WriteOutcome.Success(r.sourceTrashPath!!, req.expectedRevision!!, r.sourceCommit!!), "move", p.author)
                            // Qualified [[source:from]] links in the other vaults now point at the note in its new vault (D7, best-effort).
                            if (vaults.ids().size > 1) runCatching { crossVaultRelink(vc.id, req.from, req.to, p, tv.id) }
                            call.respond(MoveResultDto(o.path, o.revision, o.commit, r.rewrittenBacklinks, tv.id, r.sourceTrashPath))
                        }
                        is WriteOutcome.Conflict -> {
                            publishConflict(if (r.failedInTarget) tv else vc, o.path)
                            call.respond(HttpStatusCode.Conflict, o.toConflictDto())
                        }
                        is WriteOutcome.NotFound -> call.notFound(o.path)
                        is WriteOutcome.Blocked -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", o.findings.joinToString(", ")))
                    }
                    return@post
                }
                val moved = vc.engine.moveWithLinks(req.from, req.to, req.expectedRevision, principal().author)
                when (val o = moved.outcome) {
                    is WriteOutcome.Success -> {
                        publishCommit(vc, o, "move", principal().author)
                        // Cross-vault link integrity (D7): rewrite qualified [[vault:note]] backlinks
                        // living in OTHER vaults. Best-effort, per-repo commits — never atomic across
                        // repos, never loses data (the move already stands; a failed rewrite just
                        // leaves a stale link that surfaces as a cross-vault backlink to fix).
                        if (vaults.ids().size > 1) runCatching { crossVaultRelink(vc.id, req.from, req.to, principal()) }
                        call.respond(MoveResultDto(o.path, o.revision, o.commit, moved.rewrittenBacklinks))
                    }
                    is WriteOutcome.Conflict -> { publishConflict(vc, o.path); call.respond(HttpStatusCode.Conflict, o.toConflictDto()) }
                    is WriteOutcome.NotFound -> call.notFound(o.path)
                    is WriteOutcome.Blocked -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", o.findings.joinToString(", ")))
                }
            }

            post("/api/v1/file/restore") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<RestoreRequestDto>()
                respondOutcome(vc, vc.engine.restore(req.trashPath, req.to, principal().author), "restore")
            }

            post("/api/v1/file/revert") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<RevertRequestDto>()
                if (req.path.isBlank()) return@post call.badRequest("missing path")
                if (req.revision.isBlank()) return@post call.badRequest("missing revision")
                // An invalid path (`../x`, `.git/…`, `.trash/…`) is the documented 400, not an unhandled 500.
                val outcome = try {
                    vc.engine.revertTo(req.path, req.revision, req.expectedRevision, principal().author)
                } catch (e: IllegalArgumentException) {
                    return@post call.badRequest(e.message ?: "invalid path")
                }
                respondOutcome(vc, outcome, "revert")
            }

            get("/api/v1/file/history") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val max = call.request.queryParameters["max"]?.toIntOrNull() ?: 100
                call.respond(HistoryDto(vc.engine.history(path, max).map { CommitInfoDto(it.commit, it.authorName, it.authorEmail, it.epochSeconds, it.message, it.agent) }))
            }
            get("/api/v1/file/blame") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val lines = vc.engine.blame(path) ?: return@get call.notFound(path)
                call.respond(FileBlameDto(dev.svod.engine.core.VaultPath.of(path).value, lines.map { BlameLineDto(it.line, it.text, it.commit, it.authorName, it.authorEmail, it.epochSeconds, it.agent) }))
            }
            get("/api/v1/changes") {
                val vc = vault() ?: return@get call.notFound("vault")
                val q = call.request.queryParameters
                val max = q["max"]?.toIntOrNull() ?: 50
                val page = try {
                    vc.engine.changes(q["since"], q["before"], max)
                } catch (e: IllegalArgumentException) {
                    return@get call.badRequest(e.message ?: "invalid since/before")
                }
                call.respond(ChangesDto(page.head, page.changes.map { c ->
                    ChangeEntryDto(
                        c.commit, c.authorName, c.authorEmail, c.epochSeconds, c.message, c.agent,
                        c.paths.map { PathChangeDto(it.path, it.kind.name.lowercase(), it.oldPath) }, c.pathCount, c.pathsTruncated,
                    )
                }, page.nextCursor))
            }
            get("/api/v1/file/diff") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val from = call.request.queryParameters["from"] ?: return@get call.badRequest("missing from")
                val to = call.request.queryParameters["to"] ?: return@get call.badRequest("missing to")
                try {
                    call.respond(DiffResultDto(path, from, to, vc.engine.diff(path, from, to)))
                } catch (e: IllegalArgumentException) {
                    call.badRequest(e.message ?: "invalid revision")
                }
            }
            get("/api/v1/file/revision") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val rev = call.request.queryParameters["revision"] ?: return@get call.badRequest("missing revision")
                val f = vc.engine.getRevision(path, rev) ?: return@get call.notFound("$path@$rev")
                call.respond(FileContentDto(f.path, f.revision, f.text))
            }
            get("/api/v1/file/links") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.path() ?: return@get call.badRequest("missing path")
                val g = graph(vc)
                // Cross-vault backlinks (qualified [[vault:note]] from other vaults) come from the
                // federated graph; local backlinks stay as bare paths for back-compat.
                // …and only from vaults the caller may read: a backlink is a note path from that vault.
                val p = principal()
                val cross = if (vaults.ids().size > 1)
                    federated().backlinks(vc.id, path).filter { !it.startsWith("${vc.id}:") && p.canRead(it.substringBefore(':')) }
                else emptyList()
                call.respond(FileLinksDto(
                    path = path,
                    outlinks = g.outlinks(path).map { OutlinkDto(it.target, it.resolvedPath) },
                    backlinks = g.backlinks(path),
                    unresolved = g.unresolved(path),
                    crossVaultBacklinks = cross,
                    relations = g.relations(path).map { RelationDto(it.relation, it.target, it.resolvedPath) },
                    relatedFrom = g.relatedFrom(path).map { RelatedFromDto(it.relation, it.path) },
                ))
            }

            get("/api/v1/search") {
                val vc = vault() ?: return@get call.notFound("vault")
                val mode = when (call.request.queryParameters["mode"]?.lowercase()) {
                    "keyword" -> SearchMode.KEYWORD; "semantic" -> SearchMode.SEMANTIC; else -> SearchMode.HYBRID
                }
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 10
                val filters = SearchFilters(
                    tags = call.request.queryParameters.getAll("tags") ?: emptyList(),
                    pathPrefix = call.request.queryParameters["pathPrefix"],
                    type = call.request.queryParameters["type"]?.takeIf { it.isNotBlank() },
                    status = call.request.queryParameters["status"]?.takeIf { it.isNotBlank() },
                    includeAll = call.request.queryParameters["includeAll"]?.equals("true", ignoreCase = true) == true,
                )
                // `q` is optional when a filter is present: a filter-only query browses by tag/prefix
                // (every note carrying the tag). With neither a query nor a filter there's nothing to do.
                val q = call.request.queryParameters["q"] ?: ""
                if (q.isBlank() && filters.isEmpty) return@get call.badRequest("provide q or a filter (e.g. tags)")
                val across = call.request.queryParameters["across"]?.equals("true", ignoreCase = true) == true
                if (across) {
                    // Federated: query every vault, tag each hit with its vault, merge by score.
                    val hits = ArrayList<SearchHitDto>()
                    val degraded = HashSet<String>()
                    val withheld = HashMap<String, Int>()
                    val p = principal()
                    for (v in vaults.all()) {
                        if (!p.canRead(v.id)) continue
                        val r = v.index.search(SearchQuery(q, filters, mode, limit))
                        degraded.addAll(r.degraded)
                        r.withheld.forEach { (reason, n) -> withheld.merge(reason, n, Int::plus) }
                        r.hits.forEach { hits.add(SearchHitDto(it.path, it.heading, it.snippet, it.score, it.matchedKeyword, it.matchedSemantic, it.tags, v.id, dev.svod.engine.index.estimateTokens(it.snippet))) }
                    }
                    hits.sortByDescending { it.score }
                    val order = listOf(SearchResult.SEMANTIC, SearchResult.RERANK)
                    val withheldOrdered = SearchResult.WITHHELD_REASONS.mapNotNull { r -> withheld[r]?.let { r to it } }.toMap()
                    call.respond(SearchResultDto(mode.name, hits.take(limit), order.filter { it in degraded }, withheldOrdered.takeIf { it.isNotEmpty() }))
                } else {
                    val result = vc.index.search(SearchQuery(q, filters, mode, limit))
                    call.respond(SearchResultDto(result.mode.name, result.hits.map {
                        SearchHitDto(it.path, it.heading, it.snippet, it.score, it.matchedKeyword, it.matchedSemantic, it.tags, vc.id, dev.svod.engine.index.estimateTokens(it.snippet))
                    }, result.degraded, result.withheld.takeIf { it.isNotEmpty() }))
                }
            }

            get("/api/v1/graph") {
                val vc = vault() ?: return@get call.notFound("vault")
                val g = graph(vc)
                call.respond(GraphDto(
                    nodes = g.nodePaths().map { GraphNodeDto(it, it) },
                    edges = g.edges().map { GraphEdgeDto(it.first, it.second) },
                    unresolved = g.unresolvedEdges().map { GraphEdgeDto(it.first, it.second) },
                ))
            }
            // Derived thematic graph (Ниво 2). Separate from /api/v1/graph, which stays the raw
            // wikilink graph the UI already renders — these are additive routes, not a replacement.
            get("/api/v1/graph/communities") {
                val vc = vault() ?: return@get call.notFound("vault")
                val g = vc.graph
                    ?: return@get call.respond(GraphCommunitiesDto(state = "NOT_BUILT", stale = false, communities = emptyList()))
                val query = call.request.queryParameters["query"]?.takeIf { it.isNotBlank() }
                val level = call.request.queryParameters["level"]?.toIntOrNull()
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
                // Default `full` for back-compat: app v0.2.16 shipped against 0.24.0 and reads
                // `members`. New callers should ask for `sample` — the full lists dominate the
                // payload (~97% of it on a 3k-note vault) and are rarely all needed at once.
                val members = call.request.queryParameters["members"] ?: "full"
                val status = g.status()
                call.respond(GraphCommunitiesDto(
                    state = status.state,
                    stale = status.stale,
                    communities = g.communities(query, level, limit.coerceIn(1, 200)).map { c ->
                        val shown = when (members.lowercase()) {
                            "none" -> emptyList()
                            "sample" -> c.members.take(dev.svod.engine.graphrag.MEMBER_SAMPLE)
                            else -> c.members
                        }
                        GraphCommunityDto(c.id, c.level, c.title, c.summary, c.size, shown, c.addedSinceSummary)
                    },
                ))
            }
            get("/api/v1/graph/community") {
                val vc = vault() ?: return@get call.notFound("vault")
                val id = call.request.queryParameters["id"]
                    ?: return@get call.respond(HttpStatusCode.BadRequest, ErrorDto("bad_request", "id is required"))
                val c = vc.graph?.community(id) ?: return@get call.notFound("community $id")
                call.respond(GraphCommunityDto(c.id, c.level, c.title, c.summary, c.size, c.members, c.addedSinceSummary))
            }
            get("/api/v1/graph/status") {
                val vc = vault() ?: return@get call.notFound("vault")
                call.respond(vc.graph?.status() ?: dev.svod.engine.graphrag.GraphStatus(state = "NOT_BUILT", enabled = false))
            }
            post("/api/v1/graph/rebuild") {
                val vc = vault() ?: return@post call.notFound("vault")
                val g = vc.graph
                    ?: return@post call.respond(HttpStatusCode.Conflict, ErrorDto("graph_disabled", "the graph feature is not enabled for this vault"))
                if (!g.rebuild()) {
                    return@post call.respond(HttpStatusCode.Conflict, ErrorDto("graph_busy", "a build is already running, or the feature is disabled"))
                }
                call.respond(HttpStatusCode.Accepted, g.status())
            }

            get("/api/v1/tags") {
                val vc = vault() ?: return@get call.notFound("vault")
                call.respond(TagsDto(tags(vc)))
            }

            get("/api/v1/settings") {
                val vc = vault() ?: return@get call.notFound("vault")
                val emb = embedderInfo(vc)
                // Server paths and endpoints are the admin's; a member gets the fields, empty.
                val admin = principal().admin
                call.respond(SettingsDto(
                    vaultPath = if (admin) vc.engine.root.toString() else "",
                    apiVersion = config.apiVersion,
                    embedderProvider = emb.provider,
                    embedderModel = vc.index.indexedModel() ?: emb.model,
                    embedderDim = emb.dimension,
                    host = if (admin) config.host else "",
                    embedder = if (admin) emb else emb.copy(endpoint = null),
                    reranker = vc.index.rerankerInfo().let { RerankerInfoDto(it.provider, it.model, it.active) },
                    memory = MemorySettingsDto(requireReview = config.memoryRequireReview),
                ))
            }
            get("/api/v1/index/status") {
                val vc = vault() ?: return@get call.notFound("vault")
                call.respond(indexStatus(vc))
            }
            put("/api/v1/embedder") {
                val vc = vault() ?: return@put call.notFound("vault")
                val control = embedderControl ?: return@put call.notImplemented("embedder control")
                val req = call.receive<EmbedderRequestDto>()
                try {
                    val d = control.apply(vc.id, req.toSpec())
                    call.respond(EmbedderInfoDto(d.provider, d.model, d.endpoint, d.dimension))
                } catch (e: EmbedderControl.InvalidSpec) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("invalid_embedder", e.message ?: "invalid embedder spec"))
                } catch (e: Exception) {
                    // building a remote embedder probes the endpoint; an unreachable endpoint is a 409.
                    call.respond(HttpStatusCode.Conflict, ErrorDto("embedder_unavailable", dev.svod.engine.lifecycle.EmbedderController.describe(e)))
                }
            }
            post("/api/v1/embedder/test") {
                val vc = vault() ?: return@post call.notFound("vault")
                val control = embedderControl ?: return@post call.notImplemented("embedder control")
                val req = call.receive<EmbedderRequestDto>()
                val r = control.test(vc.id, req.toSpec())
                call.respond(EmbedderTestResultDto(r.ok, r.dimension, r.latencyMs, r.error?.let { dev.svod.engine.sync.RemoteGuard.scrubText(it) }))
            }
            post("/api/v1/embedder/models") {
                val vc = vault() ?: return@post call.notFound("vault")
                val control = embedderControl ?: return@post call.notImplemented("embedder control")
                val req = call.receive<EmbedderRequestDto>()
                try {
                    val r = control.models(vc.id, req.toSpec())
                    call.respond(EmbedderModelsDto(r.provider, r.models.map { EmbedderModelOptionDto(it.id, it.dimension) }))
                } catch (e: EmbedderControl.InvalidSpec) {
                    // A raw API key (not a Secrets ref) or an unknown provider is the only 4xx here; an
                    // unreachable endpoint returns 200 with an empty list (the controller swallows it).
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("invalid_embedder", e.message ?: "invalid embedder spec"))
                }
            }
            post("/api/v1/index/reembed") {
                val vc = vault() ?: return@post call.notFound("vault")
                vc.index.reembed()
                call.respond(indexStatus(vc))
            }
            post("/api/v1/index/pause") {
                val vc = vault() ?: return@post call.notFound("vault")
                vc.index.pause()
                call.respond(indexStatus(vc))
            }
            post("/api/v1/index/resume") {
                val vc = vault() ?: return@post call.notFound("vault")
                vc.index.resume()
                call.respond(indexStatus(vc))
            }
            get("/api/v1/conflicts") {
                val vc = vault() ?: return@get call.notFound("vault")
                val entries = vc.conflicts?.all()?.map {
                    ConflictEntryDto(it.path, it.reasons, it.base, it.ours, it.theirs, it.ts, it.quarantined)
                } ?: emptyList()
                call.respond(ConflictsDto(entries))
            }
            // Engine-admin only (ADMIN_ROUTES); read-only: never creates, writes or truncates the trail.
            get("/api/v1/audit") {
                val vc = vault() ?: return@get call.notFound("vault")
                val q = call.request.queryParameters
                val agent = q["agent"]?.trim()?.takeIf { it.isNotEmpty() }
                val outcomes = q["outcome"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
                val since = q["since"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    raw.toLongOrNull() ?: runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()
                        ?: return@get call.badRequest("since must be an ISO-8601 instant or epoch milliseconds")
                }
                val before = q["before"]?.let { raw ->
                    raw.trim().toLongOrNull() ?: return@get call.badRequest("before must be an integer seq")
                }
                val limit = q["limit"]?.let { raw ->
                    raw.trim().toIntOrNull()?.takeIf { it in 1..500 } ?: return@get call.badRequest("limit must be between 1 and 500")
                } ?: 100
                val page = dev.svod.engine.mcp.AuditLog.query(
                    dev.svod.engine.mcp.AuditLog.fileFor(vc.engine.root), agent, outcomes, since, before, limit,
                )
                call.respond(AuditPageDto(
                    page.entries.map {
                        AuditEntryDto(it.seq, java.time.Instant.ofEpochMilli(it.ts).toString(), it.ts, it.agentId, it.tool,
                            it.outcome, it.path, it.target, it.revision, it.detail, it.paths)
                    },
                    page.total, page.skipped, page.nextBefore,
                ))
            }
            // Engine-admin only (ADMIN_ROUTES); read-only. The note need not exist: a deleted note's trail stays readable.
            get("/api/v1/audit/recalls") {
                val vc = vault() ?: return@get call.notFound("vault")
                val path = call.request.queryParameters["path"]?.let { dev.svod.engine.core.VaultPath.ofOrNull(it)?.value }
                    ?: return@get call.badRequest("path must be a vault-relative note path")
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    dev.svod.engine.mcp.AuditLog.recalls(dev.svod.engine.mcp.AuditLog.fileFor(vc.engine.root), path)
                }
                fun at(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString()
                call.respond(RecallTrailDto(
                    path,
                    r.agents.map { RecallAgentDto(it.agentId, at(it.firstTs), at(it.lastTs), it.count) },
                    r.recordedSince?.let(::at),
                    r.skipped,
                ))
            }
            // Engine-admin only (ADMIN_ROUTES); read-only: VaultLint writes nothing to the vault.
            get("/api/v1/lint") {
                val vc = vault() ?: return@get call.notFound("vault")
                val q = call.request.queryParameters
                val staleDays = q["staleDays"]?.let { raw ->
                    raw.trim().toIntOrNull()?.takeIf { it > 0 } ?: return@get call.badRequest("staleDays must be a positive whole number")
                } ?: 180
                val reviewDays = q["reviewDays"]?.let { raw ->
                    raw.trim().toIntOrNull()?.takeIf { it > 0 } ?: return@get call.badRequest("reviewDays must be a positive whole number")
                } ?: dev.svod.engine.memory.VaultLint.DEFAULT_REVIEW_DAYS
                val findings = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    dev.svod.engine.memory.VaultLint.run(vc.engine, staleDays, reviewDays = reviewDays)
                }
                call.respond(lintReportDto(findings, staleDays, reviewDays))
            }
            post("/api/v1/conflicts/resolve") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<ResolveConflictRequestDto>()
                val store = vc.conflicts ?: return@post call.notFound(req.path)
                when (req.resolution) {
                    "content" -> {
                        val content = req.content ?: return@post call.badRequest("content is required for resolution=content")
                        // The resolution is committed through the single writer like any other write; on
                        // success we clear the surfaced conflict. Default guard is the current on-disk
                        // revision, so a change landing after the client resolved still yields 409 rather
                        // than a silent overwrite (invariant 4); a client may pin its own expectedRevision.
                        val expected = req.expectedRevision ?: vc.engine.read(req.path)?.revision
                        when (val o = vc.engine.write(req.path, content, expected, principal().author)) {
                            is WriteOutcome.Success -> {
                                store.resolve(req.path)
                                publishCommit(vc, o, "resolve", principal().author)
                                call.respond(ResolveConflictResultDto(o.path, o.revision, o.commit, req.resolution, store.all().size))
                            }
                            is WriteOutcome.Conflict -> { publishConflict(vc, o.path); call.respond(HttpStatusCode.Conflict, o.toConflictDto()) }
                            is WriteOutcome.NotFound -> call.notFound(o.path)
                            is WriteOutcome.Blocked -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", "secret(s) detected: ${o.findings.joinToString(", ")}"))
                        }
                    }
                    "keepMine", "acceptIncoming" -> {
                        val c = store.get(req.path) ?: return@post call.notFound(req.path)
                        val incoming = req.resolution == "acceptIncoming"
                        if (incoming && !c.quarantined && !c.path.endsWith(".md")) {
                            return@post call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("unsupported",
                                "acceptIncoming is for text notes; resolve a binary file by writing it"))
                        }
                        val findings = if (incoming) c.theirs?.let { vc.engine.scanSecrets(it) }.orEmpty() else emptyList()
                        if (findings.isNotEmpty() && !req.acknowledgeSecrets) {
                            return@post call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("secrets_detected",
                                "the incoming version contains secret(s): ${findings.joinToString(", ")} — set acknowledgeSecrets=true to accept it anyway"))
                        }
                        if (findings.isNotEmpty()) {
                            // A deliberate override of the scanner: recorded in the vault's audit trail now,
                            // and in the merge commit message when the next cycle writes the file.
                            dev.svod.engine.mcp.AuditLog(dev.svod.engine.mcp.AuditLog.fileFor(vc.engine.root))
                                .record(principal().author.name, "conflicts.resolve", "secret-override", path = c.path,
                                    detail = "accepted quarantined incoming version; findings: ${findings.joinToString(", ")}")
                        }
                        store.resolve(c.path, if (incoming) ConflictStore.Choice.incoming else ConflictStore.Choice.ours)
                        // Nothing was written locally, so no commit fires the on-change sync: start the
                        // cycle that applies the answer (a no-op when the vault is not synced).
                        syncStart(vc)
                        call.respond(ResolveConflictResultDto(c.path, resolution = req.resolution, remainingConflicts = store.all().size))
                    }
                    else -> call.badRequest("resolution must be content, keepMine or acceptIncoming")
                }
            }
            post("/api/v1/import") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<ImportRequestDto>()
                // `source` is an arbitrary local directory by design — importing an Obsidian vault
                // means pointing at a folder OUTSIDE the Svod vault (a "choose folder" action). This
                // is safe under invariant 7: the App API is loopback-only and acts as the trusted
                // local UI identity, and import is deliberately NOT an MCP tool, so a remote agent
                // cannot reach it. Restricting `source` to vault roots would break the feature.
                val src = java.nio.file.Paths.get(req.source)
                when (val format = req.format ?: "obsidian") {
                    "obsidian" -> {
                        if (!java.nio.file.Files.isDirectory(src)) return@post call.badRequest("source is not a directory: ${req.source}")
                        val r = dev.svod.engine.migrate.ObsidianImport.import(src, vc.engine, into = req.into ?: "", followSymlinks = req.followSymlinks)
                        call.respond(ImportResultDto(r.imported, r.unchanged, r.skipped))
                    }
                    "mem0" -> {
                        // `source` is a Mem0 JSON export file; one note per memory under `into` (default mem0/).
                        if (!java.nio.file.Files.isRegularFile(src)) return@post call.badRequest("source is not a file: ${req.source}")
                        val r = try {
                            dev.svod.engine.migrate.Mem0Import.import(src, vc.engine, into = req.into ?: "mem0")
                        } catch (e: IllegalArgumentException) {
                            return@post call.badRequest(e.message ?: "invalid mem0 export")
                        }
                        call.respond(ImportResultDto(r.imported, r.unchanged, r.skipped))
                    }
                    "notion" -> {
                        // `source` is an unzipped Notion Markdown & CSV export; written under `into` (default notion/).
                        if (!java.nio.file.Files.isDirectory(src)) return@post call.badRequest("source is not a directory: ${req.source}")
                        val r = dev.svod.engine.migrate.NotionImport.import(src, vc.engine, into = req.into ?: "notion", followSymlinks = req.followSymlinks)
                        call.respond(ImportResultDto(r.imported, r.unchanged, r.skipped))
                    }
                    else -> call.badRequest("unknown import format: $format")
                }
            }
            get("/api/v1/metrics") {
                val vc = vault() ?: return@get call.notFound("vault")
                val w = vc.engine.metrics.snapshot()
                val head = vc.engine.head()
                val indexedHead = vc.index.headCommitIndexed()
                call.respond(MetricsDto(
                    write = WriteStatsDto(w.count, w.avgMs, w.maxMs, w.lastMs),
                    queueDepth = vc.engine.queueDepth(),
                    peakQueueDepth = vc.engine.peakQueueDepth(),
                    index = IndexLagDto(vc.index.docCount(), head, indexedHead, head != indexedHead),
                    conflicts = vc.conflicts?.all()?.size ?: 0,
                    sync = vc.syncStatus(),
                ))
            }

            // ---- Ops surface: sync config, backup, maintenance (backup & disaster recovery) ----

            get("/api/v1/sync/config") {
                val vc = vault() ?: return@get call.notFound("vault")
                // syncConfig redacts any credentials embedded in peer/backup remote URLs; a member
                // additionally gets no remote, no peers and no host identity — only the schedule.
                val cfg = syncConfig(vc)
                call.respond(withSyncBranchKey(if (principal().admin) cfg else cfg.copy(backupRemote = null, syncPeers = emptyList(), hostId = null, lastError = null)))
            }

            get("/api/v1/sync/status") {
                val vc = vault() ?: return@get call.notFound("vault")
                // lastError describes the remote (host, path, transport detail): admins only, like backupRemote.
                val st = syncRunStatus(vc)
                call.respond(if (principal().admin) st else st.copy(lastError = null))
            }

            post("/api/v1/sync/now") {
                val vc = vault() ?: return@post call.notFound("vault")
                // Async opt-in (0.35.0): `?wait=false` or `Prefer: respond-async` answers 202 at once with
                // the live status; progress/finish then arrive as sync.* events. The default below still
                // holds the request for the whole cycle and answers the old SyncAck shape.
                val async = call.request.queryParameters["wait"].equals("false", ignoreCase = true) ||
                    call.request.headers["Prefer"]?.contains("respond-async", ignoreCase = true) == true
                if (async) {
                    if (!syncStart(vc)) return@post call.respond(SyncAckDto(ok = false, head = vc.engine.head(), conflicts = 0))
                    val st = syncRunStatus(vc)
                    return@post call.respond(HttpStatusCode.Accepted, if (principal().admin) st else st.copy(lastError = null))
                }
                // Not a synced vault ⇒ nothing to reconcile: a successful no-op (ok=false), not an error.
                val r = syncNow(vc)
                    ?: return@post call.respond(SyncAckDto(ok = false, head = vc.engine.head(), conflicts = 0))
                when (r.status) {
                    // Reconciled (incl. surfaced conflicts — a successful sync that found overlaps, the
                    // user resolves via /conflicts/resolve; conflicts is NOT a transport failure).
                    dev.svod.engine.sync.SyncEngine.Status.inSync,
                    dev.svod.engine.sync.SyncEngine.Status.syncing,
                    dev.svod.engine.sync.SyncEngine.Status.conflicts ->
                        call.respond(SyncAckDto(ok = true, head = r.head, conflicts = r.conflicts))
                    // A transport failure (remote unreachable / auth / push rejected past retry) → 409, never 500.
                    dev.svod.engine.sync.SyncEngine.Status.offline,
                    dev.svod.engine.sync.SyncEngine.Status.error ->
                        call.respond(HttpStatusCode.Conflict, ErrorDto(
                            "sync_failed",
                            "sync failed (${r.status}) — check the remote is reachable and its credentials resolve",
                        ))
                }
            }

            post("/api/v1/backup/now") {
                val vc = vault() ?: return@post call.notFound("vault")
                val cfg = backup?.configOf(vc.id)
                if (cfg == null || !cfg.enabled) {
                    return@post call.respond(HttpStatusCode.Conflict, ErrorDto(
                        "no_backup_remote",
                        "no backup remote is configured for vault '${vc.id}' — set one via PUT /api/v1/settings/backup",
                    ))
                }
                // Back up THIS vault to its own remote (each environment to its own server).
                val r = backup.backupNow(vc.id)
                when (r.status) {
                    "ok" -> call.respond(BackupAckDto(ok = true, head = r.head))
                    // Nothing new to push (already up to date / another backup in flight / empty repo)
                    // is a SUCCESS, not a failure — the off-site copy is current. ok=false is reserved
                    // for real push failures below.
                    "noop" -> call.respond(BackupAckDto(ok = true, head = r.head, noChange = true))
                    else -> call.respond(HttpStatusCode.Conflict, ErrorDto(
                        "backup_failed",
                        "backup push failed (${r.status}) — check the remote is reachable and its credentials resolve",
                    ))
                }
            }

            put("/api/v1/settings/backup") {
                val vc = vault() ?: return@put call.notFound("vault")
                val req = call.receive<BackupConfigRequestDto>()
                if (req.remote.isBlank()) {
                    return@put call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("invalid_remote", "backup remote must be non-blank"))
                }
                if (dev.svod.engine.lifecycle.SvodConfig.remoteHasInlineCredentials(req.remote)) {
                    return@put call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto(
                        "inline_credentials",
                        "backup remote must not embed credentials inline; reference them as a Secrets ref (keychain:/env:/file:)",
                    ))
                }
                if (config.denyPrivateRemotes && isSecretsRef(req.remote) &&
                    secrets?.owns(req.remote.trim(), dev.svod.engine.lifecycle.SecretStore.GIT_REMOTE_PREFIX) != true
                ) {
                    return@put call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto(
                        "invalid_remote",
                        "on this engine a remote given as a Secrets ref must be a secret stored with POST /api/v1/secrets under a name starting with '${dev.svod.engine.lifecycle.SecretStore.GIT_REMOTE_PREFIX}'",
                    ))
                }
                req.syncBranch?.let { b ->
                    dev.svod.engine.lifecycle.SvodConfig.syncBranchError(b)?.let { why ->
                        return@put call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("invalid_sync_branch", "syncBranch $why"))
                    }
                }
                // Set + persist THIS vault's backup remote + auto-backup schedule (survives restart via
                // its BackupConfigStore), then return the vault's updated, redacted sync+backup config.
                // null service = backup not wired at all (embeds/tests) — unchanged legacy behaviour.
                val applied = backup?.configure(vc.id, dev.svod.engine.lifecycle.SvodConfig.BackupSettings(
                    req.remote, req.enabled, req.backupOnStartup, req.backupIntervalMinutes, req.backupOnChange,
                    req.syncEnabled, req.syncIntervalMinutes, req.syncBranch,
                ))
                // A vault the service does not know must never be answered with 200 + an unchanged
                // config: that reads as "saved" while the next /backup/now says no remote is configured.
                if (applied == false) return@put call.respond(HttpStatusCode.Conflict, ErrorDto(
                    "vault_not_bound",
                    "vault '${vc.id}' has no backup binding — the config was NOT saved; restart the engine and retry",
                ))
                call.respond(withSyncBranchKey(syncConfig(vc)))
            }

            post("/api/v1/maintenance/reindex") {
                val vc = vault() ?: return@post call.notFound("vault")
                // Full HEAD reconcile (self-heal): rebuilds the index from git HEAD.
                vc.index.reconcileNow()
                call.respond(MaintenanceAckDto(started = true, docCount = vc.index.docCount()))
            }

            // ---- External sources: register external paths and re-sync their content into the vault ----

            get("/api/v1/sources") {
                val vc = vault() ?: return@get call.notFound("vault")
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val admin = principal().admin
                // A member sees that a source exists and where it lands in the vault, not the server path.
                call.respond(store.list().map { s -> s.toDto(sourceWatching(vc, s.id)).let { if (admin) it else it.copy(path = it.path.substringAfterLast('/')) } })
            }

            post("/api/v1/sources") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<RegisterSourceRequestDto>()
                val path = java.nio.file.Paths.get(req.path)
                if (!path.isAbsolute) {
                    return@post call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("invalid_path", "source path must be absolute: ${req.path}"))
                }
                if (!java.nio.file.Files.exists(path)) {
                    return@post call.badRequest("source path does not exist: ${req.path}")
                }
                val abs = path.normalize().toString()
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val source = dev.svod.engine.sources.ExternalSource(
                    id = dev.svod.engine.sources.ExternalSource.idFor(abs),
                    path = abs,
                    into = (req.into ?: "").trim('/'),
                    followSymlinks = req.followSymlinks,
                    prune = req.prune,
                    autoSync = req.autoSync,
                    writeBack = req.writeBack,
                )
                val stored = store.put(source)
                reconcileSourceWatchers(vc) // start/stop the watcher to match the new registration
                call.respond(stored.toDto(sourceWatching(vc, stored.id)))
            }

            patch("/api/v1/sources/{id}") {
                val vc = vault() ?: return@patch call.notFound("vault")
                val id = call.parameters["id"] ?: return@patch call.badRequest("missing source id")
                val req = call.receive<PatchSourceRequestDto>()
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val current = store.get(id) ?: return@patch call.notFound("source '$id'")
                // null fields leave that setting unchanged; toggling autoSync (re)starts/stops the watcher.
                val updated = store.put(current.copy(
                    autoSync = req.autoSync ?: current.autoSync,
                    followSymlinks = req.followSymlinks ?: current.followSymlinks,
                    prune = req.prune ?: current.prune,
                    writeBack = req.writeBack ?: current.writeBack,
                ))
                reconcileSourceWatchers(vc)
                call.respond(updated.toDto(sourceWatching(vc, updated.id)))
            }

            delete("/api/v1/sources/{id}") {
                val vc = vault() ?: return@delete call.notFound("vault")
                val id = call.parameters["id"] ?: return@delete call.badRequest("missing source id")
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val removed = store.remove(id)
                if (removed) reconcileSourceWatchers(vc) // stop the watcher for the removed source
                if (removed) call.respond(HttpStatusCode.NoContent) else call.notFound("source '$id'")
            }

            post("/api/v1/sources/sync") {
                val vc = vault() ?: return@post call.notFound("vault")
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val sync = dev.svod.engine.sources.SourceSync(vc.engine, store)
                call.respond(store.list().map { sync.sync(it).toDto() })
            }

            post("/api/v1/sources/{id}/sync") {
                val vc = vault() ?: return@post call.notFound("vault")
                val id = call.parameters["id"] ?: return@post call.badRequest("missing source id")
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val source = store.get(id) ?: return@post call.notFound("source '$id'")
                val result = dev.svod.engine.sources.SourceSync(vc.engine, store).sync(source)
                call.respond(result.toDto())
            }

            post("/api/v1/sources/{id}/resolve") {
                val vc = vault() ?: return@post call.notFound("vault")
                val id = call.parameters["id"] ?: return@post call.badRequest("missing source id")
                val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                val source = store.get(id) ?: return@post call.notFound("source '$id'")
                val req = call.receive<SourceResolveRequest>()
                val strategy = when (req.strategy) {
                    "takeExternal" -> dev.svod.engine.sources.ResolveStrategy.TAKE_EXTERNAL
                    "keepVault" -> dev.svod.engine.sources.ResolveStrategy.KEEP_VAULT
                    else -> return@post call.badRequest("strategy must be takeExternal or keepVault")
                }
                val result = dev.svod.engine.sources.SourceSync(vc.engine, store).resolve(source, req.path, strategy)
                if (result.error != null) call.badRequest(result.error) else call.respond(result.toDto())
            }

            // ---- Recall memory: session capture + suggestions inbox (proposals) + dashboard ----

            post("/api/v1/memory/capture") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<CaptureRequestDto>()
                // One note per sessionId, and it follows the session. The hook fires many times per session
                // (Stop, PreCompact, SessionEnd), and Claude Code transcripts only grow — compaction keeps
                // the earlier turns in the JSONL. Returning the first note untouched stored only the first
                // turn of every session. So a LARGER transcript rewrites the note in place; an equal or
                // smaller one is a duplicate or a late delivery and writes nothing, so a stored session can
                // never shrink.
                val listed = sessionMetas(vc).firstOrNull { it.sessionId == req.sessionId }
                // The size check and the revision the write is guarded by must come from ONE read. Taking the
                // revision from a second read let a smaller capture pass the size check, pick up the revision
                // of a larger capture that landed in between, and overwrite it. Now that case is a 409 and the
                // hook retries on its next event.
                val current = listed?.let { vc.engine.read(it.path) }
                val existing = current?.let { SessionNotes.parseMeta(it.path, it.text) }
                val newBytes = req.transcript.toByteArray(Charsets.UTF_8).size.toLong()
                if (current != null && existing != null && newBytes <= existing.bytes) {
                    return@post call.respond(CaptureResultDto(existing.path, current.revision, deduped = true))
                }
                val path = listed?.path ?: SessionNotes.pathFor(req.endedAt, req.project, req.sessionId)
                val startedAt = existing?.startedAt?.takeIf { it > 0 }?.let { minOf(it, req.startedAt) } ?: req.startedAt
                // A rewrite carries `distilled: false` again on purpose: the new tail has not been distilled.
                val project = req.project ?: existing?.project
                val note = SessionNotes.buildNote(
                    project, req.sessionId, startedAt, req.endedAt,
                    vc.engine.redactSecrets(req.transcript), bytes = newBytes,
                )
                // With the scan on, recognised secrets in the transcript are redacted above. Anything the
                // scanner still finds refuses the capture. `project` and `sessionId` are also scanned as
                // received: the YAML escaping of quotes in the note hides an assignment from the scanner.
                val remaining = vc.engine.scanSecrets(note)
                    .ifEmpty { listOfNotNull(project, req.sessionId).flatMap { vc.engine.scanSecrets(it) } }
                if (remaining.isNotEmpty()) {
                    return@post call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", remaining.joinToString(", ")))
                }
                val expectedRevision = current?.revision
                // writeBytes (not write): the note was redacted and scanned above; with the scan off it is
                // stored verbatim. Either way it is quarantined from recall.
                when (val o = vc.engine.writeBytes(path, note.toByteArray(Charsets.UTF_8), expectedRevision, principal().author)) {
                    is WriteOutcome.Success -> {
                        publishCommit(vc, o, "memory.capture", principal().author)
                        call.respond(CaptureResultDto(o.path, o.revision, deduped = false, updated = existing != null))
                    }
                    is WriteOutcome.Conflict -> { publishConflict(vc, o.path); call.respond(HttpStatusCode.Conflict, o.toConflictDto()) }
                    is WriteOutcome.NotFound -> call.notFound(o.path)
                    is WriteOutcome.Blocked -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", o.findings.joinToString(", ")))
                }
            }

            get("/api/v1/memory/sessions") {
                val vc = vault() ?: return@get call.notFound("vault")
                val distilledFilter = call.request.queryParameters["distilled"]?.toBooleanStrictOrNull()
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                var metas = sessionMetas(vc).sortedByDescending { it.endedAt }
                if (distilledFilter != null) metas = metas.filter { it.distilled == distilledFilter }
                if (limit != null) metas = metas.take(limit)
                call.respond(metas.map { SessionDto(it.path, it.project, it.sessionId, it.startedAt, it.endedAt, it.bytes, it.distilled) })
            }

            post("/api/v1/memory/sessions/mark-distilled") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<MarkDistilledRequestDto>()
                var updated = 0
                for (p in req.paths) {
                    val fc = vc.engine.read(p) ?: continue
                    val next = SessionNotes.withDistilled(fc.text)
                    if (next == fc.text) continue
                    if (vc.engine.writeBytes(p, next.toByteArray(Charsets.UTF_8), fc.revision, principal().author) is WriteOutcome.Success) updated++
                }
                MemoryStore(vc.engine.root).recordDistill(req.noteRefs, System.currentTimeMillis())
                call.respond(MarkDistilledResultDto(updated))
            }

            get("/api/v1/memory/proposals") {
                val vc = vault() ?: return@get call.notFound("vault")
                val status = call.request.queryParameters["status"]?.takeIf { it.isNotBlank() } ?: "open"
                call.respond(MemoryStore(vc.engine.root).proposals().filter { it.status == status }.map { it.toDto() })
            }

            post("/api/v1/memory/proposals") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<CreateProposalRequestDto>()
                val p = MemoryStore(vc.engine.root).appendProposal(
                    req.kind, req.title, req.scope, req.confidence, req.rationale, req.sourceSessions, System.currentTimeMillis(),
                )
                call.respond(CreateProposalResultDto(p.id))
            }

            post("/api/v1/memory/proposals/{id}") {
                val vc = vault() ?: return@post call.notFound("vault")
                val id = call.parameters["id"] ?: return@post call.badRequest("missing proposal id")
                val req = call.receive<ProposalActionRequestDto>()
                val status = when (req.action) {
                    "accept" -> "accepted"; "reject" -> "rejected"
                    else -> return@post call.badRequest("action must be accept or reject")
                }
                // Status transition ONLY — accept does NOT create a skill/tool (suggestions over automation).
                val updated = MemoryStore(vc.engine.root).updateProposal(id, status, req.note)
                    ?: return@post call.notFound("proposal '$id'")
                call.respond(updated.toDto())
            }

            get("/api/v1/memory/dashboard") {
                val vc = vault() ?: return@get call.notFound("vault")
                call.respond(memoryDashboard(vc))
            }

            get("/api/v1/memory/review") {
                val vc = vault() ?: return@get call.notFound("vault")
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: MemoryReview.DEFAULT_LIMIT
                val (items, total) = MemoryReview.list(vc.engine, vc.index, limit)
                val p = principal()
                call.respond(MemoryReviewListDto(total, items.map {
                    val approvers = reviewApprovers.approversOf(it.path)
                    MemoryReviewItemDto(
                        it.path, it.title, it.excerpt, it.type, it.status, it.subject, it.confidence, it.source,
                        it.created, it.contradicts, it.supersedes, it.needsReview, it.revision,
                        agent = it.agent, author = it.author, changedAt = it.changedAt, waitDays = it.waitDays,
                        approvers = approvers,
                        canReview = approvers?.let { _ -> p.canWrite(vc.id) && reviewApprovers.mayReview(it.path, p.userId, p.admin) },
                        reviewCauses = it.reviewCauses.ifEmpty { null },
                        deferredUntil = it.deferredUntil,
                    )
                }))
            }

            get("/api/v1/memory/review/decided") {
                val vc = vault() ?: return@get call.notFound("vault")
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: MemoryReview.DECIDED_DEFAULT_LIMIT
                val (items, total) = MemoryReview.decided(vc.engine, vc.index, limit)
                call.respond(MemoryDecidedListDto(total, items.map {
                    MemoryDecidedItemDto(
                        it.path, it.title, it.excerpt, it.type, it.status, it.subject, it.revision,
                        it.reviewedAt, it.reviewedBy, it.reviewReason,
                    )
                }))
            }

            // Readers never get here: AppApiAuth refuses every non-GET without a write grant.
            post("/api/v1/memory/review") {
                val vc = vault() ?: return@post call.notFound("vault")
                val req = call.receive<MemoryReviewActionDto>()
                val action = MemoryReview.Action.of(req.action)
                    ?: return@post call.badRequest("action must be approve, decline, reopen or defer")
                if ((MemoryReview.normalizeReason(req.reason)?.length ?: 0) > MemoryReview.REASON_MAX_CHARS) {
                    return@post call.badRequest("reason must be at most ${MemoryReview.REASON_MAX_CHARS} characters")
                }
                val defer = action == MemoryReview.Action.DEFER
                val until = if (defer) MemoryReview.parseDeferUntil(req.until) else null
                if (defer && until == null) {
                    return@post call.badRequest("defer needs until, a date YYYY-MM-DD after today (UTC) and at most ${MemoryReview.MAX_DEFER_DAYS} days ahead")
                }
                if (defer && !req.reason.isNullOrBlank()) return@post call.badRequest("defer takes no reason")
                if (!defer && req.until != null) return@post call.badRequest("until is only for defer")
                val p = principal()
                val author = p.author
                val outcome = MemoryReview.apply(vc.engine, req.path, action, req.expectedRevision, author, req.reason, config.memorySeparateReviewer, until) {
                    reviewApprovers.mayReview(it, p.userId, p.admin)
                }
                when (val r = outcome) {
                    is MemoryReview.ReviewOutcome.Missing -> call.notFound(r.path)
                    is MemoryReview.ReviewOutcome.NotApprover -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorDto(
                            "not_approver",
                            "Only ${reviewApprovers.approversOf(r.path).orEmpty().joinToString(", ")} or an engine admin can approve, decline, reopen or defer ${r.path}.",
                        ),
                    )
                    is MemoryReview.ReviewOutcome.OwnAgentProposal -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorDto("own_agent_proposal", "Your agent '${r.agent}' wrote or changed this memory, so another person must approve it. You can still decline it."),
                    )
                    is MemoryReview.ReviewOutcome.NotMemory -> call.badRequest("${r.path} is not a memory note (no status or type in its frontmatter)")
                    is MemoryReview.ReviewOutcome.Superseded -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorDto("superseded", "${r.path} is superseded by ${r.supersededBy}; review that memory instead"),
                    )
                    is MemoryReview.ReviewOutcome.NotWaiting -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorDto("not_waiting", "${r.path} is not waiting for review, so it cannot be set aside."),
                    )
                    is MemoryReview.ReviewOutcome.Written -> when (val o = r.outcome) {
                        is WriteOutcome.Success -> {
                            publishCommit(vc, o, "memory.review", author)
                            call.respond(MemoryReviewResultDto(o.path, o.revision, o.commit, r.status))
                        }
                        else -> respondOutcome(vc, o, "memory.review")
                    }
                }
            }

            get("/api/v1/memory/rulebook") {
                val vc = vault() ?: return@get call.notFound("vault")
                val types = call.request.queryParameters["types"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?.takeIf { it.isNotEmpty() } ?: MemoryReview.RULEBOOK_DEFAULT_TYPES
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: MemoryReview.RULEBOOK_DEFAULT_LIMIT
                val book = MemoryReview.rulebook(vc.engine, vc.index, types, limit, call.request.queryParameters["project"])
                call.respond(MemoryRulebookDto(
                    book.awaitingReview,
                    book.items.map { MemoryRulebookItemDto(it.path, it.title, it.type, it.subject, it.summary) },
                    book.total,
                ))
            }

            // Read-only report for a later consolidation: which memories say nearly the same thing.
            get("/api/v1/memory/clusters") {
                val vc = vault() ?: return@get call.notFound("vault")
                val min = call.request.queryParameters["minSimilarity"]?.let { raw ->
                    raw.trim().toDoubleOrNull()?.takeIf { it > 0.0 && it <= 1.0 }
                        ?: return@get call.badRequest("minSimilarity must be above 0 and at most 1")
                } ?: MemoryClusters.DEFAULT_MIN_SIMILARITY
                val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    MemoryClusters.find(vc.engine, vc.index, min)
                }
                call.respond(MemoryClustersDto(
                    report.scanned, min,
                    report.clusters.map { c ->
                        MemoryClusterDto(c.type, c.similarity, c.contradiction, c.members.map { MemoryClusterMemberDto(it.path, it.title, it.subject) })
                    },
                ))
            }

            // A person receives events only for vaults they can read; untagged events (engine
            // status) pass through — every vault-scoped publisher tags its events.
            val streamEvents: suspend io.ktor.server.websocket.DefaultWebSocketServerSession.() -> Unit = {
                val p = call.attributes.getOrNull(AppApiAuth.PrincipalKey) ?: error("no principal on /api/v1/events")
                eventBus.events.collect { e ->
                    val v = runCatching { e.data["vault"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    if (v == null || p.canRead(v)) send(Frame.Text(encodeEvent(e)))
                }
            }
            // A browser that offers subprotocols (the key, see AppApiAuth.protocolKey) drops the
            // socket unless the server picks one of them, so that client gets this route.
            webSocket("/api/v1/events", protocol = AppApiAuth.EVENTS_PROTOCOL, handler = streamEvents)
            webSocket("/api/v1/events", handler = streamEvents)

            // An unmatched path UNDER /api is a client error, not a viewer route.
            //
            // Without this, the SPA fallback below answered every unknown API path with
            // `200 text/html` — measured on `/api/v1/does-not-exist`, `/api/v1/graph/nope` and
            // `/api/v9/settings`. A client then cannot tell "no such endpoint" from "endpoint
            // returned a page", and a typed client raises a DECODING error rather than a not-found
            // one. That has cost this project time twice, and is why the house rule is to
            // feature-detect on `apiVersion` and never on a 404. The rule stays — but the engine
            // should not have been making 404 unusable in the first place.
            //
            // Ktor scores explicit segments above a tailcard, so every real route above still wins;
            // this only catches what nothing else matched. Registered unconditionally, so the answer
            // does not depend on whether the viewer happens to be configured.
            route("/api/{...}") {
                handle {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorDto("unknown_route", "no such endpoint: ${call.request.path()}"),
                    )
                }
            }

            // Serve the reference web viewer same-origin (so its WS + fetch need no CORS).
            // Explicit API routes above take precedence. A configured folder catches everything else;
            // the built-in viewer answers only its own paths.
            val viewerPath = config.webViewerPath
            if (viewerPath != null) {
                val dir = java.io.File(viewerPath)
                if (dir.isDirectory) {
                    staticFiles("/", dir) { default("index.html") }
                } else {
                    log.warn("webViewerPath '{}' is not a directory, so no viewer is served: fix the path, or remove webViewerPath to get the built-in viewer", viewerPath)
                }
            } else if (config.bundledViewer) {
                bundledViewerRoutes()
            }
        }
    }

    private fun Route.bundledViewerRoutes() {
        // Fixed names only: a resource name is never built from the request path.
        fun load(name: String): ByteArray? = AppApiServer::class.java.classLoader.getResourceAsStream(name)?.use { it.readBytes() }
        val index = load("web-viewer/index.html")
        val script = load("web-viewer/app.js")
        val style = load("web-viewer/style.css")
        if (index == null || script == null || style == null) {
            log.warn("the built-in web viewer files are missing from this build, so no viewer is served")
            return
        }
        fun file(path: String, bytes: ByteArray, type: ContentType) {
            get(path) { call.respondBytes(bytes, type.withCharset(Charsets.UTF_8)) }
        }
        file("/", index, ContentType.Text.Html)
        file("/index.html", index, ContentType.Text.Html)
        file("/app.js", script, ContentType.Application.JavaScript)
        file("/style.css", style, ContentType.Text.CSS)
    }

    // ---- helpers ----

    /** The active embedder view for [vc] (control-provided when wired, else the read-only config). */
    private fun embedderInfo(vc: VaultView): EmbedderInfoDto {
        embedderControl?.descriptor(vc.id)?.let { return EmbedderInfoDto(it.provider, it.model, it.endpoint, it.dimension) }
        return EmbedderInfoDto(config.embedderProvider, vc.index.indexedModel() ?: config.embedderModel, config.embedderEndpoint, vc.index.indexedDim() ?: 0)
    }

    /** Per-vault metrics snapshot used to render the Prometheus exposition (built off the suspend API). */
    private data class VaultMetrics(
        val id: String, val docs: Int, val keywordReady: Boolean, val synced: Boolean,
        val embDone: Int, val embTotal: Int, val embState: String,
        val write: dev.svod.engine.obs.Metrics.WriteStats, val queue: Int, val queuePeak: Int, val conflicts: Int,
    )

    /**
     * Render all vaults' runtime metrics in the Prometheus text exposition format (hand-rolled — no
     * Micrometer dependency, and native-image-safe). Each per-vault series carries a `vault` label.
     */
    private suspend fun prometheusExposition(): String {
        val snaps = vaults.all().map { v ->
            val st = v.index.embeddingStatus()
            VaultMetrics(
                id = v.id, docs = v.index.docCount(), keywordReady = v.index.keywordReady(),
                synced = v.engine.head() == v.index.headCommitIndexed(),
                embDone = st.done, embTotal = st.total, embState = st.state.name.lowercase(),
                write = v.engine.metrics.snapshot(), queue = v.engine.queueDepth(),
                queuePeak = v.engine.peakQueueDepth(), conflicts = v.conflicts?.all()?.size ?: 0,
            )
        }
        val sb = StringBuilder()
        fun emit(name: String, type: String, help: String, samples: List<Pair<String, Number>>) {
            sb.append("# HELP ").append(name).append(' ').append(help).append('\n')
            sb.append("# TYPE ").append(name).append(' ').append(type).append('\n')
            for ((labels, value) in samples) sb.append(name).append(labels).append(' ').append(value).append('\n')
        }
        fun vlabel(id: String) = "{vault=\"${id.replace("\\", "\\\\").replace("\"", "\\\"")}\"}"

        emit("svod_up", "gauge", "1 if the engine is serving.", listOf("" to 1))
        emit("svod_index_doc_count", "gauge", "Indexed Lucene documents (chunks) per vault.",
            snaps.map { vlabel(it.id) to it.docs })
        emit("svod_index_keyword_ready", "gauge", "1 when BM25/keyword search is consistent with HEAD.",
            snaps.map { vlabel(it.id) to if (it.keywordReady) 1 else 0 })
        emit("svod_index_synced", "gauge", "1 when the index HEAD matches the engine HEAD.",
            snaps.map { vlabel(it.id) to if (it.synced) 1 else 0 })
        emit("svod_embedding_done", "gauge", "Chunks embedded so far in the current/last pass.",
            snaps.map { vlabel(it.id) to it.embDone })
        emit("svod_embedding_total", "gauge", "Chunks targeted by the current/last embedding pass.",
            snaps.map { vlabel(it.id) to it.embTotal })
        emit("svod_embedding_state", "gauge", "1 for the embedding pass's current state (idle/running/paused/error).",
            snaps.flatMap { v ->
                IndexService.EmbeddingState.values().map { s ->
                    "{vault=\"${v.id}\",state=\"${s.name.lowercase()}\"}" to if (s.name.lowercase() == v.embState) 1 else 0
                }
            })
        emit("svod_write_total", "counter", "Total write-path mutations served.",
            snaps.map { vlabel(it.id) to it.write.count })
        emit("svod_write_latency_avg_ms", "gauge", "Average write-path latency (ms).",
            snaps.map { vlabel(it.id) to it.write.avgMs })
        emit("svod_write_latency_max_ms", "gauge", "Max write-path latency (ms).",
            snaps.map { vlabel(it.id) to it.write.maxMs })
        emit("svod_queue_depth", "gauge", "Current write-actor queue depth.",
            snaps.map { vlabel(it.id) to it.queue })
        emit("svod_queue_depth_peak", "gauge", "Peak write-actor queue depth.",
            snaps.map { vlabel(it.id) to it.queuePeak })
        emit("svod_conflicts", "gauge", "Open sync conflicts per vault.",
            snaps.map { vlabel(it.id) to it.conflicts })
        val synced = vaults.all().mapNotNull { v -> syncEngineOf(v)?.let { v.id to it } }
        if (synced.isNotEmpty()) {
            emit("svod_sync_held_seconds", "gauge", "Seconds a synced vault has been held on unresolved conflicts (0 when none).",
                synced.map { (id, s) -> vlabel(id) to s.heldSeconds() })
            emit("svod_sync_out_of_sync_seconds", "gauge", "Seconds since a synced vault's last cycle that ended in sync, while later cycles did not (0 when in sync).",
                synced.map { (id, s) -> vlabel(id) to s.outOfSyncSeconds() })
        }
        mcpLiveSessions?.let { live ->
            emit("svod_mcp_live_sessions", "gauge", "Live session-based (2025-11-25) MCP sessions.", listOf("" to live()))
        }
        return sb.toString()
    }

    private fun indexStatus(vc: VaultView): IndexStatusDto {
        val s = vc.index.embeddingStatus()
        val provider = embedderInfo(vc).provider
        return IndexStatusDto(
            docCount = vc.index.docCount(),
            headIndexed = vc.index.headCommitIndexed(),
            model = vc.index.indexedModel() ?: "none",
            dim = vc.index.indexedDim() ?: 0,
            keywordReady = vc.index.keywordReady(),
            embedding = EmbeddingStatusDto(s.state.name.lowercase(), s.done, s.total, provider, s.model, s.error, s.ratePerSec, s.etaSeconds),
        )
    }

    private fun AgentSpecView.toDto() = AgentDto(agentId = agentId, name = name, role = role, vaults = vaults, tokenRef = tokenRef, prompt = prompt, requireReview = requireReview, user = user, vaultRoles = vaultRoles, expiresAt = expiresAt)
    private fun UserSpecView.toDto() = UserDto(userId, name, email, admin, grants, keyRef, lastUsedAt = activity?.lastUsedIso(userId))

    /** All captured session notes' frontmatter for [vc] (bypasses the index — reads notes directly). */
    private suspend fun sessionMetas(vc: VaultView): List<SessionMeta> =
        vc.engine.list().filter { it.startsWith(SESSIONS_PREFIX) && it.endsWith(".md") }
            .mapNotNull { p -> vc.engine.read(p)?.let { SessionNotes.parseMeta(p, it.text) } }

    private fun Proposal.toDto() = ProposalDto(id, kind, title, scope, confidence, rationale, sourceSessions, createdAt, status, note)

    private suspend fun memoryDashboard(vc: VaultView): MemoryDashboardDto {
        val store = MemoryStore(vc.engine.root)
        val sessions = sessionMetas(vc)
        val capturedBytes = sessions.sumOf { it.bytes }
        // distilledBytes = current size of the curated notes the distiller wrote (note sizes only —
        // no generative call). compressionRatio guards divide-by-zero with max(1, distilledBytes).
        val noteRefs = store.distilledNoteRefs()
        val distilledBytes = noteRefs.sumOf { vc.engine.read(it)?.text?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L }
        return MemoryDashboardDto(
            sessionsCaptured = sessions.size,
            sessionsDistilled = sessions.count { it.distilled },
            notesWritten = noteRefs.size,
            capturedBytes = capturedBytes,
            distilledBytes = distilledBytes,
            compressionRatio = capturedBytes.toDouble() / maxOf(1L, distilledBytes),
            lastDistillAt = store.lastDistillAt(),
            openProposals = store.proposals().count { it.status == "open" },
            awaitingReview = MemoryReview.awaitingCount(vc.engine, vc.index),
        )
    }

    private fun EmbedderRequestDto.toSpec() = EmbedderControl.EmbedderSpec(provider, model, endpoint, apiKeyRef, maxThreads)

    private fun encodeEvent(e: SvodEvent): String =
        jsonFormat.encodeToString(buildJsonObject { put("type", e.type); put("ts", e.ts); put("data", e.data) })

    /** Nothing is claimed about a file the index never holds: not Markdown, or under a dot folder such as `.trash/`. */
    private suspend fun recallExclusions(vc: VaultView, path: String, text: String): List<RecallExclusionDto> {
        if (!path.endsWith(".md") || path.startsWith(".")) return emptyList()
        val doc = MarkdownChunker.parse(text)
        return RecallExclusions.of(path, doc, vc.index.includesMessyInRecall, System.currentTimeMillis() / 1000).map { reason ->
            when (reason) {
                SearchResult.WITHHELD_EXPIRED ->
                    // A numeric expiry far outside the calendar has no date to show, and must not fail the read.
                    RecallExclusionDto(reason, expiredAt = runCatching { java.time.Instant.ofEpochSecond(doc.expiresAt!!).toString() }.getOrNull())
                SearchResult.WITHHELD_SUPERSEDED -> {
                    val value = doc.frontmatter["superseded_by"] ?: doc.frontmatter["supersededBy"]
                    val targets = Relations.targets(datesAsWritten(value)).ifEmpty { listOf(doc.supersededBy!!) }
                    val resolver = LinkResolver(vc.engine.list().toSet())
                    // The field may hold a list: a missing first entry must not hide a replacement that exists.
                    val target = targets.firstOrNull { resolver.resolveRelation(it) != null } ?: targets.first()
                    RecallExclusionDto(reason, supersededBy = target, supersededByPath = resolver.resolveRelation(target))
                }
                else -> RecallExclusionDto(reason)
            }
        }
    }

    /** YAML loads an unquoted daily-note name such as `2026-12-30` as a Date, whose own text names no note. */
    private fun datesAsWritten(value: Any?): Any? = when (value) {
        is java.util.Date -> value.toInstant().toString().removeSuffix("T00:00:00Z")
        is Collection<*> -> value.map(::datesAsWritten)
        else -> value
    }

    private suspend fun RoutingContext.respondOutcome(vc: VaultView, outcome: WriteOutcome, tool: String) {
        when (outcome) {
            is WriteOutcome.Success -> { publishCommit(vc, outcome, tool, principal().author); call.respond(WriteResultDto(outcome.path, outcome.revision, outcome.commit)) }
            is WriteOutcome.Conflict -> { publishConflict(vc, outcome.path); call.respond(HttpStatusCode.Conflict, outcome.toConflictDto()) }
            is WriteOutcome.NotFound -> call.notFound(outcome.path)
            is WriteOutcome.Blocked -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorDto("blocked", "secret(s) detected: ${outcome.findings.joinToString(", ")}"))
        }
    }

    private fun publishCommit(vc: VaultView, s: WriteOutcome.Success, tool: String, author: Author) {
        eventBus.publish(EventTypes.COMMIT_CREATED) { put("vault", vc.id); put("commit", s.commit); put("path", s.path); put("author", author.name); put("tool", tool) }
        eventBus.publish(EventTypes.FILE_CHANGED) { put("vault", vc.id); put("path", s.path); put("source", "api") }
    }

    private fun publishConflict(vc: VaultView, path: String) =
        eventBus.publish(EventTypes.CONFLICT) { put("vault", vc.id); put("path", path); put("source", "api") }

    private fun WriteOutcome.Conflict.toConflictDto() = ConflictBodyDto(path, expected, current, currentContent)

    private fun dev.svod.engine.sources.ExternalSource.toDto(watching: Boolean = false) =
        ExternalSourceDto(id, path, into, followSymlinks, prune, autoSync, writeBack, watching, lastSyncedAt, conflicts)

    private fun dev.svod.engine.sources.SourceSyncResult.toDto() =
        SourceSyncResultDto(id, created, updated, unchanged, conflicts, orphaned, deleted, skipped, pushed, error)

    // Per-vault incremental link/tag index, owned by the server (one per vault, created on demand).
    // It catches up to HEAD by applying only the commit diff, so /file/links, /graph and /tags no
    // longer re-read and re-parse every note on each change. Closed when the server stops.
    private val linkIndexes = ConcurrentHashMap<String, dev.svod.engine.graph.LinkIndex>()
    private fun linkIndex(vc: VaultView): dev.svod.engine.graph.LinkIndex =
        linkIndexes.getOrPut(vc.id) { dev.svod.engine.graph.LinkIndex(vc.engine.root) }

    private fun graph(vc: VaultView): LinkGraph = linkIndex(vc).graph()
    private fun tags(vc: VaultView): List<TagCountDto> = linkIndex(vc).tagCounts().map { TagCountDto(it.tag, it.count) }

    // Qualified cross-vault wikilink: [[vault:target]] with optional #heading / |alias.
    private val qualifiedLink = Regex("""\[\[([^\[\]|#]+?):([^\[\]|#]+?)((?:#|\|)[^\[\]]*)?]]""")

    /**
     * Rewrite qualified `[[movedVault:from]]` references in every OTHER vault to point at `to`.
     * Each rewrite is a separate, optimistic commit in its own repo (D7) — best-effort: a failure
     * leaves the move intact and the stale link merely unresolved, never a lost file.
     */
    /**
     * Rewrites `[[movedVault:from]]` in every OTHER vault the caller may write. A vault they cannot
     * write keeps its (now dangling) link — the interceptor only checked the vault of the move,
     * so this is where their grant on each other vault is honoured. [toVault] is the vault the note
     * now lives in (a move into another vault); links become `[[toVault:to]]`.
     */
    private suspend fun crossVaultRelink(movedVault: String, from: String, to: String, principal: Principal, toVault: String = movedVault) {
        val author = principal.author
        val fromBase = from.substringAfterLast('/').removeSuffix(".md")
        val fromNorm = from.removeSuffix(".md")
        val toRef = if ('/' in to) to.removeSuffix(".md") else to.substringAfterLast('/').removeSuffix(".md")
        for (v in vaults.all()) {
            if (v.id == movedVault || !principal.canWrite(v.id)) continue
            for (path in v.engine.list()) {
                if (!path.endsWith(".md")) continue
                val fc = v.engine.read(path) ?: continue
                val relinked = qualifiedLink.replace(fc.text) { m ->
                    val tgtVault = m.groupValues[1].trim()
                    val tgt = m.groupValues[2].trim().removeSuffix(".md")
                    val suffix = m.groupValues[3]
                    if (tgtVault == movedVault && (tgt == fromNorm || tgt.substringAfterLast('/') == fromBase))
                        "[[$toVault:$toRef$suffix]]" else m.value
                }
                val updated = Relations.rewritePlain(relinked) {
                    if (it.removeSuffix(".md") != "$movedVault:$fromNorm") null
                    else "$toVault:" + if (it.endsWith(".md")) to else to.removeSuffix(".md")
                }
                if (updated != fc.text) runCatching { v.engine.write(path, updated, fc.revision, author) }
            }
        }
    }

    // The cross-vault link graph, cached by the combined HEADs of every vault.
    @Volatile private var fedCache: Pair<String, dev.svod.engine.graph.FederatedLinkGraph>? = null
    private val fedMutex = kotlinx.coroutines.sync.Mutex()
    private suspend fun federated(): dev.svod.engine.graph.FederatedLinkGraph {
        val keyParts = StringBuilder()
        val data = LinkedHashMap<String, Map<String, List<String>>>()
        for (v in vaults.all()) {
            keyParts.append(v.id).append('@').append(v.engine.head()).append('|')
            data[v.id] = linkIndex(v).targetsByPath() // cached per-note targets, caught up to HEAD
        }
        val key = keyParts.toString()
        fedCache?.let { if (it.first == key) return it.second }
        return fedMutex.withLock {
            fedCache?.let { if (it.first == key) return@withLock it.second } // re-check under lock
            dev.svod.engine.graph.FederatedLinkGraph.buildFromTargets(data).also { fedCache = key to it }
        }
    }

    /**
     * [cfg] as JSON with `syncBranch` always present (null when unset). [jsonFormat] omits nulls, but a client
     * tells a 1.32+ engine by this key and fails closed without it.
     */
    private fun withSyncBranchKey(cfg: SyncConfigDto): kotlinx.serialization.json.JsonObject {
        val obj = jsonFormat.encodeToJsonElement(SyncConfigDto.serializer(), cfg) as kotlinx.serialization.json.JsonObject
        return if ("syncBranch" in obj) obj else kotlinx.serialization.json.JsonObject(obj + ("syncBranch" to kotlinx.serialization.json.JsonNull))
    }

    private fun isSecretsRef(remote: String): Boolean = remote.trim().let { r ->
        r.startsWith("file:") || r.startsWith("env:") || r.startsWith("keychain:")
    }

    private fun buildTree(
        paths: List<String>,
        trash: Map<String, SvodEngine.TrashEntry> = emptyMap(),
        types: Map<String, String> = emptyMap(),
    ): TreeNodeDto {
        class M(val name: String, val path: String) {
            val children = LinkedHashMap<String, M>()
            var isFile = false
        }
        val root = M("", "")
        for (p in paths) {
            val parts = p.split('/')
            var cur = root
            val sb = StringBuilder()
            for ((i, part) in parts.withIndex()) {
                if (sb.isNotEmpty()) sb.append('/'); sb.append(part)
                cur = cur.children.getOrPut(part) { M(part, sb.toString()) }
                if (i == parts.lastIndex) cur.isFile = true
            }
        }
        fun toDto(m: M): TreeNodeDto =
            if (m.isFile && m.children.isEmpty()) TreeNodeDto(m.name, m.path, "file", originalPath = trash[m.path]?.originalPath, deletedAt = trash[m.path]?.deletedAt, memoryType = types[m.path])
            else TreeNodeDto(m.name, m.path, "dir", m.children.values.map { toDto(it) })
        return toDto(root)
    }
}

private fun io.ktor.server.application.ApplicationCall.path(): String? =
    request.queryParameters["path"]?.takeIf { it.isNotEmpty() }

private suspend fun io.ktor.server.application.ApplicationCall.notFound(what: String) =
    respond(HttpStatusCode.NotFound, ErrorDto("not_found", what))

private suspend fun io.ktor.server.application.ApplicationCall.badRequest(message: String) =
    respond(HttpStatusCode.BadRequest, ErrorDto("bad_request", message))

private suspend fun io.ktor.server.application.ApplicationCall.notImplemented(what: String) =
    respond(HttpStatusCode.NotImplemented, ErrorDto("not_implemented", "$what is not available in this build"))
