package dev.svod.engine.api

import dev.svod.engine.memory.VaultLint
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** Wire DTOs for the App API. Field names/shapes mirror `contract/openapi.yaml`. */

@Serializable
data class HealthDto(val status: String = "ok")

@Serializable
data class ReadyDto(val ready: Boolean, val engine: Boolean, val index: Boolean)

@Serializable
data class ErrorDto(val error: String, val message: String)

@Serializable
data class FileContentDto(
    val path: String, val revision: String, val content: String,
    val author: AttributionDto? = null, val lastModifiedBy: AttributionDto? = null,
    /** Why default recall leaves the note out (contract 0.50.0, `GET /file` only). Empty is left out of the JSON. */
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val recallExclusions: List<RecallExclusionDto> = emptyList(),
)

@Serializable
data class RecallExclusionDto(
    val reason: String,
    val expiredAt: String? = null,
    val supersededBy: String? = null,
    val supersededByPath: String? = null,
)

@Serializable
data class AttributionDto(val name: String, val email: String, val agent: String? = null)

@Serializable
data class WriteRequestDto(val content: String, val expectedRevision: String? = null)

@Serializable
data class WriteResultDto(val path: String, val revision: String, val commit: String)

@Serializable
data class ConflictBodyDto(
    val path: String,
    val expected: String? = null,
    val current: String? = null,
    val currentContent: String? = null,
)

@Serializable
data class MoveRequestDto(val from: String, val to: String, val expectedRevision: String? = null, val toVault: String? = null)

@Serializable
data class MoveResultDto(
    val path: String, val revision: String, val commit: String, val rewrittenBacklinks: List<String>,
    /** Set for a move into another vault: that vault's id ([path]/[revision]/[commit] are there). */
    val toVault: String? = null,
    /** Set for a move into another vault: where the source copy went in the source vault's `.trash/`. */
    val sourceTrashPath: String? = null,
)

@Serializable
data class RestoreRequestDto(val trashPath: String, val to: String? = null)

@Serializable
data class RevertRequestDto(val path: String, val revision: String, val expectedRevision: String? = null)

@Serializable
data class TreeNodeDto(
    val name: String, val path: String, val type: String, val children: List<TreeNodeDto>? = null,
    /** `GET /trash` file nodes only: the path the note had before it was deleted, when history records it. */
    val originalPath: String? = null,
    /** `GET /trash` file nodes only: when the note was deleted (ISO-8601), when history records it. */
    val deletedAt: String? = null,
    /** `GET /tree` file nodes only: the note's frontmatter `type`, as the search index holds it. */
    val memoryType: String? = null,
)

@Serializable
data class CommitInfoDto(val commit: String, val author: String, val email: String, val epochSeconds: Long, val message: String, val agent: String? = null)

@Serializable
data class HistoryDto(val commits: List<CommitInfoDto>)

@Serializable
data class BlameLineDto(val line: Int, val text: String, val commit: String, val author: String, val email: String, val epochSeconds: Long, val agent: String? = null)

@Serializable
data class FileBlameDto(val path: String, val lines: List<BlameLineDto>)

@Serializable
data class PathChangeDto(val path: String, val kind: String, val oldPath: String? = null)

@Serializable
data class ChangeEntryDto(
    val commit: String, val author: String, val email: String, val epochSeconds: Long, val message: String,
    val agent: String? = null, val paths: List<PathChangeDto>, val pathCount: Int, val pathsTruncated: Boolean,
)

@Serializable
data class ChangesDto(val head: String? = null, val changes: List<ChangeEntryDto>, val nextCursor: String? = null)

@Serializable
data class DiffResultDto(val path: String, val from: String, val to: String, val diff: String)

@Serializable
data class SearchHitDto(
    val path: String,
    val heading: String,
    val snippet: String,
    val score: Double,
    val matchedKeyword: Boolean,
    val matchedSemantic: Boolean,
    val tags: List<String>,
    /** Vault this hit belongs to (useful for federated `across=true` search). */
    val vault: String? = null,
    /** Cheap ~4-chars/token estimate of this hit's snippet (same estimator as context_pack). Additive. */
    val tokens: Int = 0,
)

