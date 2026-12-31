package dev.svod.engine.lifecycle

import dev.svod.engine.api.AppApiServer
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.mcp.AgentRegistry
import dev.svod.engine.mcp.AuditLog
import dev.svod.engine.mcp.RateLimiter
import dev.svod.engine.mcp.SvodTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A running Svod engine: the assembled, lifecycle-managed node. [start] validates config, opens
 * every configured vault (each acquiring its own exclusive lock), brings up the MCP endpoint, the
 * App API (routing to vaults), then flips readiness on.
 *
 * [shutdown] is graceful and ordered: stop accepting requests, then close every vault — which
 * stops its watcher/sync, closes its index, and drains its write-actor queue before releasing the
 * lock. Nothing in flight is lost; a committed write is always recoverable.
 */
class SvodNode private constructor(
    val config: SvodConfig,
    private val vaults: VaultManager,
    val eventBus: EventBus,
    private val mcp: dev.svod.engine.mcp.SvodMcpServer.Running,
    private val api: AppApiServer.Running,
    val backup: dev.svod.engine.sync.BackupService,
    private val sourceScheduler: dev.svod.engine.sources.SourceScheduler,
    private val backupScheduler: dev.svod.engine.sync.BackupScheduler,
    private val syncScheduler: dev.svod.engine.sync.SyncScheduler,
    private val graphScheduler: dev.svod.engine.graphrag.GraphScheduler,
    private val sourceWatch: dev.svod.engine.sources.SourceWatchManager,
    private val ready: AtomicBoolean,
    private val ownsScope: CoroutineScope,
) : AutoCloseable {

    val appApiPort: Int get() = api.port
    val mcpPort: Int get() = mcp.port
    fun isReady(): Boolean = ready.get()

    /** The default vault's engine (back-compat convenience for single-vault callers/tests). */
    val engine: SvodEngine get() = vaults.default().engine

    /** Trigger one reconcile across every vault (no-op where sync isn't configured). */
    suspend fun sync() {
        for (vc in vaults.contexts()) syncScheduler.syncNow(vc.id).await()
    }

    @Volatile
    private var stopped = false

    fun shutdown() {
        if (stopped) return
        stopped = true
        ready.set(false)
        // 1. stop accepting new work
        runCatching { sourceScheduler.stop() }
        runCatching { backupScheduler.stop() }
        runCatching { syncScheduler.stop() }
        runCatching { graphScheduler.stop() }
        runCatching { sourceWatch.stop() }
        runCatching { api.stop() }
        runCatching { mcp.stop() }
        // 2. close every vault: watcher + peers, then index, then the engine (drains the queue).
        runCatching { vaults.close() }
    }

    override fun close() = shutdown()

    companion object {
        /** The engine version: the Gradle `version`, generated into GRADLE_VERSION at build time. */
        const val ENGINE_VERSION = GRADLE_VERSION

        /**
         * Run one reconcile cycle for [id] when it is a synced vault (its remote resolves), recording
         * the success markers (lastSyncedAt/head) for the UI + restart. Returns null when [id] is not
         * a synced vault. Shared by POST /sync/now, the [SyncScheduler], and [sync].
         */
        private suspend fun runSync(
            vaults: VaultManager,
            backup: dev.svod.engine.sync.BackupService,
            id: String,
        ): dev.svod.engine.sync.SyncEngine.Result? {
            val remote = backup.syncRemote(id) ?: return null
            val vc = vaults.context(id) ?: return null
            val res = vc.sync(remote, backup.syncBranch(id))
            if (res.status == dev.svod.engine.sync.SyncEngine.Status.inSync) {
                backup.recordSyncSuccess(id, res.head, res.lastSyncedAt ?: java.time.Instant.now().toString())
            }
            return res
        }

        fun start(config: SvodConfig, scope: CoroutineScope? = null, configPath: java.nio.file.Path? = null): SvodNode {
            val errors = config.startupErrors()
            require(errors.isEmpty()) { "invalid config:\n - " + errors.joinToString("\n - ") }

            val workScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val eventBus = EventBus()
            // A stable, persistent per-machine id: commits record it as the committer and the conflict
            // UI shows "edited on <machineA> vs <machineB>". An explicit config.hostId still wins.
            val hostId = HostIdentity.resolve(config.hostId)
            val vaults = VaultManager.open(config, workScope, eventBus, hostId)
            try {
                // Per-agent vault scoping: each vault has its own tool set (own engine/index/audit).
                // A call selects its target vault (default = the agent's first grant); the MCP layer
                // enforces the agent's grant, so a multi-grant agent can reach every granted vault and
                // an ungranted vault is denied.
                val registry = AgentRegistry(config.toAgentSpecs())
                val rateLimiter = RateLimiter.default()
                val defaultId = vaults.defaultId()
                // Mutable: a vault created at runtime gets its tool set here, or the MCP layer answers
                // not_found for a vault that GET /vaults happily lists.
                val toolsByVault = java.util.concurrent.ConcurrentHashMap<String, SvodTools>()
                // Built once; constructing it does no network I/O, so a stopped model cannot affect startup.
                val extractionConfig = config.toMemoryExtractorConfig()
                val extractor = dev.svod.engine.memory.MemoryExtractors.create(extractionConfig)
                // Set once the App API has bound its port, which may be 0 in the config.
                val reviewViewer = java.util.concurrent.atomic.AtomicReference<String?>(null)
                fun toolsFor(vc: VaultContext): SvodTools {
                    val audit = AuditLog(vc.engine.root.resolve(".svod").resolve("audit").resolve("audit.log"))
                    return SvodTools(
                        vc.engine, vc.index, audit, rateLimiter, eventBus, graph = vc.graph, vaultId = vc.id,
                        requireReview = config.memory.requireReview,
                        extractor = extractor, maxTranscriptChars = extractionConfig.maxTranscriptChars,
                        personalDataScanner = dev.svod.engine.security.PersonalDataScanner(config.personalDataScanning),
                        contentRuleScanner = dev.svod.engine.security.ContentRuleScanner.from(config.contentRules),
                        selfContainmentScanner = dev.svod.engine.memory.SelfContainmentScanner(config.memory.selfContainmentCheck),
                        protectReviewed = config.memory.protectReviewed,
                        // A review link names no vault: it is for the default one, which the viewer opens first.
                        reviewViewerUrl = { if (vc.id == defaultId) reviewViewer.get() else null },
                        agentEmails = dev.svod.engine.agentEmails(config),
                        recallTrail = config.memory.recallTrail,
                    )
                }
                for (vc in vaults.contexts()) toolsByVault[vc.id] = toolsFor(vc)

                val ready = AtomicBoolean(false)
                // Per-vault backup: each vault gets its own remote + persistence (a runtime PUT is
                // saved to that vault's .svod/backup.json and survives a restart, taking precedence
                // over the startup config; falls back to a per-vault or global config remote).
                fun backupBindingFor(vc: VaultContext): dev.svod.engine.sync.BackupService.Binding {
                    val store = BackupConfigStore(vc.engine.root)
                    val persisted = store.load()
                    // A persisted runtime config (incl. backup schedule + sync toggle) wins over startup.
                    val effective = persisted?.let {
                        SvodConfig.BackupSettings(it.remote, it.enabled, it.backupOnStartup, it.backupIntervalMinutes, it.backupOnChange, it.syncEnabled, it.syncIntervalMinutes, it.syncBranch)
                    } ?: config.backupFor(vc.id)
                    return dev.svod.engine.sync.BackupService.Binding(
                        vc.id, vc.engine.root, effective, store,
                        persisted?.lastBackupAt, persisted?.lastBackupHead, persisted?.lastSyncedAt, persisted?.lastSyncedHead,
                    )
                }
                // denyPrivateRemotes also checks the address every HTTPS sync/backup connection really reached.
                dev.svod.engine.sync.PinnedHttps.enable(config.denyPrivateRemotes)
                val backup = dev.svod.engine.sync.BackupService(vaults.contexts().map { backupBindingFor(it) }, dev.svod.engine.sync.RemoteGuard(config.denyPrivateRemotes))
                // Per-source filesystem auto-sync: a watcher re-syncs each autoSync source shortly after
                // its files change. Built before the API so the API can query "is it watching?" and ask
                // it to reconcile after a register/PATCH/remove.
                val sourceWatch = dev.svod.engine.sources.SourceWatchManager(
                    workScope, eventBus,
                    vaults.contexts().map { dev.svod.engine.sources.SourceWatchManager.Vault(it.id, it.engine, it.engine.root) },
                )

                // Keep every per-vault registry in step with runtime vault create/delete. Without this
                // a new vault is listed by GET /vaults but has no backup binding (PUT /settings/backup
                // silently no-ops), no MCP tools (agents get not_found) and no source watching — all of
                // which only appear to work again after a restart.
                vaults.addListener(object : VaultManager.Listener {
                    override fun onVaultRegistered(vc: VaultContext) {
                        toolsByVault[vc.id] = toolsFor(vc)
                        backup.register(backupBindingFor(vc))
                        sourceWatch.addVault(
                            dev.svod.engine.sources.SourceWatchManager.Vault(vc.id, vc.engine, vc.engine.root),
                        )
                    }

                    override fun onVaultUnregistered(id: String) {
                        toolsByVault.remove(id)
                        backup.unregister(id)
                        sourceWatch.removeVault(id)
                    }
                })

                val ecView = config.toEmbedderConfig()
                // One shared, mutable config holder so the runtime controllers (embedder, vault
                // creation) persist edits onto each other's state instead of clobbering.
                val configStore = ConfigStore(config, configPath)
                val agentController = AgentController(configStore, registry, config.host)
                // People (ADR-0019): personal keys → principals with per-vault roles. Key files live
                // next to the config (a config-less embed falls back to ~/.svod/secrets).
                val secretsDir = configPath?.toAbsolutePath()?.parent?.resolve("secrets")
                    ?: java.nio.file.Paths.get(System.getProperty("user.home"), ".svod", "secrets")
                val configDir = secretsDir.parent
                val userActivity = dev.svod.engine.api.UserActivity(configDir.resolve("user-activity.json"))
                val apiAudit = dev.svod.engine.api.ApiAuditLog(configDir.resolve("audit-api.log"))
                val userRegistry = dev.svod.engine.api.UserRegistry(config.toUserSpecs())
                val vaultCreator = VaultController(vaults, configStore, workScope, eventBus, hostId) { cfg ->
                    registry.reload(cfg.toAgentSpecs())
                    userRegistry.reload(cfg.toUserSpecs())
                }
                val userController = UserController(configStore, userRegistry, secretsDir, agentRegistry = registry)
                val secretStore = SecretStore(secretsDir)
                val embedderControl = EmbedderController(vaults, configStore, dev.svod.engine.sync.RemoteGuard(config.denyPrivateRemotes), secretStore)
                val appApiTls = config.appApiTls?.let { t ->
                    val ks = dev.svod.engine.security.Keystores.load(
                        java.nio.file.Paths.get(t.keystorePath),
                        dev.svod.engine.security.Secrets.resolve(t.keystorePassword).toCharArray(),
                    )
                    AppApiServer.Tls(ks, t.keyAlias,
                        dev.svod.engine.security.Secrets.resolve(t.keystorePassword).toCharArray(),
                        dev.svod.engine.security.Secrets.resolve(t.keyPassword).toCharArray())
                }
                val updateService = UpdateService(
                    currentAppVersion = ENGINE_VERSION,
                    releaseFetcher = UpdateService.productionFetcher(),
                )
                // Two-way sync driver: startup + interval poll + on-change debounce, per synced vault.
                // Built before the API (POST /sync/now runs through it) and started after it.
                val syncScheduler = dev.svod.engine.sync.SyncScheduler(
                    workScope, backup, { id -> runSync(vaults, backup, id) }, eventBus,
                )

                // Built before the API so /metrics can report its live sessions; started after it.
                val mcpServer = dev.svod.engine.mcp.SvodMcpServer(
                    { vid -> toolsByVault[vid] }, defaultId, registry, host = config.host,
                    requireReview = config.memory.requireReview,
                    sessionIdleTtl = java.time.Duration.ofMinutes(config.mcp.sessionIdleMinutes.toLong()),
                    // Read live, like toolsByVault: a vault deleted and re-created at runtime under the
                    // same id must not keep (or miss) the flag from the startup config.
                    readOnlyVaults = { configStore.config.resolvedVaults().filter { it.readOnly }.mapTo(HashSet()) { it.id } },
                    publicMcpUrl = config.publicMcpUrl,
                )
                val api = AppApiServer(
                    vaults = vaults,
                    eventBus = eventBus,
                    config = AppApiServer.Config(
                        host = config.host,
                        embedderProvider = ecView.providerName,
                        embedderModel = ecView.modelName,
                        embedderEndpoint = ecView.endpointOrNull,
                        webViewerPath = config.webViewerPath.takeIf { config.webViewer != false },
                        bundledViewer = config.bundledViewerEnabled(),
                        localAdmin = config.localAdmin,
                        tls = appApiTls,
                        memoryRequireReview = config.memory.requireReview,
                        memorySeparateReviewer = config.memory.separateReviewer,
                        memoryApprovers = config.memory.approvers,
                        publicMcpUrl = config.publicMcpUrl,
                        denyPrivateRemotes = config.denyPrivateRemotes,
                    ),
                    readiness = { ready.get() },
                    embedderControl = embedderControl,
                    vaultCreator = vaultCreator,
                    vaultRemover = vaultCreator,
                    agentAdmin = agentController,
                    updateAdmin = updateService,
                    users = userRegistry,
                    userAdmin = userController,
                    secrets = secretStore,
                    activity = userActivity,
                    audit = apiAudit,
                    oidc = config.oidc?.let {
                        dev.svod.engine.security.OidcVerifier(
                            it.issuer, it.clientId, it.jwksUri, it.emailClaim, it.requireEmailVerified,
                            dev.svod.engine.security.OidcVerifier.httpFetcher(),
                        )
                    },
                    lastAgentRequestAt = { registry.lastAuthenticatedAt },
                    backup = backup,
                    syncConfig = { vc ->
                        val b = backup.configOf(vc.id)
                        val synced = b?.isSynced() == true
                        val redacted = b?.let { dev.svod.engine.lifecycle.SvodConfig.redactRemote(it.remote) }
                        val st = vc.syncStatus()
                        dev.svod.engine.api.SyncConfigDto(
                            backupRemote = redacted,
                            backupEnabled = b?.enabled ?: false,
                            backupOnStartup = b?.backupOnStartup ?: false,
                            backupIntervalMinutes = b?.backupIntervalMinutes,
                            backupOnChange = b?.backupOnChange ?: false,
                            lastBackupAt = backup.lastBackupAt(vc.id),
                            lastBackupHead = backup.lastBackupHead(vc.id),
                            // When synced, the same remote IS the bidirectional bus → surface it as the peer.
                            syncPeers = if (synced && redacted != null) listOf(redacted) else config.syncRemotesFor(vc.id).map { dev.svod.engine.lifecycle.SvodConfig.redactRemote(it) },
                            role = if (synced) "synced" else config.roleFor(vc.id),
                            hostId = hostId,
                            syncEnabled = synced,
                            syncIntervalMinutes = b?.syncIntervalMinutes,
                            syncBranch = b?.syncBranch,
                            lastError = (vc as? VaultContext)?.syncEngine?.lastError,
                            syncStatus = st?.syncStatus,
                            lastSyncedAt = backup.lastSyncedAt(vc.id),
                        )
                    },
                    vaultStatus = { vc ->
                        // A sync dot shows for vaults that have peers OR a backup/sync remote configured.
                        if (config.syncRemotesFor(vc.id).isEmpty() && backup.configOf(vc.id) == null) null
                        else {
                            val st = vc.syncStatus()
                            dev.svod.engine.api.SyncStatusDto(
                                role = if (backup.isSynced(vc.id)) "synced" else config.roleFor(vc.id),
                                lastHead = st?.lastHead,
                                conflicts = st?.conflicts ?: (vc.conflicts?.all()?.size ?: 0),
                                syncStatus = st?.syncStatus,
                                lastSyncedAt = backup.lastSyncedAt(vc.id),
                            )
                        }
                    },
                    syncNow = { vc -> syncScheduler.syncNow(vc.id).await() },
                    syncStart = { vc -> backup.isSynced(vc.id).also { if (it) syncScheduler.syncNow(vc.id) } },
                    syncRunStatus = { vc ->
                        val run = syncScheduler.running(vc.id)
                        val last = (vc as? VaultContext)?.syncEngine
                        val live = syncScheduler.isRunning(vc.id)
                        dev.svod.engine.api.SyncRunStatusDto(
                            vault = vc.id,
                            synced = backup.isSynced(vc.id),
                            running = live,
                            trigger = run?.trigger,
                            startedAt = run?.startedAt,
                            phase = if (live) last?.phase else null,
                            pending = syncScheduler.pending(vc.id),
                            syncStatus = if (live) "syncing" else last?.lastResult?.status?.name,
                            head = last?.lastResult?.head,
                            conflicts = last?.lastResult?.conflicts ?: 0,
                            lastError = last?.lastError,
                            lastSyncedAt = backup.lastSyncedAt(vc.id),
                        )
                    },
                    sourceWatching = { vc, sourceId -> sourceWatch.isWatching(vc.id, sourceId) },
                    reconcileSourceWatchers = { vc -> sourceWatch.reconcile(vc.id) },
                    syncEngineOf = { vc -> (vc as? VaultContext)?.syncEngine?.takeIf { backup.isSynced(vc.id) } },
                    mcpLiveSessions = mcpServer::liveSessions,
                ).start(config.appApiPort)
                reviewViewer.set(ConfigInit.reviewViewerUrl(config, api.port))

                val mcpTls = config.mcpTls?.let { t ->
                    val ks = dev.svod.engine.security.Keystores.load(
                        java.nio.file.Paths.get(t.keystorePath),
                        dev.svod.engine.security.Secrets.resolve(t.keystorePassword).toCharArray(),
                    )
                    dev.svod.engine.mcp.SvodMcpServer.Tls(ks, t.keyAlias,
                        dev.svod.engine.security.Secrets.resolve(t.keystorePassword).toCharArray(),
                        dev.svod.engine.security.Secrets.resolve(t.keyPassword).toCharArray())
                }
                val mcp = mcpServer.start(config.mcpPort, mcpTls)

                // Optional automatic re-sync of registered external sources (on-startup + interval).
                val sourceScheduler = dev.svod.engine.sources.SourceScheduler(
                    workScope, config.sourceSync.onStartup, config.sourceSync.intervalMinutes,
                ) {
                    for (vc in vaults.contexts()) {
                        val store = dev.svod.engine.sources.ExternalSourceStore(vc.engine.root)
                        val sync = dev.svod.engine.sources.SourceSync(vc.engine, store)
                        for (s in store.list()) sync.sync(s)
                    }
                }
                sourceScheduler.start()

                // Optional automatic backup (on-startup + interval + on-change), per vault, driven by
                // the same runtime config the App API exposes. Reuses the backup service above.
                val backupScheduler = dev.svod.engine.sync.BackupScheduler(workScope, backup, eventBus)
                backupScheduler.start()

                syncScheduler.start()

                // Periodic FULL graph rebuild. Incremental attachment keeps new notes reachable but
                // does not recompute the partition; without this the design's "a periodic rebuild
                // restores the truth" had nothing performing it. Off unless a trigger is configured.
                val graphScheduler = dev.svod.engine.graphrag.GraphScheduler(
                    workScope,
                    config.graph.rebuildIntervalMinutes,
                    config.graph.rebuildAfterAttached,
                ) { vaults.contexts().map { it.graph } }
                graphScheduler.start()

                // Start the FS watchers for every autoSync source (the global SourceScheduler above stays
                // as a coarse polling safety-net for hosts where native watching doesn't fire).
                sourceWatch.start()

                ready.set(true)
                eventBus.publish(dev.svod.engine.events.EventTypes.ENGINE_STATUS) { put("status", "ready") }
                return SvodNode(config, vaults, eventBus, mcp, api, backup, sourceScheduler, backupScheduler, syncScheduler, graphScheduler, sourceWatch, ready, workScope)
            } catch (t: Throwable) {
                vaults.close()
                throw t
            }
        }
    }
}
