package dev.svod.engine.lifecycle

import dev.svod.engine.mcp.AuditLog
import dev.svod.engine.mcp.GrantResolver
import dev.svod.engine.mcp.GrantRole
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Paths
import java.time.Duration
import java.time.Instant

/**
 * `svod-engine agents`: what each configured agent can access and when it last wrote. Reads only the config and the
 * vaults' live audit logs; never resolves or returns a token value or ref, only its source kind.
 */
object AgentAccessReport {

    data class Row(
        val agent: String,
        val name: String?,
        val role: String,
        val user: String?,
        /** (vault id, grant role) pairs. */
        val vaults: List<Pair<String, String>>,
        val tools: List<String>?,
        val writePaths: List<String>?,
        val expiresAt: String?,
        /** never | ok | expiring | expired | invalid */
        val expiry: String,
        /** env | file | keychain | inline */
        val tokenSource: String,
        /** Epoch milliseconds, as in the audit log. */
        val lastWriteAt: Long?,
        val lastWriteVault: String?,
    )

    /** [unreadableVaults] are the vault ids whose audit log could not be read, so last writes there are unknown. */
    data class Report(val rows: List<Row>, val unreadableVaults: List<String>)

    fun build(config: SvodConfig, nowEpoch: Long): Report {
        val now = Instant.ofEpochSecond(nowEpoch)
        // agent id -> (ts, vault id) of its latest successful non-read call.
        val lastWrite = HashMap<String, Pair<Long, String>>()
        val unreadable = ArrayList<String>()
        for (v in config.resolvedVaults()) {
            // One unreadable log must not hide the config's grants or the other vaults' writes (as in audit-verify).
            val page = try {
                AuditLog.query(AuditLog.fileFor(Paths.get(v.path)), outcomes = setOf("ok"), limit = Int.MAX_VALUE)
            } catch (_: java.io.IOException) {
                unreadable += v.id
                continue
            }
            for (e in page.entries) {
                if (GrantResolver.REQUIRED[e.tool] == GrantRole.READER) continue
                // Logged "ok" even when it stored nothing; each memory it stores has its own `remember` entry.
                if (e.tool == "extract_memories") continue
                val seen = lastWrite[e.agentId]
                if (seen == null || e.ts > seen.first) lastWrite[e.agentId] = e.ts to v.id
            }
        }
        val rows = config.agents.map { a ->
            Row(
                agent = a.agentId,
                name = a.name,
                role = a.role,
                user = a.user,
                vaults = a.vaults.ifEmpty { listOf(config.defaultVaultId()) }.map { it to (a.vaultRoles[it] ?: GrantRole.WRITER.label) },
                tools = a.tools,
                writePaths = a.writePaths,
                expiresAt = a.expiresAt,
                expiry = expiryStatus(a.expiresAt, now),
                tokenSource = SvodConfig.SECRET_REF_PREFIXES.firstOrNull { a.token.startsWith(it) }?.removeSuffix(":") ?: "inline",
                lastWriteAt = lastWrite[a.agentId]?.first,
                lastWriteVault = lastWrite[a.agentId]?.second,
            )
        }
        return Report(rows, unreadable)
    }

    // Same 7-day window as Doctor.expiry.
    private fun expiryStatus(raw: String?, now: Instant): String {
        if (raw == null) return "never"
        val at = SvodConfig.parseExpiresAt(raw) ?: return "invalid"
        return when {
            !at.isAfter(now) -> "expired"
            at.isBefore(now.plus(Duration.ofDays(7))) -> "expiring"
            else -> "ok"
        }
    }

    private fun iso(millis: Long?) = millis?.let { Instant.ofEpochMilli(it).toString() }

    fun formatText(report: Report): List<String> {
        val rows = report.rows
        val lines = ArrayList<String>()
        lines += "agents: ${rows.size} agents (${rows.count { it.expiry == "expired" }} expired, " +
            "${rows.count { it.expiry == "expiring" }} expiring, ${rows.count { it.expiry == "never" }} never expire, " +
            "${rows.count { it.tokenSource == "inline" }} inline tokens)"
        rows.forEach { r ->
            val lastWrite = iso(r.lastWriteAt)?.let { "$it in ${r.lastWriteVault}" } ?: "-"
            lines += "  ${r.agent}  name ${r.name ?: "-"}  role ${r.role}  user ${r.user ?: "-"}  " +
                "vaults ${r.vaults.joinToString(",") { "${it.first}:${it.second}" }}  " +
                "tools ${r.tools?.joinToString(",", "[", "]") ?: "all"}  " +
                "writePaths ${r.writePaths?.joinToString(",", "[", "]") ?: "any"}  " +
                "expires ${r.expiresAt ?: "-"} (${r.expiry})  token ${r.tokenSource}  last write $lastWrite"
        }
        report.unreadableVaults.forEach { lines += "warning: cannot read the audit log of vault $it; last writes there are not shown" }
        return lines
    }

    fun formatJson(report: Report, nowEpoch: Long): String {
        val rows = report.rows
        fun strings(list: List<String>?) = list?.let { l -> JsonArray(l.map { JsonPrimitive(it) }) } ?: JsonNull
        return buildJsonObject {
            put("command", "agents")
            put("exitCode", 0)
            putJsonObject("summary") {
                put("agents", rows.size)
                put("expired", rows.count { it.expiry == "expired" })
                put("expiring", rows.count { it.expiry == "expiring" })
                put("neverExpires", rows.count { it.expiry == "never" })
                put("inlineTokens", rows.count { it.tokenSource == "inline" })
                put("unreadableVaults", strings(report.unreadableVaults))
                put("generatedAt", Instant.ofEpochSecond(nowEpoch).toString())
            }
            putJsonArray("agents") {
                rows.forEach { r ->
                    addJsonObject {
                        put("agent", r.agent)
                        put("name", r.name)
                        put("role", r.role)
                        put("user", r.user)
                        putJsonArray("vaults") {
                            r.vaults.forEach { (vault, role) ->
                                addJsonObject {
                                    put("vault", vault)
                                    put("role", role)
                                }
                            }
                        }
                        put("tools", strings(r.tools))
                        put("writePaths", strings(r.writePaths))
                        put("expiresAt", r.expiresAt)
                        put("expiry", r.expiry)
                        put("tokenSource", r.tokenSource)
                        put("lastWriteAt", iso(r.lastWriteAt))
                        put("lastWriteVault", r.lastWriteVault)
                    }
                }
            }
        }.toString()
    }
}