@Serializable
data class SearchResultDto(
    val mode: String,
    val hits: List<SearchHitDto>,
    /** Retrieval legs the result went without: `semantic`, `rerank` (contract 0.34.0). Empty when complete. */
    val degraded: List<String> = emptyList(),
    /**
     * Matching notes hidden by the default lifecycle hiding, reason → count (revoked / superseded /
     * expired / provisional). Null (left out of the JSON) when nothing was hidden.
     */
    val withheld: Map<String, Int>? = null,
)

@Serializable
data class GraphNodeDto(val id: String, val path: String)

@Serializable
data class GraphEdgeDto(val source: String, val target: String)

@Serializable
data class GraphDto(val nodes: List<GraphNodeDto>, val edges: List<GraphEdgeDto>, val unresolved: List<GraphEdgeDto>)

/**
 * One thematic community of the derived graph. [summary] is null when no summary provider was active
 * at build time — the community is still fully usable, labelled by [title].
 */
@Serializable
data class GraphCommunityDto(
    val id: String,
    val level: Int,
    val title: String,
    val summary: String? = null,
    val size: Int,
    val members: List<String>,
    /**
     * ADDED in 0.26.0. Members attached incrementally after this community was summarised, so a
     * reader can tell that [summary] describes slightly fewer notes than [size] counts.
     */
    val addedSinceSummary: Int = 0,
)

/** [stale] means the vault advanced past the build's HEAD; results are still served (design §8). */
@Serializable
data class GraphCommunitiesDto(
    val state: String,
    val stale: Boolean,
    val communities: List<GraphCommunityDto>,
)

@Serializable
data class OutlinkDto(val target: String, val resolved: String? = null)

@Serializable
data class RelationDto(val relation: String, val target: String, val resolved: String? = null)

@Serializable
data class RelatedFromDto(val relation: String, val path: String)

@Serializable
data class FileLinksDto(
    val path: String,
    val outlinks: List<OutlinkDto>,
    val backlinks: List<String>,
    val unresolved: List<String>,
    /** Cross-vault backlinks as global ids ("vault:path") — notes in OTHER vaults that link here. */
    val crossVaultBacklinks: List<String> = emptyList(),
    /** Frontmatter fields of this note that name another one. */
    val relations: List<RelationDto> = emptyList(),
    /** Notes of this vault whose frontmatter names this one. */
    val relatedFrom: List<RelatedFromDto> = emptyList(),
)

@Serializable
data class TagCountDto(val tag: String, val count: Int)

@Serializable
data class TagsDto(val tags: List<TagCountDto>)

@Serializable
data class SettingsDto(
    val vaultPath: String,
    val apiVersion: String,
    val embedderProvider: String,
    val embedderModel: String,
    val embedderDim: Int,
    val host: String,
    /** Structured embedder view (additive; preferred over the flat embedder* fields). */
    val embedder: EmbedderInfoDto,
    /** Active second-stage reranker (provider `none` when disabled). */
    val reranker: RerankerInfoDto,
    /** 0.37.0: how agent-written memory enters the vault. */
    val memory: MemorySettingsDto = MemorySettingsDto(),
)

/** `memory.requireReview` from the engine config: false ⇒ a remembered fact/policy is stored active. */
@Serializable
data class MemorySettingsDto(val requireReview: Boolean = true)

/** The active reranker, for the read-only settings view. */
@Serializable
data class RerankerInfoDto(
    val provider: String,
    val model: String,
    val active: Boolean,
)

/** The active embedder for a vault. [endpoint] is null for in-process providers (onnx/none). */
@Serializable
data class EmbedderInfoDto(val provider: String, val model: String, val endpoint: String? = null, val dimension: Int)

/** Background-embedding progress (drives the index.progress WS event + GET /index/status). */
@Serializable
data class EmbeddingStatusDto(
    val state: String, // idle | running | paused | error
    val done: Int,
    val total: Int,
    val provider: String,
    val model: String,
    val error: String? = null,
    /** Rolling embed throughput (chunks/sec) while running; null when idle/not yet measurable. */
    val ratePerSec: Double? = null,
    /** Estimated seconds remaining for the current pass; null when idle/not yet measurable. */
    val etaSeconds: Long? = null,
)

