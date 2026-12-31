package dev.svod.engine.lifecycle

import dev.svod.engine.core.takeWhole
import dev.svod.engine.index.EmbedderConfig
import dev.svod.engine.index.EmbedderProvider
import dev.svod.engine.index.OnnxConfig
import dev.svod.engine.index.RerankerConfig
import dev.svod.engine.index.RerankerProvider
import dev.svod.engine.mcp.AgentRegistry
import dev.svod.engine.mcp.AgentRole
import dev.svod.engine.mcp.GrantResolver
import dev.svod.engine.mcp.GrantRole
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Centralized engine configuration, validated at startup. One file is the single place that
 * decides vault location, ports, embedder provider, and the agent tokens the MCP endpoint
 * accepts. Loopback is enforced here so the App API can never be misconfigured off 127.0.0.1 —
 * the one exception is a shared engine with TLS on both ports and personal keys (ADR-0019).
 */
@Serializable
data class SvodConfig(
    /** Legacy single-vault path. Synthesized into one default vault when [vaults] is empty. */
    val vaultPath: String? = null,
    /** Multi-vault configuration. When non-empty, takes precedence over [vaultPath]. */
    val vaults: List<VaultSettings> = emptyList(),
    /** Id of the default vault (used when a request omits a vault). Defaults to the first vault. */
    val defaultVault: String? = null,
    val host: String = "127.0.0.1",
    val appApiPort: Int = 7517,
    val mcpPort: Int = 7518,
    val embedder: EmbedderSettings = EmbedderSettings(),
    /** Optional second-stage reranker over search results (off by default). */
    val reranker: RerankerSettings = RerankerSettings(),
    val agents: List<AgentSettings> = emptyList(),
    /** Legacy single-vault sync remotes (folded into the synthesized default vault). */
    val syncRemotes: List<String> = emptyList(),
    /** Stable identifier for this host (used for its sync proposal branch). */
    val hostId: String = "local",
    /** This host is the canonical merge authority (only it creates merge commits). */
    val mergeAuthority: Boolean = false,
    /** Secret scanning before commit (blocks leaked credentials from entering git). */
    val secretScanning: Boolean = false,
    /**
     * Opt-in personal-data review: an agent's MCP write, edit or remember that adds an email address,
     * a `+` phone number, an IBAN or a card number is stored `provisional` and waits in the Memory
     * review queue, out of default recall, until a person approves it. Nothing is blocked; values are
     * never logged. A review aid, not a security boundary: an agent with write access can still delete
     * the note or strip the data.
     */
    val personalDataScanning: Boolean = false,
    /**
     * Opt-in operator rules (empty by default) checked on an agent's MCP write, edit and remember: a
     * `reject` match refuses the write, a `review` match stores the note `provisional` in the Memory
     * review queue. Only matches the call adds count. Results and the audit log carry rule names and
     * line numbers; the matched text is never logged.
     */
    val contentRules: List<ContentRuleSettings> = emptyList(),
    /** Optional TLS for the MCP endpoint. */
    val mcpTls: TlsSettings? = null,
    /** Externally reachable MCP URL (behind a proxy); `GET /agents` reports it as `mcpUrl` instead of the bind address. */
    val publicMcpUrl: String? = null,
    /**
     * Hosted engines set this: a sync/backup remote must then be an https URL naming a public DNS host
     * (see [dev.svod.engine.sync.RemoteGuard]), every HTTPS connection checks the address it reached
     * ([dev.svod.engine.sync.PinnedHttps]), and redirects are not followed. Default off: a LAN Gitea is legitimate.
     */
    val denyPrivateRemotes: Boolean = false,
    /** Auto-sync interval in seconds; 0 disables the background loop (manual sync only). */
    val syncIntervalSeconds: Int = 0,
    /** Optional off-site backup of every vault's canonical branch (disaster recovery). */
    val backup: BackupSettings? = null,
    /** Optional folder with a web viewer to serve at `/` instead of the built-in one (see [webViewer]). */
    val webViewerPath: String? = null,
    /** Automatic re-sync of registered external sources (off by default; manual sync always works). */
    val sourceSync: SourceSyncSettings = SourceSyncSettings(),
    /** Indexing behavior (startup blocking gate). */
    val indexing: IndexingSettings = IndexingSettings(),
    /** When false (default), `messy/` drafts are quarantined out of default recall (search + context_pack). */
    val includeMessyInRecall: Boolean = false,
    /** Derived thematic graph over the vault (communities + summaries). Off by default. */
    val graph: GraphSettings = GraphSettings(),
    /** How agent-written memory (`remember`) enters the vault. */
    val memory: MemorySettings = MemorySettings(),
    /** MCP session housekeeping. */
    val mcp: McpSettings = McpSettings(),
    /**
     * Optional TLS for the App API. Required (together with [users] and [mcpTls]) before [host] may
     * leave loopback: a shared engine on a server is reached over HTTPS with personal keys, never
     * over plain HTTP (ADR-0019).
     */
    val appApiTls: TlsSettings? = null,
    /**
     * A loopback request WITHOUT a key acts as the local UI (an admin). True by default so every
     * single-user installation keeps working unchanged; a shared engine sets it to false so that a
     * process on the same host (a reverse proxy, another user's shell) cannot act as admin.
     */
    val localAdmin: Boolean = true,
    /** People who may reach the App API with a personal key (ADR-0019). Managed at runtime via /api/v1/users. */
    val users: List<UserSettings> = emptyList(),
    /** Accept an OIDC ID token from the company identity provider as an App API bearer credential (ADR-0022). Null ⇒ off. */
    val oidc: OidcSettings? = null,
    /**
     * The web viewer at `/`. Null = on when [localAdmin] is true, true = on, false = nothing is served
     * at `/`, even with [webViewerPath] set.
     */
    val webViewer: Boolean? = null,
) {
    /** Whether the built-in viewer is served when no [webViewerPath] is set. */
    fun bundledViewerEnabled(): Boolean = webViewer ?: localAdmin

    /** The identity provider whose RS256 ID tokens are accepted; [jwksUri] null ⇒ discovered from [issuer]. */
    @Serializable
    data class OidcSettings(
        val issuer: String,
        val clientId: String,
        val jwksUri: String? = null,
        val emailClaim: String = "email",
        val requireEmailVerified: Boolean = true,
    )

    /**
     * One [contentRules] entry: [pattern] is a regex matched line by line, [action] is `reject` or
     * `review` (any case), and [paths] (folder prefixes) limits the rule; null applies it everywhere.
     */
    @Serializable
    data class ContentRuleSettings(
        val name: String,
        val pattern: String,
        val action: String,
        val paths: List<String>? = null,
    )

    /**
     * Configuration for the derived graph sidecar (`.svod/graph/`).
     *
     * **[enabled] defaults to false and [summaryProvider] to "none"**, mirroring [RerankerSettings]:
     * a fresh install behaves exactly as before, and neither a graph build nor any model call can
     * happen until the operator opts in.
     */
    @Serializable
    data class GraphSettings(
        val enabled: Boolean = false,
        /** Similarity neighbours kept per note. 0 ⇒ wikilink edges only. */
        val simEdgesPerNote: Int = 6,
        /** Minimum cosine for a similarity edge; below this the pair is treated as unrelated. */
        val simThreshold: Double = 0.75,
        /** Communities smaller than this are never summarised (noise, and one LLM call each). */
        val minCommunitySize: Int = 3,
        /** How many of the coarsest hierarchy levels get summaries; bounds the LLM call count. */
        val summariseTopLevels: Int = 1,
        val summaryProvider: String = "none",
        val summaryModel: String = "qwen2.5:7b-instruct",
        /** Defaults to the embedder's Ollama endpoint when null. */
        val summaryEndpoint: String? = null,
        val summaryInputChars: Int = 12_000,
        val summaryTimeoutSeconds: Int = 120,
        /** Build once at startup when the sidecar is missing or stale. Off by default. */
        val rebuildOnStartup: Boolean = false,
        /**
         * Attach notes written after a build to the existing themes, on each index sync — no LLM, no
         * re-clustering. Off by default; without it the thematic map describes the vault as of the
         * last full build only.
         */
        val incremental: Boolean = false,
        /**
         * Minimum cosine for attaching a new note to an existing theme. Null ⇒ reuse [simThreshold].
         *
         * Worth setting separately: [simThreshold] tuned high (0.88) deliberately leaves ~17% of
         * notes off the map, and attachment inherits that — measured, a real new note had no
         * neighbour above 0.88 and never appeared. Attachment is classification against a partition
         * that already exists, not structure-forming, so it can use a lower bar without changing any
         * community.
         */
        val attachThreshold: Double? = null,
        /**
         * Minutes between forced full rebuilds. Null/0 ⇒ time alone never triggers one.
         *
         * The safety net for slow, steady drift that never crosses [rebuildAfterAttached].
         */
        val rebuildIntervalMinutes: Int? = null,
        /**
         * Attached notes at or above which a full rebuild is due. Null/0 ⇒ drift alone never
         * triggers one.
         *
         * The honest trigger: a rebuild costs minutes of local LLM time, so it should fire because
         * the map has actually drifted, not because a clock ran out.
         */
        val rebuildAfterAttached: Int? = null,
        /**
         * Compose a coarse level's summary from its CHILD communities' summaries instead of from raw
         * note excerpts. Off by default — it multiplies the build's LLM call count (measured on the
         * real vault: 38 calls → ~354), in exchange for summaries that describe the whole group
         * rather than a sample of under ten notes.
         */
        val hierarchicalSummaries: Boolean = false,
    )
    /**
     * [requireReview] is the engine-wide default for agents that set no `requireReview` of their own
     * ([AgentSettings.requireReview] wins). False (default since 1.30.0) stores every `remember`ed
     * memory `active` at once, an UNCERTAIN one with `needs-review: true` so a person can still look
     * at it. True stores a fact/policy as `provisional`, hidden from recall until a person approves it
     * in the Svod app.
     */
    @Serializable
    data class MemorySettings(
        val requireReview: Boolean = false,
        /**
         * Model behind the opt-in `extract_memories` tool: "none" (default, the tool answers "not
         * configured") or "ollama". Extracted memories are always stored `provisional`.
         */
        val extractionProvider: String = "none",
        val extractionModel: String = dev.svod.engine.graphrag.OllamaSummaryLlm.DEFAULT_MODEL,
        /** Null ⇒ the embedder's Ollama endpoint. */
        val extractionEndpoint: String? = null,
        val extractionTimeoutSeconds: Int = 120,
        /** Longer transcripts are refused, not truncated. */
        val extractionMaxTranscriptChars: Int = 20000,
        /**
         * Opt-in: a `remember` whose content only makes sense inside the conversation that wrote it
         * (relative time, "as discussed above", a leading pronoun) is stored with `needs-review: true`
         * and the result lists the findings so the agent can rewrite it. Nothing is blocked.
         */
        val selfContainmentCheck: Boolean = false,
        /**
         * Each `context_pack` call records the paths it delivered, per agent, in the vault's audit log
         * (never the query or note text). False stops recording new deliveries; recorded ones stay.
         */
        val recallTrail: Boolean = true,
        /**
         * Opt-in: an agent's MCP write, edit, delete, move, promote or `remember` cannot change, remove
         * or retire a note a person approved or declined; the call is `denied`. People are not limited.
         */
        val protectReviewed: Boolean = false,
        /**
         * Opt-in: a person cannot approve a memory that an agent bound to them wrote or changed
         * (POST /api/v1/memory/review answers 403 `own_agent_proposal`). Declining and reopening are
         * not limited. Not a security boundary.
         */
        val separateReviewer: Boolean = false,
        /**
         * Opt-in: vault folder -> `users[].userId`. In a listed folder only those people and engine admins
         * may approve, decline or reopen through POST /api/v1/memory/review (403 `not_approver`). The most
         * specific folder wins; the map applies to every vault. Review actions only: not a security boundary.
         */
        val approvers: Map<String, List<String>> = emptyMap(),
    )
    /**
     * [sessionIdleMinutes]: a 2025-11-25 (session-based) MCP session with no request for this long is
     * closed and dropped; the client gets 404 on its next call and re-initializes. Stateless
     * 2026-07-28 requests keep no session and are not affected.
     */
    @Serializable
    data class McpSettings(
        val sessionIdleMinutes: Int = dev.svod.engine.mcp.SvodMcpServer.DEFAULT_SESSION_IDLE_MINUTES,
    )
    /**
     * [blockStartup]=false (default) binds the App API immediately and builds the semantic index in
     * the background (keyword search works at once); =true keeps the legacy behavior of waiting for
     * the full index before serving — useful only for batch/one-shot runs.
     */
    @Serializable
    data class IndexingSettings(
        val blockStartup: Boolean = false,
    )
    /**
     * Drives the background [dev.svod.engine.sources.SourceScheduler]. [onStartup] runs one full
     * source sync (all vaults) at boot; [intervalMinutes] (>0) then re-syncs on that cadence. Both
     * off ⇒ no scheduler (sources sync only when an endpoint is called).
     */
    @Serializable
    data class SourceSyncSettings(
        val onStartup: Boolean = false,
        val intervalMinutes: Int? = null,
    )
    /**
     * Off-site backup destination. [remote] is a git remote URL (or a `Secrets` ref to one);
     * credentials must NOT be inline in the URL — supply them via the remote's credential helper
     * or a `Secrets` reference, so they never sit in plaintext config. Each vault's canonical
     * branch is pushed to `refs/svod/backup/<vaultId>` on this remote.
     *
     * Auto-backup (opt-in, drives [dev.svod.engine.sync.BackupScheduler], only runs when [enabled]):
     * [backupOnStartup] backs up once shortly after the engine is ready; [backupIntervalMinutes]
     * (>0) then backs up on that cadence; [backupOnChange] backs up after vault writes settle
     * (a short quiet period). All off ⇒ backup runs only on POST /api/v1/backup/now.
     *
     * **Two-way sync (opt-in, [syncEnabled]).** When set (and [enabled] with a [remote]), the vault
     * is a *synced* vault: the same [remote] is the bidirectional sync bus, the canonical ref is
     * `refs/svod/sync/<vaultId>`, and the one-way backup push (`refs/svod/backup/<vaultId>`) is
     * retired — the canonical sync ref IS the off-site copy. [syncIntervalMinutes] (default 3 when
     * null) is the background poll cadence; sync also runs on POST /api/v1/sync/now and debounced
     * after local writes settle.
     *
     * **[syncBranch]** (null = unchanged default). When set, the two-way sync uses the plain branch
     * `refs/heads/<syncBranch>` on the remote as its canonical ref instead of `refs/svod/sync/<vaultId>`:
     * the push stays non-force, commits a person pushes there with plain git are merged like a peer's,
     * and the force "mirror" to `main` is never done (it would destroy their commits).
     */
    @Serializable
    data class BackupSettings(
        val remote: String,
        val enabled: Boolean = true,
        val backupOnStartup: Boolean = false,
        val backupIntervalMinutes: Int? = null,
        val backupOnChange: Boolean = false,
        val syncEnabled: Boolean = false,
        val syncIntervalMinutes: Int? = null,
        val syncBranch: String? = null,
    ) {
        /** This vault replicates two-way (sync subsumes one-way backup) — needs an enabled remote. */
        fun isSynced(): Boolean = syncEnabled && enabled && remote.isNotBlank()
    }
    /** One vault: its own git repo, lock, index, and sync configuration. */
    @Serializable
    data class VaultSettings(
        val id: String,
        val path: String,
        val name: String? = null,
        val syncRemotes: List<String> = emptyList(),
        val hostId: String = "local",
        val mergeAuthority: Boolean = false,
        val syncIntervalSeconds: Int = 0,
        /** This vault's own off-site backup remote (each environment can back up to its own server). */
        val backup: BackupSettings? = null,
        /**
         * Published read-only for MCP: agents may only call reader tools on this vault, whatever their grant.
         * People on the App API, sync pulls, source sync and the file watcher can still change it.
         */
        val readOnly: Boolean = false,
    )

    @Serializable
    data class EmbedderSettings(
        /** `local-onnx` (a.k.a. `onnx-local`), `local-ollama` (a.k.a. `ollama`), `remote-openai`, `none`. */
        val provider: String = "onnx-local",
        val onnxModelId: String = "multilingual-e5-small",
        val onnxLocalPath: String? = null,
        val ollamaModel: String = "zylonai/multilingual-e5-large",
        val ollamaEndpoint: String = "http://127.0.0.1:11434",
        /** Generic endpoint for `local-ollama` / `remote-openai` (overrides the provider-specific default). */
        val endpoint: String? = null,
        /** Generic model for `local-ollama` / `remote-openai` (overrides the provider-specific default). */
        val model: String? = null,
        /** OpenAI-compatible API key as a `Secrets` ref (env:/file:/keychain:) — never a raw key. */
        val apiKeyRef: String? = null,
        /** Cap of concurrent low-priority background embedding workers. */
        val maxThreads: Int = 2,
        /** Max texts per embedder call / per remote POST. null ⇒ auto (32 local, 96 remote). */
        val batchSize: Int? = null,
        /** Per-request timeout for HTTP providers, seconds (generous for serverless cold starts). */
        val requestTimeoutSeconds: Int = 60,
        /**
         * Frontmatter `type` values whose notes are keyword-indexed but never embedded (case-insensitive).
         * The default skips captured session transcripts, which search and recall never return.
         * An empty list embeds every note.
         */
        val skipTypes: List<String> = listOf("session"),
    )

    /**
     * Second-stage reranking (cross-encoder over the fused candidates). [provider] `remote` posts to
     * a TEI-compatible `/rerank` endpoint; `none` (default) disables it. [apiKeyRef] is a `Secrets`
     * ref (env:/file:/keychain:), never a raw key. [topK] bounds how many top candidates are
     * re-scored per query.
     */
    @Serializable
    data class RerankerSettings(
        /*
         * Default OFF — on quality it earns its place (real-vault nDCG@10 0.390 -> 0.483), and on
         * latency it does not, by a wide margin.
         *
         * Measured on the live engine, same query, warm: 0.5s without, ~11s with (51s / 37s / 11s /
         * 11s across four consecutive runs). Isolated, 50 pairs of 2000-character passages cost
         * 1.8s, so roughly 5s of the live cost is NOT accounted for and was not chased down. Either
         * way a 20x slower interactive search is not shippable as a default.
         *
         * Turn it on per vault when the trade suits the use: batch or agent queries where a second
         * of latency buys a better answer. Reducing `topK` scales the cost about linearly (50 pairs
         * 1789ms, 20 pairs 720ms, 10 pairs 365ms) and is the first knob to reach for.
         */
        val provider: String = "none",
        val endpoint: String? = null,
        val model: String? = null,
        val apiKeyRef: String? = null,
        val topK: Int = 50,
        val requestTimeoutSeconds: Int = 30,
    )

    /**
     * One MCP agent. In JSON each `vaults` entry is a bare vault id (⇒ `writer`, the pre-ADR-0020
     * form) or `{vault, role}`; [AgentSettingsSerializer] folds the object form into [vaults] +
     * [vaultRoles] on read and back on write, so a config without roles round-trips byte-for-byte.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.KeepGeneratedSerializer
    @Serializable(with = AgentSettingsSerializer::class)
    data class AgentSettings(
        val token: String,
        val agentId: String,
        val role: String,
        val name: String? = null,
        val email: String? = null,
        /** Vault ids this agent may access. Empty ⇒ the default vault only. */
        val vaults: List<String> = emptyList(),
        /** Optional system prompt surfaced to the UI (config-only metadata; not threaded into AgentSpec). */
        val prompt: String? = null,
        /** Whether this agent's fact/policy memories wait for a person's approval. Null ⇒ `memory.requireReview`. */
        val requireReview: Boolean? = null,
        /**
         * The person this agent acts for: a `users[].userId` (ADR-0020). Its writes are authored by that
         * person, with a `Svod-Agent: <agentId>` trailer. Null ⇒ unbound, authored by the agent as before.
         */
        val user: String? = null,
        /** Explicit role per granted vault (`reader` | `writer` | `maintainer`), from `{vault, role}` entries. */
        val vaultRoles: Map<String, String> = emptyMap(),
        /**
         * Optional allowlist of MCP tool names this agent is offered (within its role). Null ⇒ every tool
         * the role allows; tools outside the list fail like unknown tools.
         */
        val tools: List<String>? = null,
        /**
         * Optional vault folders (such as `projects/x`) this agent may write in; every mutating tool refuses
         * a path outside them. Null ⇒ anywhere. Reads are not limited, and it never widens the role.
         */
        val writePaths: List<String>? = null,
        /**
         * Optional ISO-8601 instant (such as `2027-03-31T00:00:00Z`) from which MCP refuses this agent's
         * token. Null ⇒ never expires. Kept as a string so the config round-trips unchanged.
         */
        val expiresAt: String? = null,
    ) {
        /**
         * This agent with its grants narrowed to [keep]. Roles of dropped vaults go with them; if that
         * would leave an agent that HAD explicit roles with none, its remaining vaults are written as
         * `writer` so it stays under role enforcement — otherwise dropping a vault would silently hand
         * it back the legacy full tool set, `promote` included (ADR-0020 review).
         */
        fun narrowedTo(keep: List<String>): AgentSettings {
            val roles = vaultRoles.filterKeys { it in keep }
            val stillOptedIn = roles.ifEmpty { if (vaultRoles.isNotEmpty() && user == null) keep.associateWith { GrantRole.WRITER.label } else roles }
            return copy(vaults = keep, vaultRoles = stillOptedIn)
        }
    }

    /**
     * One person with App API access. [keyRef] is a `Secrets` ref (env:/file:/keychain:) to the
     * personal key — never the key itself; [UserController] writes `file:` refs. [admin] manages
     * the engine (and implicitly reaches every vault); [grants] give per-vault READER/EDITOR access.
     */
    @Serializable
    data class UserSettings(
        val userId: String,
        val name: String,
        val email: String? = null,
        val keyRef: String,
        val admin: Boolean = false,
        val grants: List<VaultGrant> = emptyList(),
    )

    /** `role` is `READER` or `EDITOR` (see [USER_ROLES]). */
    @Serializable
    data class VaultGrant(val vault: String, val role: String)

    /** Optional TLS for the MCP endpoint (remote agents reach MCP over HTTPS). Passwords are secret refs. */
    @Serializable
    data class TlsSettings(
        val keystorePath: String,
        val keystorePassword: String,
        val keyAlias: String,
        val keyPassword: String,
    )

    /**
     * The resolved vault list: explicit [vaults], else a single vault synthesized from the legacy
     * [vaultPath] (folding in the legacy sync fields). Empty only if neither is configured.
     */
    fun resolvedVaults(): List<VaultSettings> =
        if (vaults.isNotEmpty()) vaults
        else listOfNotNull(vaultPath?.let {
            VaultSettings(defaultVault ?: "default", it, null, syncRemotes, hostId, mergeAuthority, syncIntervalSeconds)
        })

    fun defaultVaultId(): String = defaultVault ?: resolvedVaults().firstOrNull()?.id ?: "default"

    /** The configured sync remotes for [vaultId] (empty when sync is not configured for it). */
    fun syncRemotesFor(vaultId: String): List<String> =
        resolvedVaults().firstOrNull { it.id == vaultId }?.syncRemotes ?: emptyList()

    /** The auto-sync interval (seconds) configured for [vaultId]; 0 ⇒ manual only. */
    fun syncIntervalSecondsFor(vaultId: String): Int =
        resolvedVaults().firstOrNull { it.id == vaultId }?.syncIntervalSeconds ?: 0

    /** This host's id for [vaultId]'s sync proposals. */
    fun hostIdFor(vaultId: String): String =
        resolvedVaults().firstOrNull { it.id == vaultId }?.hostId ?: hostId

    /** Backup destination for [vaultId]: its own remote, else the global [backup] (back-compat). */
    fun backupFor(vaultId: String): BackupSettings? =
        resolvedVaults().firstOrNull { it.id == vaultId }?.backup ?: backup

    /** Sync role for [vaultId]: `authority` (merge authority), `follower` (has peers), or `solo`. */
    fun roleFor(vaultId: String): String {
        if (syncRemotesFor(vaultId).isEmpty()) return "solo"
        val authority = resolvedVaults().firstOrNull { it.id == vaultId }?.mergeAuthority ?: mergeAuthority
        return if (authority) "authority" else "follower"
    }

    /**
     * Agent and user grants naming a vault that is not configured (same wording as [validate]) —
     * left behind when a vault was removed by hand or by an engine older than 1.26.0.
     */
    fun staleGrants(): List<String> {
        val ids = resolvedVaults().map { it.id }.toSet()
        return agents.flatMap { a -> a.vaults.filter { it !in ids }.map { v -> "agent '${a.agentId}' is granted unknown vault '$v'" } } +
            users.flatMap { u -> u.grants.filter { it.vault !in ids }.map { g -> "user '${u.userId}' is granted unknown vault '${g.vault}'" } }
    }

    /**
     * The [validate] errors that refuse a start. On a loopback (local, single-user) engine a
     * [staleGrants] entry is only a WARN: it opens nothing that exists, and refusing to start over it
     * left launchd respawning a dead engine after a self-update (2026-09-23). A shared engine
     * (off loopback, personal keys) keeps every error fatal — its grants are its access control.
     */
    fun startupErrors(): List<String> {
        val errors = validate()
        if (host !in LOOPBACK) return errors
        val stale = staleGrants().toSet()
        if (stale.isNotEmpty()) {
            org.slf4j.LoggerFactory.getLogger(SvodConfig::class.java)
                .warn("config has grants to vaults that no longer exist (ignored; remove them from the config):\n - {}", stale.joinToString("\n - "))
        }
        return errors - stale
    }

    /** All configuration problems, empty when valid. */
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        val resolved = resolvedVaults()
        if (resolved.isEmpty()) errors += "no vault configured (set vaultPath or vaults)"
        if (resolved.any { it.id.isBlank() }) errors += "vault ids must be non-blank"
        if (resolved.any { it.path.isBlank() }) errors += "vault paths must be non-blank"
        val ids = resolved.map { it.id }
        if (ids.size != ids.toSet().size) errors += "vault ids must be unique"
        if (defaultVault != null && defaultVault !in ids) errors += "defaultVault '$defaultVault' is not among vault ids $ids"
        for (a in agents) for (v in a.vaults) if (v !in ids) errors += "agent '${a.agentId}' is granted unknown vault '$v'"
        if (host !in LOOPBACK) {
            // Leaving loopback is allowed only for a shared engine: encrypted on both ports and with
            // at least one person who can authenticate (ADR-0019). Anything less is the old error.
            if (appApiTls == null) errors += "host '$host' is not loopback: appApiTls is required to expose the App API"
            if (mcpTls == null) errors += "host '$host' is not loopback: mcpTls is required to expose MCP"
            if (users.isEmpty()) errors += "host '$host' is not loopback: at least one user (users[]) is required"
            // On a shared host every other shell account is "loopback" too; the keyless admin door must be shut.
            if (localAdmin) errors += "host '$host' is not loopback: localAdmin must be false (a keyless loopback caller would be admin)"
        }
        if (!localAdmin && users.none { it.admin }) errors += "localAdmin=false requires at least one admin user, or nobody can administer the engine"
        val userIds = users.map { it.userId }
        if (userIds.size != userIds.toSet().size) errors += "user ids must be unique"
        val keyRefs = users.map { it.keyRef }
        if (keyRefs.any { it.isBlank() }) errors += "user keyRefs must be non-blank"
        // A bare value would be the key itself — and GET /users echoes keyRef, which must never be the key.
        for (u in users) if (u.keyRef.isNotBlank() && SECRET_REF_PREFIXES.none { u.keyRef.startsWith(it) }) {
            errors += "user '${u.userId}' keyRef must be a reference (env:, file: or keychain:), never the key itself"
        }
        if (keyRefs.size != keyRefs.toSet().size) errors += "user keyRefs must be unique"
        for (u in users) {
            if (!USER_ID.matches(u.userId)) errors += "user id '${u.userId}' must match ${USER_ID.pattern}"
            if (u.name.isBlank()) errors += "user '${u.userId}' must have a name"
            for (g in u.grants) {
                if (g.vault !in ids) errors += "user '${u.userId}' is granted unknown vault '${g.vault}'"
                if (USER_ROLES.none { it.equals(g.role, ignoreCase = true) }) errors += "user '${u.userId}' role must be one of $USER_ROLES, was '${g.role}'"
            }
            if (u.grants.map { it.vault }.let { it.size != it.toSet().size }) errors += "user '${u.userId}' grants a vault twice"
        }
        oidc?.let { oidc ->
            val uri = runCatching { java.net.URI(oidc.issuer.trim()) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val issuerHost = uri?.host?.removePrefix("[")?.removeSuffix("]")?.lowercase()
            if (!(scheme == "https" || (scheme == "http" && issuerHost in LOOPBACK))) {
                errors += "oidc.issuer must be an https URL (http only for a loopback host), was '${oidc.issuer}'"
            }
            if (oidc.clientId.isBlank()) errors += "oidc.clientId must be non-blank"
            val emails = users.mapNotNull { it.email?.trim()?.lowercase()?.takeIf { e -> e.isNotEmpty() } }
            if (emails.size != emails.toSet().size) errors += "user emails must be unique (case-insensitive) when oidc is set"
        }
        if (appApiPort !in 0..65535) errors += "appApiPort out of range: $appApiPort"
        if (mcpPort !in 0..65535) errors += "mcpPort out of range: $mcpPort"
        // port 0 = ephemeral (any free port); only fixed ports must differ.
        if (appApiPort != 0 && appApiPort == mcpPort) errors += "appApiPort and mcpPort must differ ($appApiPort)"
        if (PROVIDERS.none { it.equals(embedder.provider, ignoreCase = true) }) {
            errors += "embedder.provider must be one of $PROVIDERS, was '${embedder.provider}'"
        }
        if (embedder.maxThreads < 1) errors += "embedder.maxThreads must be >= 1, was ${embedder.maxThreads}"
        embedder.batchSize?.let { if (it < 1) errors += "embedder.batchSize must be >= 1, was $it" }
        if (embedder.requestTimeoutSeconds < 1) errors += "embedder.requestTimeoutSeconds must be >= 1, was ${embedder.requestTimeoutSeconds}"
        if (RERANKER_PROVIDERS.none { it.equals(reranker.provider, ignoreCase = true) }) {
            errors += "reranker.provider must be one of $RERANKER_PROVIDERS, was '${reranker.provider}'"
        }
        if (reranker.topK < 1) errors += "reranker.topK must be >= 1, was ${reranker.topK}"
        if (reranker.requestTimeoutSeconds < 1) errors += "reranker.requestTimeoutSeconds must be >= 1, was ${reranker.requestTimeoutSeconds}"
        // A typo would otherwise silently leave extract_memories answering "not configured".
        if (EXTRACTION_PROVIDERS.none { it.equals(memory.extractionProvider, ignoreCase = true) }) {
            errors += "memory.extractionProvider must be one of $EXTRACTION_PROVIDERS, was '${memory.extractionProvider}'"
        }
        if (memory.extractionTimeoutSeconds < 1) errors += "memory.extractionTimeoutSeconds must be >= 1, was ${memory.extractionTimeoutSeconds}"
        if (memory.extractionMaxTranscriptChars < 1) errors += "memory.extractionMaxTranscriptChars must be >= 1, was ${memory.extractionMaxTranscriptChars}"
        val tokens = agents.map { it.token }
        if (tokens.any { it.isBlank() }) errors += "agent tokens must be non-blank"
        if (tokens.size != tokens.toSet().size) errors += "agent tokens must be unique"
        if (agents.map { it.agentId }.let { it.size != it.toSet().size }) errors += "agent ids must be unique"
        for (a in agents) {
            if (ROLES.none { it.equals(a.role, ignoreCase = true) }) errors += "agent '${a.agentId}' role must be one of $ROLES, was '${a.role}'"
            // ADR-0020: a user binding must name a configured person; a role must be a known one and
            // belong to a vault the agent is actually granted.
            a.user?.let { if (it !in userIds) errors += "agent '${a.agentId}' is bound to unknown user '$it'" }
            for ((v, r) in a.vaultRoles) {
                if (GrantRole.parse(r) == null) errors += "agent '${a.agentId}' role for vault '$v' must be one of ${GrantRole.LABELS}, was '$r'"
                if (v !in a.vaults) errors += "agent '${a.agentId}' has a role for vault '$v' it is not granted"
            }
            a.tools?.let { listed ->
                if (listed.isEmpty()) errors += "agent '${a.agentId}' tools must list at least one tool (omit it for all tools)"
                val known = GrantResolver.REQUIRED.keys
                for (t in listed) if (t !in known) errors += "agent '${a.agentId}' lists unknown tool '$t'; known: ${known.sorted()}"
            }
            a.expiresAt?.let { e ->
                if (parseExpiresAt(e) == null) errors += "agent '${a.agentId}' expiresAt must be $EXPIRES_AT_HINT, was '$e'"
            }
            a.writePaths?.let { p ->
                val label = "agent '${a.agentId}' writePaths"
                if (p.isEmpty()) errors += "$label must list at least one folder (omit it for anywhere)"
                else if (p.any { it.isBlank() }) errors += "$label must be non-blank"
                else if (p.any { it != it.trim() }) errors += "$label must not start or end with spaces"
                else if (p.any { f -> f.any { it in "*?[" } }) errors += "$label must be folders, not globs"
                else if (p.any { dev.svod.engine.core.VaultPath.ofOrNull(it) == null }) errors += "$label must be valid vault folders (no '.' or '..', no reserved top level)"
            }
        }
        for ((folder, ids) in memory.approvers) {
            val label = "memory.approvers folder '$folder'"
            if (folder.isBlank()) errors += "memory.approvers folders must be non-blank"
            else if (folder != folder.trim()) errors += "$label must not start or end with spaces"
            else if (folder.any { it in "*?[" }) errors += "$label: keys must be folders, not globs"
            else if (dev.svod.engine.core.VaultPath.ofOrNull(folder) == null) errors += "$label: keys must be valid vault folders (no '.' or '..', no reserved top level)"
            if (ids.isEmpty()) errors += "$label must list at least one user (omit it for anyone)"
            for (id in ids) if (id !in userIds) errors += "$label names unknown user '$id'"
        }
        memory.approvers.keys.groupBy { dev.svod.engine.memory.ReviewApprovers.normalize(it) }
            .filter { it.key != null && it.value.size > 1 }
            .forEach { errors += "memory.approvers keys ${it.value} name the same folder" }
        if (syncRemotes.isNotEmpty() && hostId.isBlank()) errors += "hostId must be set when syncRemotes is configured"
        if (mcp.sessionIdleMinutes < 1) errors += "mcp.sessionIdleMinutes must be >= 1, was ${mcp.sessionIdleMinutes}"
        backup?.let { b ->
            if (b.remote.isBlank()) errors += "backup.remote must be non-blank"
            else if (remoteHasInlineCredentials(b.remote)) {
                errors += "backup.remote must not embed credentials inline; use a credential helper or a Secrets ref"
            }
            b.backupIntervalMinutes?.let { if (it < 0) errors += "backup.backupIntervalMinutes must be >= 0, was $it" }
            b.syncIntervalMinutes?.let { if (it < 0) errors += "backup.syncIntervalMinutes must be >= 0, was $it" }
            b.syncBranch?.let { name -> syncBranchError(name)?.let { errors += "backup.syncBranch $it" } }
        }
        errors += contentRuleErrors()
        return errors
    }

    /** Problems in [contentRules]; a pattern is never echoed, only the rule's name. */
    private fun contentRuleErrors(): List<String> {
        val errors = mutableListOf<String>()
        val names = contentRules.map { it.name }
        names.groupingBy { it }.eachCount().filter { it.value > 1 && it.key.isNotBlank() }.keys
            .forEach { errors += "contentRules names must be unique: '$it' appears more than once" }
        for (r in contentRules) {
            if (r.name.isBlank()) {
                errors += "contentRules entries must have a non-blank name"
                continue
            }
            if (!CONTENT_RULE_NAME.matches(r.name)) errors += "contentRules name '${r.name.takeWhole(64)}' must match ${CONTENT_RULE_NAME.pattern}"
            val label = "contentRules '${r.name.takeWhole(64)}'"
            if (r.pattern.isBlank()) {
                errors += "$label pattern must be non-blank"
            } else {
                try {
                    // A pattern that matches empty text (`x*`, `a|`) matches every line of every write.
                    if (Regex(r.pattern).containsMatchIn("")) errors += "$label pattern must not match empty text"
                } catch (e: java.util.regex.PatternSyntaxException) {
                    errors += "$label pattern is not valid regex: ${e.description}"
                }
            }
            if (CONTENT_RULE_ACTIONS.none { it.equals(r.action, ignoreCase = true) }) {
                errors += "$label action must be one of $CONTENT_RULE_ACTIONS, was '${r.action.takeWhole(32)}'"
            }
            r.paths?.let { p ->
                if (p.isEmpty()) errors += "$label paths must list at least one folder (omit it for all paths)"
                else if (p.any { it.isBlank() }) errors += "$label paths must be non-blank"
                // Folders are matched literally, so a glob would silently never match.
                else if (p.any { f -> f.any { it in "*?[" } }) errors += "$label paths must be folders, not globs"
            }
        }
        return errors
    }

    /** Path of the default vault (back-compat helper; multi-vault callers use [resolvedVaults]). */
    fun vault(): Path = Paths.get(resolvedVaults().first { it.id == defaultVaultId() }.path)

    fun toEmbedderConfig(): EmbedderConfig {
        val provider = when (embedder.provider.lowercase()) {
            "none" -> EmbedderProvider.NONE
            "ollama", "local-ollama" -> EmbedderProvider.OLLAMA
            "openai", "remote-openai" -> EmbedderProvider.OPENAI
            else -> EmbedderProvider.ONNX_LOCAL // "onnx-local" / "local-onnx"
        }
        // Generic endpoint/model (new schema) override the provider-specific legacy fields.
        // Remote providers default to a larger batch (fewer POSTs ⇒ fewer serverless cold starts).
        val isRemote = provider == EmbedderProvider.OPENAI
        return EmbedderConfig(
            provider = provider,
            onnx = OnnxConfig(embedder.onnxModelId, embedder.onnxLocalPath?.let { Paths.get(it) }),
            ollamaModel = embedder.model ?: embedder.ollamaModel,
            ollamaEndpoint = embedder.endpoint ?: embedder.ollamaEndpoint,
            openaiModel = embedder.model ?: dev.svod.engine.index.OpenAiEmbedder.DEFAULT_MODEL,
            openaiEndpoint = embedder.endpoint ?: dev.svod.engine.index.OpenAiEmbedder.DEFAULT_ENDPOINT,
            openaiApiKeyRef = embedder.apiKeyRef,
            maxThreads = embedder.maxThreads,
            batchSize = embedder.batchSize ?: if (isRemote) 96 else 32,
            requestTimeoutSeconds = embedder.requestTimeoutSeconds,
            skipTypes = embedder.skipTypes.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
        )
    }

    fun toRerankerConfig(): RerankerConfig {
        val provider = when (reranker.provider.lowercase()) {
            "remote", "remote-tei", "tei" -> RerankerProvider.REMOTE
            "local-onnx", "onnx-local" -> RerankerProvider.LOCAL_ONNX
            else -> RerankerProvider.NONE
        }
        // `model` means different things per provider: a remote endpoint's model name vs a local
        // model id that ModelManager must have a pin for. Defaulting it per provider keeps a
        // provider switch from silently carrying the other one's model across.
        val defaultModel = when (provider) {
            RerankerProvider.LOCAL_ONNX -> dev.svod.engine.index.OnnxLocalReranker.DEFAULT_MODEL
            else -> dev.svod.engine.index.RemoteReranker.DEFAULT_MODEL
        }
        val model = reranker.model ?: defaultModel
        return RerankerConfig(
            provider = provider,
            endpoint = reranker.endpoint ?: dev.svod.engine.index.RemoteReranker.DEFAULT_ENDPOINT,
            model = model,
            onnx = dev.svod.engine.index.OnnxConfig(modelId = model),
            // API key is a Secrets reference only — resolved here, never accepted/stored raw.
            apiKey = reranker.apiKeyRef?.takeIf { it.isNotBlank() }?.let { dev.svod.engine.security.Secrets.resolve(it) },
            topK = reranker.topK,
            requestTimeoutSeconds = reranker.requestTimeoutSeconds,
        )
    }

    fun toGraphConfig(): dev.svod.engine.graphrag.GraphConfig {
        val provider = when (graph.summaryProvider.lowercase()) {
            "ollama", "local-ollama" -> dev.svod.engine.graphrag.SummaryProvider.OLLAMA
            else -> dev.svod.engine.graphrag.SummaryProvider.NONE
        }
        return dev.svod.engine.graphrag.GraphConfig(
            enabled = graph.enabled,
            simEdgesPerNote = graph.simEdgesPerNote,
            simThreshold = graph.simThreshold,
            minCommunitySize = graph.minCommunitySize,
            summariseTopLevels = graph.summariseTopLevels,
            summaryInputChars = graph.summaryInputChars,
            rebuildOnStartup = graph.rebuildOnStartup,
            incremental = graph.incremental,
            attachThreshold = graph.attachThreshold,
            hierarchicalSummaries = graph.hierarchicalSummaries,
            summary = dev.svod.engine.graphrag.SummaryLlmConfig(
                provider = provider,
                model = graph.summaryModel,
                // Reuse the embedder's Ollama endpoint by default — one server, one place to configure.
                endpoint = graph.summaryEndpoint ?: embedder.endpoint ?: embedder.ollamaEndpoint,
                requestTimeoutSeconds = graph.summaryTimeoutSeconds,
            ),
        )
    }

    fun toMemoryExtractorConfig(): dev.svod.engine.memory.MemoryExtractionConfig {
        val provider = when (memory.extractionProvider.lowercase()) {
            "ollama", "local-ollama" -> dev.svod.engine.memory.MemoryExtractionProvider.OLLAMA
            else -> dev.svod.engine.memory.MemoryExtractionProvider.NONE
        }
        return dev.svod.engine.memory.MemoryExtractionConfig(
            provider = provider,
            model = memory.extractionModel,
            // embedder.endpoint is an OpenAI-compatible URL under remote-openai: falling back to it would
            // post the conversation to a remote host. Only an Ollama-style endpoint is a safe default.
            endpoint = memory.extractionEndpoint
                ?: embedder.endpoint?.takeUnless { embedder.provider.lowercase() in setOf("remote-openai", "openai") }
                ?: embedder.ollamaEndpoint,
            timeoutSeconds = memory.extractionTimeoutSeconds,
            maxTranscriptChars = memory.extractionMaxTranscriptChars,
        )
    }

    fun toAgentSpecs(): List<AgentRegistry.AgentSpec> = agents.map { a ->
        val role = if (a.role.equals("WRITE", ignoreCase = true)) AgentRole.WRITE else AgentRole.READ_ONLY
        // A user-bound agent writes as the person (ADR-0020); an unbound one exactly as before.
        val person = a.user?.let { uid -> users.firstOrNull { it.userId == uid } }
        AgentRegistry.AgentSpec(
            token = dev.svod.engine.security.Secrets.resolve(a.token), // supports env:/file: refs
            agentId = a.agentId,
            role = role,
            name = person?.name ?: a.name ?: a.agentId,
            email = person?.let { it.email ?: "${it.userId}@users.svod.local" } ?: a.email ?: "${a.agentId}@agents.svod.local",
            vaults = a.vaults.ifEmpty { listOf(defaultVaultId()) },
            requireReview = a.requireReview,
            userId = person?.userId,
            grantRoles = a.vaultRoles.mapNotNull { (v, r) -> GrantRole.parse(r)?.let { v to it } }.toMap(),
            tools = a.tools,
            writePaths = a.writePaths,
            // Fails closed: an unparseable value counts as expired, never as "never expires".
            expiresAt = a.expiresAt?.let { parseExpiresAt(it) ?: java.time.Instant.EPOCH },
        )
    }

    /** App API principals. Resolves each `keyRef` now, so a broken ref fails at load, not at login. */
    /**
     * A user whose keyRef cannot be resolved (file deleted, env var unset) is SKIPPED with a
     * warning, not fatal: they simply cannot authenticate. Failing the whole list would let one
     * broken sibling block every admin operation — and leave disk and memory divergent, because
     * the controller persists config before it reloads the registry.
     */
    fun toUserSpecs(): List<dev.svod.engine.api.UserRegistry.UserSpec> = users.mapNotNull { u ->
        val key = runCatching { dev.svod.engine.security.Secrets.resolve(u.keyRef) }.getOrElse { e ->
            val log = org.slf4j.LoggerFactory.getLogger(SvodConfig::class.java)
            if (u.admin) {
                log.warn("ADMIN user '{}' skipped: keyRef '{}' cannot be resolved ({}). Nobody can administer this engine through that account until the key file exists.", u.userId, u.keyRef, e.message)
            } else {
                log.warn("user '{}' skipped: keyRef '{}' cannot be resolved ({})", u.userId, u.keyRef, e.message)
            }
            return@mapNotNull null
        }
        dev.svod.engine.api.UserRegistry.UserSpec(
            key = key,
            userId = u.userId,
            name = u.name,
            email = u.email ?: "${u.userId}@users.svod.local",
            oidcEmail = u.email,
            admin = u.admin,
            grants = u.grants.associate { g ->
                g.vault to (if (g.role.equals("EDITOR", ignoreCase = true)) dev.svod.engine.api.VaultRole.EDITOR else dev.svod.engine.api.VaultRole.READER)
            },
        )
    }

    companion object {
        val LOOPBACK = setOf("127.0.0.1", "::1", "localhost")
        val SECRET_REF_PREFIXES = listOf("env:", "file:", "keychain:")
        val USER_ROLES = listOf("READER", "EDITOR")
        val USER_ID = Regex("^[a-z0-9][a-z0-9_-]*$")
        val CONTENT_RULE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        val CONTENT_RULE_ACTIONS = listOf("reject", "review")

        /** `agents[].expiresAt` as an instant, or null when it is not an ISO-8601 instant. */
        fun parseExpiresAt(s: String): java.time.Instant? = runCatching { java.time.Instant.parse(s) }.getOrNull()
        const val EXPIRES_AT_HINT = "an ISO-8601 instant such as 2027-03-31T00:00:00Z"

        // `user:password@host` userinfo in a URL-style remote (https://, ssh://, git://). The scp
        // form `git@host:path` carries a username but no password and is the normal ssh form, so it
        // is allowed; an embedded password (`:` before the `@` of the authority) is not.
        private val URL_SCHEME_REMOTE = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://([^/@]*)@""")

        /**
         * True when [remote] is a literal URL that embeds a password in its userinfo. `Secrets`
         * refs (`env:`/`file:`/`keychain:`) are exempt — the credential lives outside the value.
         */
        fun remoteHasInlineCredentials(remote: String): Boolean {
            if (remote.startsWith("env:") || remote.startsWith("file:") || remote.startsWith("keychain:")) return false
            val userinfo = URL_SCHEME_REMOTE.find(remote)?.groupValues?.get(1) ?: return false
            return ':' in userinfo // password present (user:pass@)
        }

        /**
         * Why [name] cannot be a sync branch, or null when it is fine. Stricter than "valid for git" where
         * a name would be dangerous on a command line or in a refspec, or mangled by a git host: empty, a leading
         * `-` or `+`, `HEAD`, `@`, a `refs/` prefix, non-ASCII, whitespace/control characters, `..`, `@{`, a
         * trailing `/` or `.lock`, plus git's own ref-name rules (`Repository.isValidRefName("refs/heads/<name>")`).
         */
        fun syncBranchError(name: String): String? = when {
            name.isEmpty() -> "must not be empty"
            name.startsWith("-") -> "must not start with '-'"
            name.startsWith("+") -> "must not start with '+'"
            name == "HEAD" -> "must not be HEAD"
            name == "@" -> "must not be '@'"
            name.startsWith("refs/") -> "must be a branch name, not a ref (drop 'refs/heads/')"
            name.any { it.code > 0x7e } -> "must be ASCII"
            name.any { it.isWhitespace() || it.isISOControl() } -> "must not contain whitespace or control characters"
            ".." in name -> "must not contain '..'"
            "@{" in name -> "must not contain '@{'"
            name.endsWith("/") -> "must not end with '/'"
            name.endsWith(".lock") -> "must not end with '.lock'"
            !org.eclipse.jgit.lib.Repository.isValidRefName("refs/heads/$name") -> "is not a valid git branch name"
            else -> null
        }

        // Strips a `user:password@` (or `user@`) authority from a URL-style remote, leaving
        // `scheme://host/path`. A `Secrets` ref or scp-form `git@host:path` is returned unchanged.
        private val URL_USERINFO = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@]*@""")

        /** Redact any credentials embedded in a remote URL so it is safe to surface to a client. */
        fun redactRemote(remote: String): String = URL_USERINFO.replace(remote) { it.groupValues[1] }

        val PROVIDERS = listOf("onnx-local", "local-onnx", "ollama", "local-ollama", "remote-openai", "openai", "none")
        val RERANKER_PROVIDERS = listOf("none", "remote", "remote-tei", "tei", "local-onnx", "onnx-local")
        val EXTRACTION_PROVIDERS = listOf("none", "ollama", "local-ollama")
        val ROLES = listOf("READ_ONLY", "WRITE")

        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

        fun load(path: Path): SvodConfig {
            require(Files.isRegularFile(path)) { "config file not found: $path" }
            val text = Files.readString(path)
            return try {
                json.decodeFromString(serializer(), text)
            } catch (e: ConfigShapeException) {
                throw e
            } catch (e: SerializationException) {
                // The parser's message quotes the input, which may hold a token: never carry it or the cause along.
                throw SerializationException(safeParseMessage(e, text))
            }
        }

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        private fun safeParseMessage(e: SerializationException, text: String): String {
            // Only names from the config schema and list indexes are kept, so a path can never carry config text.
            val field = PARSE_PATH.findAll(e.message.orEmpty()).lastOrNull()?.groupValues?.get(1).orEmpty()
                .let { PATH_STEP.findAll(it) }.map { it.value }
                .takeWhile { it.startsWith("[") || it.drop(1) in FIELD_NAMES }
                .joinToString("").removePrefix(".")
            val where = if (field.isEmpty()) "" else " in $field"
            if (e is kotlinx.serialization.MissingFieldException) {
                return "missing required field$where: " + e.missingFields.joinToString(", ")
            }
            val offset = PARSE_OFFSET.find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            if (offset == null || offset !in 0..text.length) return "a value has the wrong type or form$where"
            val before = text.substring(0, offset)
            val line = before.count { it == '\n' } + 1
            val column = offset - before.lastIndexOf('\n')
            return "syntax or type error at line $line, column $column"
        }

        private val PARSE_OFFSET = Regex("""at offset (\d+)""")
        private val PARSE_PATH = Regex("""at (?:path|element): \$((?:\.\w+|\[\d+])+)""")
        private val PATH_STEP = Regex("""\.\w+|\[\d+]""")

        /** Every field name the config schema knows. */
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        private val FIELD_NAMES: Set<String> by lazy {
            fun names(d: kotlinx.serialization.descriptors.SerialDescriptor): List<String> =
                (0 until d.elementsCount).flatMap { listOf(d.getElementName(it)) + names(d.getElementDescriptor(it)) }
            names(serializer().descriptor).toSet()
        }

        fun loadOrThrowValidated(path: Path): SvodConfig {
            val config = load(path)
            val errors = config.startupErrors()
            require(errors.isEmpty()) { "invalid config $path:\n - " + errors.joinToString("\n - ") }
            return config
        }

        fun default(vaultPath: Path): SvodConfig = SvodConfig(vaultPath = vaultPath.toString())

        fun toJson(config: SvodConfig): String = json.encodeToString(serializer(), config)
    }
}

/** A config parse error written by the engine itself: it quotes no config text, so [SvodConfig.load] keeps it. */
private class ConfigShapeException(message: String) : SerializationException(message)

/**
 * `agents[].vaults` accepts a bare vault id or `{vault, role}` (ADR-0020). On read, objects become
 * their id in `vaults` plus an entry in `vaultRoles` (a missing role means `writer`). On write, a
 * vault with a role goes back out as `{vault, role}` and `vaultRoles` disappears, so a config that
 * never used roles is written exactly as before.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object AgentSettingsSerializer : JsonTransformingSerializer<SvodConfig.AgentSettings>(SvodConfig.AgentSettings.generatedSerializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val obj = element as? JsonObject ?: return element
        val vaults = obj["vaults"] as? JsonArray ?: return element
        if (vaults.none { it is JsonObject }) return element
        val ids = mutableListOf<JsonElement>()
        val roles = linkedMapOf<String, JsonElement>()
        (obj["vaultRoles"] as? JsonObject)?.let { roles.putAll(it) }
        for (entry in vaults) {
            if (entry is JsonObject) {
                val id = (entry["vault"] as? JsonPrimitive)?.contentOrNull
                    ?: throw ConfigShapeException("agents[].vaults entry must be a vault id or {\"vault\": id, \"role\": role}")
                ids += JsonPrimitive(id)
                roles[id] = entry["role"]?.jsonPrimitive ?: JsonPrimitive(GrantRole.WRITER.label)
            } else ids += entry
        }
        return JsonObject(obj + mapOf("vaults" to JsonArray(ids), "vaultRoles" to JsonObject(roles)))
    }

    override fun transformSerialize(element: JsonElement): JsonElement {
        val obj = element as? JsonObject ?: return element
        val roles = obj["vaultRoles"] as? JsonObject ?: return element
        val vaults = (obj["vaults"] as? JsonArray).orEmpty().map { v ->
            val id = (v as? JsonPrimitive)?.contentOrNull
            val role = id?.let { roles[it] }
            if (role == null) v else JsonObject(mapOf("vault" to v, "role" to role))
        }
        return JsonObject(obj - "vaultRoles" + ("vaults" to JsonArray(vaults)))
    }
}
