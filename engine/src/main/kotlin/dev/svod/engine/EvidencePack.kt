package dev.svod.engine

import dev.svod.engine.lifecycle.ApiCompatibility
import dev.svod.engine.lifecycle.Doctor
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.mcp.AuditChainReport
import dev.svod.engine.mcp.AuditLog
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Writes a new dated evidence folder `svod-evidence-<UTC yyyyMMdd'T'HHmmss'Z'>` under [outDir]: the `--json` output of
 * doctor, lint, audit-verify, agent-report and agents (five reports), a `manifest.json` (versions, vault ids, per-vault audit chain status and
 * head hash, each report's exit code and SHA-256) and `SHA256SUMS` in sha256sum format. Returns the report lines and
 * exit code: 1 when any included report found something, else 0. Every report is built in memory first, so a failure
 * (a running engine, a missing vault) writes nothing. Never writes into a vault, never overwrites, and holds only
 * paths, counts, rule ids and hashes, never note text.
 */
internal fun evidencePackReport(
    configPath: Path,
    outDir: Path,
    since: String? = null,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
    doctorEnv: Doctor.Env = Doctor.Env(),
): Pair<List<String>, Int> {
    val config = SvodConfig.loadOrThrowValidated(configPath)
    val outAbs = outDir.toAbsolutePath().normalize()
    for (v in config.resolvedVaults()) {
        val vaultAbs = Paths.get(v.path).toAbsolutePath().normalize()
        require(!outAbs.startsWith(vaultAbs)) { "--out must not be inside a vault: $vaultAbs" }
    }
    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        .format(Instant.ofEpochSecond(nowEpoch))
    val bundle = outAbs.resolve("svod-evidence-$stamp")
    require(!Files.exists(bundle)) { "evidence folder already exists: $bundle" }

    val access = agentsReport(config, json = true, nowEpoch = nowEpoch)
    val doctor = Doctor.checkConfigFile(configPath).second + Doctor.run(config, doctorEnv)
    val doctorOut = Doctor.formatJson(doctor)
    val lint = lintReport(config, 180, nowEpoch, json = true)
    val audit = auditVerifyReport(config, json = true)
    val agents = agentReportReport(config, since, json = true, nowEpoch = nowEpoch)

    fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val reports = listOf(
        Triple("doctor.json", "doctor", doctorOut to Doctor.exitCode(doctor)),
        Triple("lint.json", "lint", lint.first.single() to lint.second),
        Triple("audit-verify.json", "audit-verify", audit.first.single() to audit.second),
        Triple("agent-report.json", "agent-report", agents.first.single() to agents.second),
        Triple("agents.json", "agents", access.first.single() to access.second),
    ).map { (file, command, content) -> arrayOf<Any>(file, command, content.first, content.second) }

    val manifest = buildJsonObject {
        put("command", "evidence-pack")
        put("createdAt", Instant.ofEpochSecond(nowEpoch).toString())
        put("engineVersion", SvodNode.ENGINE_VERSION)
        put("contractVersion", ApiCompatibility.CURRENT_CONTRACT_VERSION)
        put("defaultVault", config.defaultVaultId())
        put("since", since)
        putJsonArray("vaults") {
            config.resolvedVaults().forEach { v ->
                addJsonObject {
                    put("id", v.id)
                    val r = try {
                        AuditLog.verify(AuditLog.fileFor(Paths.get(v.path)))
                    } catch (_: java.io.IOException) {
                        null
                    }
                    put(
                        "auditChain",
                        when (r?.status) {
                            null -> "unreadable"
                            AuditChainReport.Status.ABSENT -> "absent"
                            AuditChainReport.Status.OK -> "ok"
                            AuditChainReport.Status.BROKEN -> "broken"
                        },
                    )
                    put("chained", r?.chained ?: 0)
                    put("auditHeadHash", r?.headHash)
                }
            }
        }
        putJsonArray("reports") {
            reports.forEach { r ->
                addJsonObject {
                    put("file", r[0] as String)
                    put("command", r[1] as String)
                    put("exitCode", r[3] as Int)
                    put("sha256", sha((r[2] as String).toByteArray(Charsets.UTF_8)))
                }
            }
        }
    }.toString()

    val files = sortedMapOf<String, String>()
    reports.forEach { files[it[0] as String] = it[2] as String }
    files["manifest.json"] = manifest
    val sums = files.entries.joinToString("") { (name, text) -> "${sha(text.toByteArray(Charsets.UTF_8))}  $name\n" }

    Files.createDirectories(outAbs)
    Files.createDirectory(bundle)
    files.forEach { (name, text) -> Files.write(bundle.resolve(name), text.toByteArray(Charsets.UTF_8)) }
    Files.write(bundle.resolve("SHA256SUMS"), sums.toByteArray(Charsets.UTF_8))

    val lines = ArrayList<String>()
    lines += "evidence-pack: wrote $bundle"
    reports.forEach { r ->
        lines += "  ${r[0]}  exit ${r[3]}  sha256 ${sha((r[2] as String).toByteArray(Charsets.UTF_8))}"
    }
    lines += "next: hand over the folder; check it with sha256sum -c SHA256SUMS"
    val code = if (reports.any { it[3] as Int != 0 }) 1 else 0
    return lines to code
}