@Serializable
data class IndexStatusDto(
    val docCount: Int,
    val headIndexed: String? = null,
    val model: String,
    val dim: Int,
    /** True once BM25/keyword search is consistent with HEAD (semantic may still be filling). */
    val keywordReady: Boolean = true,
    val embedding: EmbeddingStatusDto,
)

/** Request to switch the active embedder (PUT /embedder, POST /embedder/test). */
@Serializable
data class EmbedderRequestDto(
    val provider: String,
    val model: String? = null,
    val endpoint: String? = null,
    /** API key as a Secrets ref only (env:/file:/keychain:) — a raw key is rejected. */
    val apiKeyRef: String? = null,
    val maxThreads: Int? = null,
)

/** Result of probing an embedder spec (POST /embedder/test). */
@Serializable
data class EmbedderTestResultDto(
    val ok: Boolean,
    val dimension: Int? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
)

/** Models a provider can serve (POST /embedder/models). Empty list ⇒ the UI falls back to manual entry. */
@Serializable
data class EmbedderModelsDto(
    val provider: String,
    val models: List<EmbedderModelOptionDto>,
)

/** One selectable model; [dimension] is included only when cheaply known (omitted otherwise). */
@Serializable
data class EmbedderModelOptionDto(
    val id: String,
    val dimension: Int? = null,
)

@Serializable
data class ConflictEntryDto(
    val path: String,
    val reasons: List<String> = emptyList(),
    // base/ours/theirs back a 3-way merge UI; any may be null (e.g. added on one side only).
    val base: String? = null,
    val ours: String? = null,
    val theirs: String? = null,
    val ts: Long = 0,
    /** 0.36.0: the incoming version tripped the secret scanner and was never written. */
    val quarantined: Boolean = false,
)

@Serializable
data class ConflictsDto(val conflicts: List<ConflictEntryDto>)

/**
 * One line of a vault's agent audit trail (`GET /api/v1/audit`). [seq] is the 1-based line number, a
 * stable paging cursor. [detail] carries rule names and commit ids, never matched secret values.
 */
@Serializable
data class AuditEntryDto(
    val seq: Long,
    /** ISO-8601 instant. */
    val ts: String,
    val tsMs: Long,
    val agentId: String,
    val tool: String,
    val outcome: String,
    val path: String? = null,
    val target: String? = null,
    val revision: String? = null,
    val detail: String? = null,
    /** Note paths a `recalled` entry delivered. */
    val paths: List<String>? = null,
)

/** One agent's deliveries of a note; times are ISO-8601 instants. */
@Serializable
data class RecallAgentDto(val agentId: String, val firstAt: String, val lastAt: String, val count: Int)

/** `GET /api/v1/audit/recalls`: which agents `context_pack` delivered [path] to, newest last delivery first. */
@Serializable
data class RecallTrailDto(
    val path: String,
    val agents: List<RecallAgentDto>,
    /** The earliest recorded delivery of any note; absent when nothing is recorded. */
    val recordedSince: String? = null,
    val skipped: Int,
)

/** A page of the audit trail, newest first. Pass [nextBefore] as `before` for the next (older) page. */
@Serializable
data class AuditPageDto(
    val entries: List<AuditEntryDto>,
    val total: Int,
    val skipped: Int,
    val nextBefore: Long? = null,
)

/** One lint finding, as in `svod-engine lint --json`: paths, link targets and dates only, never note bodies. */
@Serializable
data class LintFindingDto(
    val check: String,
    val level: String = "fail",
    val path: String,
    val message: String,
    val fix: String,
)

@Serializable
data class LintSummaryDto(
    val total: Int,
    val expired: Int,
    val expiringSoon: Int,
    val contradictions: Int,
    val stale: Int,
    val pendingReview: Int,
    val brokenLinks: Int,
    val duplicates: Int,
    val staleDays: Int,
    val reviewDays: Int,
)

/** `GET /api/v1/lint`: the `lint --json` report without `command`/`exitCode`. */
@Serializable
data class LintReportDto(val summary: LintSummaryDto, val findings: List<LintFindingDto>)

/** Counts the same way as the CLI's `lintReport` (contradictions = dangling + unresolved). */
fun lintReportDto(findings: List<VaultLint.Finding>, staleDays: Int, reviewDays: Int): LintReportDto {
    fun count(vararg kinds: VaultLint.Kind) = findings.count { it.kind in kinds }
    return LintReportDto(
        LintSummaryDto(
            total = findings.size,
            expired = count(VaultLint.Kind.EXPIRED),
            expiringSoon = count(VaultLint.Kind.EXPIRING_SOON),
            contradictions = count(VaultLint.Kind.DANGLING_CONTRADICTS, VaultLint.Kind.UNRESOLVED_CONTRADICTION),
            stale = count(VaultLint.Kind.STALE),
            pendingReview = count(VaultLint.Kind.PENDING_REVIEW),
            brokenLinks = count(VaultLint.Kind.BROKEN_LINK),
            duplicates = count(VaultLint.Kind.DUPLICATE),
            staleDays = staleDays,
            reviewDays = reviewDays,
        ),
        findings.map { LintFindingDto(VaultLint.label(it.kind), VaultLint.level(it.kind), it.path, it.detail, VaultLint.fix(it.kind)) },
    )
}

/**
 * How to settle a sync conflict. `resolution` (0.36.0): `content` (default) writes [content] through
 * the normal, secret-scanned write; `keepMine` keeps the local file as it is (or its absence);
 * `acceptIncoming` takes the incoming version — when that version was quarantined for secrets, only
 * with [acknowledgeSecrets] = true, and the override is audited.
 */
@Serializable
data class ResolveConflictRequestDto(
    val path: String,
    val content: String? = null,
    val expectedRevision: String? = null,
    val resolution: String = "content",
    val acknowledgeSecrets: Boolean = false,
)

/** Superset of [WriteResultDto]: revision/commit are set when the resolution wrote the file now (`content`). */
@Serializable
data class ResolveConflictResultDto(
    val path: String,
    val revision: String? = null,
    val commit: String? = null,
    val resolution: String = "content",
    val remainingConflicts: Int = 0,
)

@Serializable
data class ImportRequestDto(val source: String, val into: String? = null, val vault: String? = null, val followSymlinks: Boolean = false, val format: String? = null)

@Serializable
data class ImportResultDto(val imported: List<String>, val unchanged: List<String>, val skipped: List<String>)

@Serializable
data class RegisterSourceRequestDto(
    val path: String,
    val into: String? = null,
    val followSymlinks: Boolean = false,
    val prune: Boolean = false,
    val autoSync: Boolean = false,
    val writeBack: Boolean = false,
)

/** Partial update of a registered source; null fields are left unchanged. */
@Serializable
data class PatchSourceRequestDto(
    val autoSync: Boolean? = null,
    val followSymlinks: Boolean? = null,
    val prune: Boolean? = null,
    val writeBack: Boolean? = null,
)

@Serializable
data class ExternalSourceDto(
    val id: String,
    val path: String,
    val into: String,
    val followSymlinks: Boolean,
    val prune: Boolean,
    val autoSync: Boolean = false,
    /** Two-way: vault edits to synced paths flow back to the external files (0.20.0). */
    val writeBack: Boolean = false,
    /** Live, read-only: a filesystem watcher for this source is currently running. */
    val watching: Boolean = false,
    val lastSyncedAt: String? = null,
    /** Vault paths whose local edits blocked the external update at the last sync. */
    val conflicts: List<String> = emptyList(),
)

/** Resolve one conflicted synced path: `strategy` = "takeExternal" | "keepVault". */
@Serializable
data class SourceResolveRequest(val path: String, val strategy: String)

@Serializable
data class SourceSyncResultDto(
    val id: String,
    val created: List<String> = emptyList(),
    val updated: List<String> = emptyList(),
    val unchanged: List<String> = emptyList(),
    val conflicts: List<String> = emptyList(),
    val orphaned: List<String> = emptyList(),
    val deleted: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    /** Vault edits written back to the external files (writeBack sources, 0.20.0). */
    val pushed: List<String> = emptyList(),
    val error: String? = null,
)

@Serializable
data class VaultInfoDto(
    val id: String,
    val name: String,
    val default: Boolean,
    val sync: SyncStatusDto? = null,
    /** The caller's access to this vault: `admin` | `editor` | `reader` (0.30.0; absent on older engines). */
    val role: String? = null,
)

@Serializable
data class VaultsDto(val vaults: List<VaultInfoDto>)

/** Request to create a new vault at runtime (POST /api/v1/vaults). name/path are derived when null. */
@Serializable
data class CreateVaultRequest(val id: String, val name: String? = null, val path: String? = null)

/**
 * Result of DELETE /api/v1/vaults/{id}. [path] is the vault's on-disk directory that was removed
 * (filesDeleted=true) or that the caller should now dispose of, e.g. move to the OS Trash
 * (filesDeleted=false).
 */
@Serializable
data class DeleteVaultResultDto(val id: String, val path: String, val filesDeleted: Boolean)

@Serializable
data class WriteStatsDto(val count: Long, val avgMs: Double, val maxMs: Double, val lastMs: Double)

@Serializable
data class IndexLagDto(val docCount: Int, val head: String? = null, val indexedHead: String? = null, val lagging: Boolean)

@Serializable
data class SyncStatusDto(
    val role: String,
    val lastHead: String? = null,
    val conflicts: Int,
    /** Live sync state: inSync | syncing | conflicts | offline | error (null for non-synced vaults). */
    val syncStatus: String? = null,
    val lastSyncedAt: String? = null,
)

@Serializable
data class MetricsDto(
    val write: WriteStatsDto,
    val queueDepth: Int,
    val peakQueueDepth: Int,
    val index: IndexLagDto,
    val conflicts: Int,
    val sync: SyncStatusDto? = null,
)

/** `GET /api/v1/stats` (0.41.0): counters and timestamps only — no paths, titles, content or names. */
@Serializable
data class StatsDto(
    val version: String,
    val contract: String,
    val startedAt: String,
    val vaults: List<VaultStatsDto>,
    val agents: Int,
    val lastAgentRequestAt: String? = null,
)

@Serializable
data class VaultStatsDto(val id: String, val notes: Int, val bytes: Long, val lastCommitAt: String? = null)

// ---- Ops surface: per-vault backup / sync-config / maintenance (the UI's Sync & Backup panel) ----
// Wire shapes match FleetQ/svod-ui-macos exactly. Credentials in any remote URL are REDACTED before
// they leave the process (invariant: secrets never on the wire).

/**
 * Request to set a vault's backup destination and (optionally) its auto-backup schedule. [remote]
 * must be credential-free or a `Secrets` ref. The three schedule fields are additive and optional;
 * omitting one leaves that part of the schedule disabled (its default).
 */
@Serializable
data class BackupConfigRequestDto(
    val remote: String,
    val enabled: Boolean,
    val backupOnStartup: Boolean = false,
    val backupIntervalMinutes: Int? = null,
    val backupOnChange: Boolean = false,
    /** Two-way sync: when true the same [remote] is the bidirectional bus (one-way backup retired). */
    val syncEnabled: Boolean = false,
    /** Background sync poll cadence in minutes; null ⇒ engine default (3). */
    val syncIntervalMinutes: Int? = null,
    /** Sync through the plain branch `refs/heads/<syncBranch>` (non-force, no mirror to main); null ⇒ the default sync ref. */
    val syncBranch: String? = null,
)

/** A vault's sync + backup configuration (GET /sync/config; also the body PUT /settings/backup returns). */
@Serializable
data class SyncConfigDto(
    val backupRemote: String? = null,
    val backupEnabled: Boolean = false,
    /** Auto-backup schedule (all opt-in; only active when backupEnabled). */
    val backupOnStartup: Boolean = false,
    val backupIntervalMinutes: Int? = null,
    val backupOnChange: Boolean = false,
    /** Observable status: ISO-8601 instant + sha of the last successful backup (null until one runs). */
    val lastBackupAt: String? = null,
    val lastBackupHead: String? = null,
    val syncPeers: List<String> = emptyList(),
    val role: String? = null,        // "synced" | "authority" | "follower" | "solo"
    val hostId: String? = null,
    /** Two-way sync (subsumes one-way backup when on); same remote as [backupRemote]. */
    val syncEnabled: Boolean = false,
    val syncIntervalMinutes: Int? = null,
    /** The plain branch sync runs through; null ⇒ the default `refs/svod/sync/<vaultId>` ref. The API always sends the key (even null), see AppApiServer.withSyncBranchKey. */
    val syncBranch: String? = null,
    /** The last sync transport failure, credentials removed; null once a cycle succeeds. */
    val lastError: String? = null,
    /** Live sync state: inSync | syncing | conflicts | offline | error (null until first sync). */
    val syncStatus: String? = null,
    val lastSyncedAt: String? = null,
)

/** Ack for POST /api/v1/maintenance/reindex (index self-heal from git HEAD). */
@Serializable
data class MaintenanceAckDto(val started: Boolean, val docCount: Int? = null)

/**
 * Ack for POST /api/v1/backup/now. [head] = backup commit sha, null when there is nothing to back up.
 * [noChange] is true when the backup succeeded but had nothing new to push (already up to date) — still
 * [ok]=true; [ok]=false is reserved for real failures (auth, network, rejected push).
 */
@Serializable
data class BackupAckDto(val ok: Boolean, val head: String? = null, val noChange: Boolean = false)

/** Ack for POST /api/v1/sync/now. [conflicts] = merge conflicts surfaced (then visible via /conflicts). */
@Serializable
data class SyncAckDto(val ok: Boolean, val head: String? = null, val conflicts: Int? = null)

/**
 * GET /api/v1/sync/status, and the 202 body of POST /api/v1/sync/now in async mode (contract 0.35.0).
 * [running]/[trigger]/[startedAt]/[phase] describe the cycle in progress; [syncStatus]/[head]/
 * [conflicts]/[lastSyncedAt] the last finished one (while running, [syncStatus] is `syncing`).
 */
@Serializable
data class SyncRunStatusDto(
    val vault: String,
    /** Two-way sync is enabled for this vault. False ⇒ everything below is idle/empty. */
    val synced: Boolean = false,
    val running: Boolean = false,
    /** What started the running cycle: startup | poll | on-change | manual. */
    val trigger: String? = null,
    val startedAt: String? = null,
    /** Step of the running cycle: commit | fetch | merge | push. */
    val phase: String? = null,
    /** Another cycle is already due (writes landed mid-cycle, or the on-change delay is armed). */
    val pending: Boolean = false,
    /** inSync | syncing | conflicts | offline | error; null until the first cycle finishes. */
    val syncStatus: String? = null,
    val head: String? = null,
    val conflicts: Int = 0,
    val lastSyncedAt: String? = null,
    /** The last sync transport failure, credentials removed; null once a cycle succeeds. */
    val lastError: String? = null,
)

// ---- Agent management (GET/POST/PUT/DELETE /api/v1/agents) ----

@Serializable
data class AgentDto(
    val agentId: String,
    val name: String? = null,
    val role: String,
    val vaults: List<String> = emptyList(),
    /** The Secrets ref used to resolve this agent's bearer token (env:/file:/keychain:). Never the raw value. */
    val tokenRef: String,
    val prompt: String? = null,
    /** Whether this agent's fact/policy memories wait for a person's approval. Null ⇒ the engine's `memory.requireReview`. */
    val requireReview: Boolean? = null,
    /** Since 0.39.0 (ADR-0020). The person (`users[].userId`) this agent acts for; null ⇒ unbound. */
    val user: String? = null,
    /** Since 0.39.0. Explicit role per granted vault: `reader` | `writer` | `maintainer`. A vault absent here is a bare grant. */
    val vaultRoles: Map<String, String> = emptyMap(),
    /** ISO-8601 instant; MCP refuses this agent's token from then on. Null ⇒ never expires. */
    val expiresAt: String? = null,
)

@Serializable
data class AgentsDto(
    val agents: List<AgentDto>,
    val mcpPort: Int,
    /** MCP endpoint URL (http://<host>:<mcpPort>). Use for wiring agent clients. */
    val mcpUrl: String,
)

@Serializable
data class UpdateCheckDto(
    val currentVersion: String,
    val currentContract: String? = null,
    val latestVersion: String? = null,
    val updateAvailable: Boolean = false,
    val compatible: Boolean = false,
    val assetName: String? = null,
    val assetUrl: String? = null,
    val sha256: String? = null,
    val notes: String? = null,
    val publishedAt: String? = null,
)

@Serializable
data class UpdateApplyDto(val started: Boolean, val candidateVersion: String? = null)

@Serializable
data class CreateAgentRequest(
    val agentId: String,
    val name: String? = null,
    val role: String,
    val vaults: List<String> = emptyList(),
    /** Secrets ref for the bearer token (env:/file:/keychain:) — raw tokens are rejected (422). */
    val tokenRef: String,
    val prompt: String? = null,
    /** Whether this agent's fact/policy memories wait for a person's approval. Null ⇒ the engine's `memory.requireReview`. */
    val requireReview: Boolean? = null,
    /** Since 0.39.0. Bind the agent to a person (`users[].userId`); unknown ⇒ 400. */
    val user: String? = null,
    /** Since 0.39.0. Role per granted vault (`reader` | `writer` | `maintainer`); each key must be in `vaults`. */
    val vaultRoles: Map<String, String> = emptyMap(),
    /** ISO-8601 instant (such as 2027-03-31T00:00:00Z); MCP refuses the token from then on. Null ⇒ never expires. */
    val expiresAt: String? = null,
)

@Serializable
data class UpdateAgentRequest(
    val name: String? = null,
    val role: String? = null,
    val vaults: List<String>? = null,
    /** Secrets ref for the bearer token (env:/file:/keychain:) — raw tokens are rejected (422). */
    val tokenRef: String? = null,
    val prompt: String? = null,
    /** Omitted or null leaves it unchanged; to fall back to `memory.requireReview` again, remove it from config.json. */
    val requireReview: Boolean? = null,
    /** Since 0.39.0. Omitted or null leaves it unchanged; "" unbinds the agent from its person. */
    val user: String? = null,
    /** Since 0.39.0. Omitted or null leaves it unchanged; replaces the whole map otherwise. */
    val vaultRoles: Map<String, String>? = null,
    /** ISO-8601 instant. Omitted or null leaves it unchanged; "" clears it (the token never expires). */
    val expiresAt: String? = null,
)

// ---- People: App API principals (GET/POST/PUT/DELETE /api/v1/users, /me, /secrets — 0.30.0, ADR-0019) ----

/** One per-vault grant: `role` is `reader` | `editor`. */
@Serializable
data class VaultGrantDto(val vault: String, val role: String)

@Serializable
data class UserDto(
    val userId: String,
    val name: String,
    val email: String? = null,
    val admin: Boolean = false,
    val grants: List<VaultGrantDto> = emptyList(),
    /** The Secrets ref the key resolves through (file:/env:/keychain:). Never the key itself. */
    val keyRef: String,
    /** When this key last authenticated (ISO-8601 UTC); null if never, or unknown to this engine. */
    val lastUsedAt: String? = null,
)

@Serializable
data class UsersDto(val users: List<UserDto>)

@Serializable
data class CreateUserRequest(
    val userId: String,
    val name: String,
    val email: String? = null,
    val admin: Boolean = false,
    val grants: List<VaultGrantDto> = emptyList(),
)

@Serializable
data class UpdateUserRequest(
    val name: String? = null,
    val email: String? = null,
    val admin: Boolean? = null,
    val grants: List<VaultGrantDto>? = null,
)

/** The only response that ever carries the raw key — shown once, then gone. */
@Serializable
data class CreatedUserDto(val user: UserDto, val key: String)

@Serializable
data class RotatedKeyDto(val userId: String, val key: String)

/** Who am I: the app's connection test and the source of its per-vault read-only state. */
@Serializable
data class MeDto(
    val userId: String,
    val name: String,
    val admin: Boolean,
    /** True for the loopback UI identity (no key presented). */
    val local: Boolean,
    val grants: List<VaultGrantDto> = emptyList(),
    val lastUsedAt: String? = null,
)

@Serializable
data class CreateSecretRequest(val name: String, val value: String)

@Serializable
data class SecretRefDto(val ref: String)
