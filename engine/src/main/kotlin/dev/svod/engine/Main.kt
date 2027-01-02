package dev.svod.engine

import dev.svod.engine.core.AgentUndo
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.UndoAction
import dev.svod.engine.core.UndoKind
import dev.svod.engine.core.UndoOutcome
import dev.svod.engine.core.VaultLock
import dev.svod.engine.core.VaultLockedException
import dev.svod.engine.core.VaultReader
import dev.svod.engine.index.VaultEval
import dev.svod.engine.lifecycle.AgentAccessReport
import dev.svod.engine.lifecycle.ApiCompatibility
import dev.svod.engine.lifecycle.ConfigInit
import dev.svod.engine.lifecycle.DemoVault
import dev.svod.engine.lifecycle.Doctor
import dev.svod.engine.lifecycle.DoctorConnect
import dev.svod.engine.lifecycle.EngineDiscovery
import dev.svod.engine.lifecycle.ServiceFile
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.mcp.AuditChainReport
import dev.svod.engine.mcp.AuditLog
import dev.svod.engine.mcp.AuditRotateResult
import dev.svod.engine.memory.AgentReport
import dev.svod.engine.memory.FolderDigest
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.ReviewDigest
import dev.svod.engine.memory.ReviewStats
import dev.svod.engine.memory.RulesExport
import dev.svod.engine.memory.CodeHistory
import dev.svod.engine.memory.VaultLint
import dev.svod.engine.migrate.BasicMemoryImport
import dev.svod.engine.migrate.ChatMemoryImport
import dev.svod.engine.migrate.ClaudeMemoryImport
import dev.svod.engine.migrate.ImportPreview
import dev.svod.engine.migrate.JsonlImport
import dev.svod.engine.migrate.Mem0Import
import dev.svod.engine.migrate.NotionImport
import dev.svod.engine.migrate.ObsidianImport
import dev.svod.engine.migrate.RulesImport
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/**
 * Engine entrypoint. Reads a config file (first arg, else a default vault), starts the node,
 * and blocks until a signal. launchd manages the process lifecycle (RunAtLoad + KeepAlive +
 * kickstart); on SIGTERM the JVM runs the shutdown hook for a graceful, lossless stop.
 *
 * One-shot import mode: `svod-engine import <config.json> <obsidian-dir> [into]` migrates an
 * Obsidian vault into the configured vault and exits (run while the daemon is stopped — the
 * vault lock is exclusive; while it's running, use POST /api/v1/import instead).
 * `svod-engine import-basic-memory <config.json> <basic-memory-dir> [into]` does the same for a
 * Basic Memory project, rewriting relations to note titles/permalinks into resolvable wikilinks.
 * `svod-engine import-notion <config.json> <notion-export-dir> [into]` imports an unzipped Notion
 * export under `into` (default `notion`), removing page ids from names and turning page links into wikilinks.
 * `svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review]` imports a Claude Code memory folder under
 * `into` (default `claude-memory`), tagging each memory with its type and resolving `[[name]]` links; MEMORY.md is skipped.
 * `--review` also marks each note `status: provisional` so it waits in the memory review queue (see [ClaudeMemoryImport]).
 * `svod-engine import-mem0 <config.json> <export.json> [into] [--review]` imports a Mem0 JSON export file, one note
 * per memory under `into` (default `mem0`), like POST /api/v1/import with format mem0; `--review` also marks each
 * note `type: fact`, `status: provisional` so it waits in the memory review queue until approved (see [Mem0Import]).
 * `svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review]` imports saved
 * ChatGPT or Claude.ai memories (a text list or simple JSON file), one note per memory (see [ChatMemoryImport]).
 * `svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review]` imports a JSON Lines file, one note per
 * line, under `into` (default `jsonl`) (see [JsonlImport]).
 * `svod-engine import-rules <config.json> <project-dir|rules-file> [into]` imports CLAUDE.md, AGENTS.md and Cursor
 * rule files, one `type: policy`, `status: provisional` note per section, under `into` (default `rules`) (see [RulesImport]).
 * Every import command also takes `--dry-run`: it prints what would be imported, unchanged, skipped and blocked by
 * secret scanning, takes no vault lock and writes nothing, so it works with the engine running (see [ImportPreview]).
 *
 * First run: `svod-engine init [dir] [--embedder none|onnx-local] [--demo]` writes a new `dir/config.json`
 * (default `~/svod`, one WRITE agent with a random token; never overwrites) and prints the MCP
 * client snippets and system prompt, then exits.
 *
 * Another agent: `svod-engine add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] [--vault ID]...
 * [--write-path FOLDER]...` appends one agent with a new random token to an existing config, with the engine stopped,
 * and prints the same client setup as `init` (see [ConfigInit.addAgent]).
 *
 * New token: `svod-engine rotate-token <config.json> <agentId>` replaces one agent's literal token, or the contents of
 * its existing `file:` ref, with the engine stopped, and prints the same client setup. `env:` and `keychain:` tokens
 * are changed at their source (see [ConfigInit.rotateToken]).
 *
 * Setup check: `svod-engine doctor [config.json] [--json] [--connect [--agent ID]]` checks the config, secret refs,
 * vault folders, ports and the embedder model without changing anything, prints one line per check and exits 1
 * when any check fails. `--connect` needs the engine running: instead of the port checks it logs in to the MCP
 * endpoint with one agent's token and reports what that agent gets (see [DoctorConnect]).
 *
 * `--json` on doctor, lint and audit-verify prints one JSON object
 * `{command, exitCode, summary, findings:[{check, level, path, message, fix}]}` instead of the text; exit codes stay
 * the same, and usage or read errors stay text on stderr (except an unreadable audit log, which audit-verify reports
 * as a `fail` finding in the JSON and exits 2).
 *
 * Background service: `svod-engine service <config.json> [--install]` prints a launchd user agent (macOS) or systemd
 * user unit (Linux) with the absolute launcher and config paths; `--install` writes it without ever overwriting and
 * prints the command that enables it (see [ServiceFile]).
 *
 * Retrieval eval: `svod-engine eval <config.json> <golden.jsonl>` scores search (recall@k, nDCG@10, MRR) on the
 * configured vault against a golden set, with the engine stopped and without writing notes (see [VaultEval]).
 *
 * Folder digest: `svod-engine digest <config.json> [folder...]` writes a generated index.md and log.md into each
 * folder in one commit per folder, with the engine stopped (see [FolderDigest]).
 *
 * Rules export: `svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>` writes the vault's active policies,
 * preferences and procedures into a managed section of an agent instructions file outside the vault, with the
 * engine stopped (see [RulesExport]).
 *
 * Vault lint: `svod-engine lint <config.json> [--vault <id>] [--stale-days N] [--review-days N] [--code-root DIR] [--orphans] [--require-approved FOLDER] [--json]` reports
 * expired notes, active rule notes expiring within 14 days (a warning), dangling or unresolved contradictions, approved notes unchanged for N days (default 180), notes
 * awaiting review for more than `--review-days` days (default 7), broken wikilinks and duplicate active notes in the
 * default vault (or the one `--vault` names), and with `--code-root` active notes naming a repo-relative file missing under DIR, or changed there
 * after the note (a warning), without writing anything, and with `--orphans` notes nothing links to (warnings only),
 * and with `--require-approved` active notes under FOLDER that no person's approval covers;
 * exits 1 when anything but a warning (orphan, changed code ref, expiring soon) is found, with the engine stopped (see [VaultLint]).
 *
 * Agent report: `svod-engine agent-report <config.json> [--since <ISO date|instant>] [--vault <id>] [--json]` prints, per agent, its
 * commits, notes created, changed, deleted, moved and restored, notes it last changed that await review and its audit-log
 * outcomes, for the default vault (or the one `--vault` names), with the engine stopped; nothing is written (see [AgentReport]).
 *
 * Agent undo: `svod-engine undo-agent <config.json> <agent> --since <commit|date> [--vault <id>] [--apply]` previews, or
 * with `--apply` reverts, what one agent changed in the default vault (or the one `--vault` names), with the engine stopped.
 *
 * Agent access: `svod-engine agents <config.json> [--json]` lists each configured agent's role, bound user, vault
 * grants, tools, writePaths, token expiry and last successful write from the audit logs. It never resolves or prints a
 * token, reads only the config and audit logs and takes no vault lock, so it can run while the engine is up
 * (see [dev.svod.engine.lifecycle.AgentAccessReport]).
 *
 * Review digest: `svod-engine review-digest <config.json> [--since <ISO date|instant>] [--vault <id>] [--json]
 * [--links [--url <base>]] [--format chat] [--quiet-if-empty]` lists the notes waiting in
 * the Memory review queue of the default vault (or the one `--vault` names) with who last changed each, when, and how long it has waited. It reads the last committed
 * state and takes no vault lock, so it works with the engine running; nothing is written and no note text is printed
 * (see [ReviewDigest]).
 *
 * Review stats: `svod-engine review-stats <config.json> [--since <ISO date|instant>] [--vault <id>] [--json]` prints, per
 * proposing agent, how many memories are approved, declined and waiting, and the paths of the declined ones, for the
 * default vault (or the one `--vault` names). `--since` filters decisions; waiting is always the whole queue. It reads the
 * last committed state and takes no vault lock, so it works with the engine running; nothing is written and no note text
 * or review reason is printed (see [ReviewStats]).
 *
 * Review from a terminal: `svod-engine review <config.json> list|show|approve|decline` calls the running engine's App
 * API (`--url`, else the address in the config) with the personal key from `$SVOD_API_KEY`, if set. approve and decline
 * need the `--revision` that show printed, so a note changed since then is refused. It takes no vault lock and does not
 * open the vault (see [reviewReport]).
 *
 * Evidence pack: `svod-engine evidence-pack <config.json> --out <dir> [--since <ISO date|instant>]` writes a new dated
 * folder with the doctor, lint, audit-verify, agent-report and agents (agents.json) JSON reports, the default vault's
 * review decisions (reviews.json), a manifest.json and SHA256SUMS, with the engine stopped; nothing is written into a
 * vault and no note text is included (see [evidencePackReport]).
 *
 * Audit check: `svod-engine audit-verify <config.json> [--json]` checks each vault's agent audit-log hash chain read-only
 * and exits 1 at the first broken line (see [AuditLog.verify]).
 *
 * Restore rehearsal: `svod-engine restore-check <config.json> [--vault <id>] [--json]` fetches each vault's backup ref
 * into a temp folder, opens and lints it there and compares it with the live vault's HEAD without taking the vault lock,
 * writes nothing to a vault or remote, deletes the temp folder and exits 1 when a backup cannot be restored
 * (see [restoreCheckReport]).
 *
 * Audit rotation: `svod-engine audit-rotate <config.json>` moves each vault's agent audit log unchanged into
 * `archive/` beside it and starts a new log anchored to the archived file's last hash; nothing is deleted, and the
 * engine must be stopped (see [AuditLog.rotate]).
 *
 * Stdio bridge: `svod-engine stdio [--url <mcp-url>]` connects an MCP client that only starts local commands
 * (Claude Desktop) to a running engine: JSON-RPC lines on stdin/stdout go to the `/mcp` endpoint (`--url`, else
 * `$SVOD_MCP_URL`, else the default loopback port) with the bearer token from `$SVOD_TOKEN` (see [StdioBridge]).
 * It loads no config, starts no node and prints nothing else on stdout.
 *
 * Claude Code hooks: `svod-engine hook session-start|session-end [--url <mcp-url>]` calls a running engine's MCP
 * endpoint (URL as for stdio) with the token from `$SVOD_TOKEN`, else `$SVOD_AGENT_TOKEN`: session-start prints the
 * vault's active rules, session-end sends the finished session to `extract_memories`. A runtime failure is one line
 * on stderr and exit 0; wrong arguments exit 1 (see [dev.svod.engine.mcp.ClaudeCodeHook]).
 * `session-end --background` starts that work in a second process and returns; `hook settings` prints the Claude Code
 * settings for both hooks (see [dev.svod.engine.mcp.ClaudeCodeHookSetup]).
 *
 * `svod-engine --help` (`-h`) prints usage and `svod-engine --version` (`-V`) prints the engine
 * and App API contract versions; both exit before any config is read.
 *
 * A mistyped command, a missing or invalid config, a busy port or a locked vault prints one line on stderr and exits 2
 * (see [startErrorLine]); any other start failure keeps its stack trace.
 */
fun main(args: Array<String>) {
    // A process whose uid has no passwd entry (a container run with --user <uid>) gets user.home "?" from a native
    // image; the JVM falls back to $HOME there. "?" broke logback's rolling file path and JGit's config save, and
    // would put ~/.svod paths under "?/". Do what the JVM does, before anything reads user.home.
    if (System.getProperty("user.home").let { it.isNullOrBlank() || it == "?" }) {
        System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { System.setProperty("user.home", it) }
    }
    // Lucene's memory-segment MMapDirectory needs Arena.ofShared(), which GraalVM CE native-image
    // (JDK 23) does not support (GR-52276). In the native binary use Lucene's MappedByteBuffer mmap
    // path instead; the JVM keeps memory segments. Must be set before Lucene's MMapDirectory loads.
    if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
        System.setProperty("org.apache.lucene.store.MMapDirectory.enableMemorySegments", "false")
        // GraalVM CE 23 native-image sets jdk.lang.Process.launchMechanism=FORK at startup,
        // overwriting -D (fixed upstream later), because the JDK's posix_spawn path needs the
        // jspawnhelper executable. A full fork copies the page tables of the whole engine: measured
        // ~7 ms per `git` spawn vs <1 ms on the JVM, and every note read spawns git twice. VFORK
        // shares the address space until exec. JDK 23 accepts VFORK on Linux only (macOS throws).
        if (System.getProperty("os.name").lowercase().startsWith("linux")) {
            System.setProperty("jdk.lang.Process.launchMechanism", "VFORK")
        }
    }
    val configPath = when (val cmd = parseCommand(args)) {
        Command.Help -> return println(usageText())
        Command.Version -> return println(versionText())
        is Command.Unknown -> {
            if (cmd.flag.startsWith("-")) {
                System.err.println("svod-engine: unknown option ${cmd.flag}")
                System.err.println(usageText())
            } else {
                val hint = closestCommand(cmd.flag)?.let { "; did you mean '$it'?" } ?: ""
                System.err.println("svod-engine: unknown command '${cmd.flag}'$hint (run svod-engine --help)")
            }
            exitProcess(2)
        }
        is Command.Import -> return runImport(cmd.args)
        is Command.ImportBasicMemory -> return runImportBasicMemory(cmd.args)
        is Command.ImportNotion -> return runImportNotion(cmd.args)
        is Command.ImportClaudeMemory -> return runImportClaudeMemory(cmd.args)
        is Command.ImportMem0 -> return runImportMem0(cmd.args)
        is Command.ImportChatMemory -> return runImportChatMemory(cmd.args)
        is Command.ImportJsonl -> return runImportJsonl(cmd.args)
        is Command.ImportRules -> return runImportRules(cmd.args)
        is Command.Clone -> return runClone(cmd.args)
        is Command.Init -> return runInit(cmd.args)
        is Command.AddAgent -> return runAddAgent(cmd.args)
        is Command.RotateToken -> return runRotateToken(cmd.args)
        is Command.Doctor -> return runDoctor(cmd.args)
        is Command.Eval -> return runEval(cmd.args)
        is Command.Digest -> return runDigest(cmd.args)
        is Command.ExportRules -> return runExportRules(cmd.args)
        is Command.Lint -> return runLint(cmd.args)
        is Command.AuditVerify -> return runAuditVerify(cmd.args)
        is Command.AuditRotate -> return runAuditRotate(cmd.args)
        is Command.UndoAgent -> return runUndoAgent(cmd.args)
        is Command.AgentReport -> return runAgentReport(cmd.args)
        is Command.Agents -> return runAgents(cmd.args)
        is Command.ReviewDigest -> return runReviewDigest(cmd.args)
        is Command.ReviewStats -> return runReviewStats(cmd.args)
        is Command.Review -> return runReview(cmd.args)
        is Command.EvidencePack -> return runEvidencePack(cmd.args)
        is Command.RestoreCheck -> return runRestoreCheck(cmd.args)
        is Command.Stdio -> return runStdio(cmd.args)
        is Command.Hook -> return runHook(cmd.args)
        is Command.Service -> return runService(cmd.args)
        is Command.Run -> cmd.configPath
    }
    var loaded: SvodConfig? = null
    val (config, node) = try {
        val config = configPath
            ?.let { SvodConfig.loadOrThrowValidated(it) }
            ?: SvodConfig.default(Paths.get(System.getProperty("user.home"), "svod-vault"))
        loaded = config
        busyPortLine(config, configPath)?.let {
            System.err.println("svod-engine: $it")
            exitProcess(2)
        }
        config to SvodNode.start(config, configPath = configPath)
    } catch (e: Exception) {
        val line = startErrorLine(e, loaded, configPath) ?: throw e
        System.err.println("svod-engine: $line")
        exitProcess(2)
    }
    Runtime.getRuntime().addShutdownHook(Thread({ node.shutdown() }, "svod-shutdown"))
    // A failed write only costs the app its auto-discovery; the engine itself is fine.
    runCatching {
        val discoveryFile = System.getenv("SVOD_DISCOVERY_FILE")?.let { Paths.get(it) } ?: EngineDiscovery.DEFAULT_PATH
        EngineDiscovery.write(discoveryFile, config.host, node.appApiPort, node.mcpPort)
    }.onFailure { System.err.println("svod-engine: could not write the discovery file: ${it.message}") }

    startupBanner(config, node.appApiPort, node.mcpPort).forEach(::println)
    // Also on stderr so it lands in launchd's error log.
    noAgentsWarning(config)?.let { System.err.println(it.trim()) }

    CountDownLatch(1).await() // park until SIGTERM; the shutdown hook does the cleanup
}

internal sealed interface Command {
    data object Help : Command
    data object Version : Command
    data class Run(val configPath: Path?) : Command
    data class Import(val args: List<String>) : Command
    data class ImportBasicMemory(val args: List<String>) : Command
    data class ImportNotion(val args: List<String>) : Command
    data class ImportClaudeMemory(val args: List<String>) : Command
    data class ImportMem0(val args: List<String>) : Command
    data class ImportChatMemory(val args: List<String>) : Command
    data class ImportJsonl(val args: List<String>) : Command
    data class ImportRules(val args: List<String>) : Command
    data class Clone(val args: List<String>) : Command
    data class Init(val args: List<String>) : Command
    data class AddAgent(val args: List<String>) : Command
    data class RotateToken(val args: List<String>) : Command
    data class Doctor(val args: List<String>) : Command
    data class Eval(val args: List<String>) : Command
    data class Digest(val args: List<String>) : Command
    data class ExportRules(val args: List<String>) : Command
    data class Lint(val args: List<String>) : Command
    data class AuditVerify(val args: List<String>) : Command
    data class AuditRotate(val args: List<String>) : Command
    data class UndoAgent(val args: List<String>) : Command
    data class AgentReport(val args: List<String>) : Command
    data class Agents(val args: List<String>) : Command
    data class ReviewDigest(val args: List<String>) : Command
    data class ReviewStats(val args: List<String>) : Command
    data class Review(val args: List<String>) : Command
    data class EvidencePack(val args: List<String>) : Command
    data class RestoreCheck(val args: List<String>) : Command
    data class Stdio(val args: List<String>) : Command
    data class Hook(val args: List<String>) : Command
    data class Service(val args: List<String>) : Command
    data class Unknown(val flag: String) : Command
}

private val HELP_FLAGS = setOf("--help", "-h", "help")
private val VERSION_FLAGS = setOf("--version", "-V", "version")

internal fun parseCommand(args: Array<String>): Command {
    val first = args.firstOrNull() ?: return Command.Run(null)
    return when {
        first in HELP_FLAGS -> Command.Help
        first in VERSION_FLAGS -> Command.Version
        first == "import" -> Command.Import(args.drop(1))
        first == "import-basic-memory" -> Command.ImportBasicMemory(args.drop(1))
        first == "import-notion" -> Command.ImportNotion(args.drop(1))
        first == "import-claude-memory" -> Command.ImportClaudeMemory(args.drop(1))
        first == "import-mem0" -> Command.ImportMem0(args.drop(1))
        first == "import-chat-memory" -> Command.ImportChatMemory(args.drop(1))
        first == "import-jsonl" -> Command.ImportJsonl(args.drop(1))
        first == "import-rules" -> Command.ImportRules(args.drop(1))
        first == "clone" -> Command.Clone(args.drop(1))
        first == "init" -> Command.Init(args.drop(1))
        first == "add-agent" -> Command.AddAgent(args.drop(1))
        first == "rotate-token" -> Command.RotateToken(args.drop(1))
        first == "doctor" -> Command.Doctor(args.drop(1))
        first == "eval" -> Command.Eval(args.drop(1))
        first == "digest" -> Command.Digest(args.drop(1))
        first == "export-rules" -> Command.ExportRules(args.drop(1))
        first == "lint" -> Command.Lint(args.drop(1))
        first == "audit-verify" -> Command.AuditVerify(args.drop(1))
        first == "audit-rotate" -> Command.AuditRotate(args.drop(1))
        first == "undo-agent" -> Command.UndoAgent(args.drop(1))
        first == "agent-report" -> Command.AgentReport(args.drop(1))
        first == "agents" -> Command.Agents(args.drop(1))
        first == "review-digest" -> Command.ReviewDigest(args.drop(1))
        first == "review-stats" -> Command.ReviewStats(args.drop(1))
        first == "review" -> Command.Review(args.drop(1))
        first == "evidence-pack" -> Command.EvidencePack(args.drop(1))
        first == "restore-check" -> Command.RestoreCheck(args.drop(1))
        first == "stdio" -> Command.Stdio(args.drop(1))
        first == "hook" -> Command.Hook(args.drop(1))
        first == "service" -> Command.Service(args.drop(1))
        first.startsWith("-") -> Command.Unknown(first)
        else -> configPathOrUnknown(first)
    }
}

/** A word is a config path when it looks like one or exists on disk; otherwise it is a mistyped command. */
private fun configPathOrUnknown(word: String): Command = try {
    val path = Paths.get(word)
    if (word.any { it == '/' || it == '\\' || it == '.' } || Files.exists(path)) Command.Run(path) else Command.Unknown(word)
} catch (_: java.nio.file.InvalidPathException) {
    Command.Unknown(word)
}

/** The command in [usageText] nearest to a mistyped [word], or null when none is close. */
internal fun closestCommand(word: String): String? {
    val names = Regex("svod-engine ([a-z][a-z0-9-]*)").findAll(usageText()).map { it.groupValues[1] }.toList() +
        listOf("help", "version")
    val limit = maxOf(1, minOf(3, word.length / 3))
    return names.distinct()
        .map { it to editDistance(word, it) }
        .filter { it.second <= limit }
        .minByOrNull { it.second }
        ?.first
}

/** Edit distance where swapping two neighbouring letters costs 1. */
private fun editDistance(a: String, b: String): Int {
    val d = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) d[i][0] = i
    for (j in 0..b.length) d[0][j] = j
    for (i in 1..a.length) for (j in 1..b.length) {
        val cost = if (a[i - 1] == b[j - 1]) 0 else 1
        d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
        if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
    }
    return d[a.length][b.length]
}

private const val BUSY_PORT_FIX = "stop the process using it (perhaps an engine already running) or change the port in the config"

private fun doctorHint(configPath: Path?): String =
    "run svod-engine doctor" + (configPath?.let { " " + ConfigInit.shellPath(it) } ?: "")

/**
 * The line for the first fixed port that cannot be bound, or null. Default socket options, as the servers use:
 * Doctor's probe turns address reuse off and can call a port busy right after a restart.
 */
private fun busyPortLine(config: SvodConfig, configPath: Path?): String? {
    for ((field, port) in listOf("appApiPort" to config.appApiPort, "mcpPort" to config.mcpPort)) {
        if (port == 0) continue
        val address = java.net.InetSocketAddress(config.host, port)
        if (address.isUnresolved) return null // the normal start reports it
        try {
            java.net.ServerSocket().use { it.bind(address) }
        } catch (e: java.net.BindException) {
            return "cannot listen on ${config.host}:$port ($field): ${e.message}; $BUSY_PORT_FIX, and ${doctorHint(configPath)}"
        }
    }
    return null
}

/**
 * One line for a failure to load the config ([config] is null) or start the node, with the next step.
 * Null for anything unexpected, which keeps its stack trace.
 */
internal fun startErrorLine(error: Throwable, config: SvodConfig?, configPath: Path?): String? {
    fun oneLine(message: String?) = message.orEmpty().lines()
        .map { it.trim().removePrefix("- ") }
        .filter { it.isNotEmpty() }
        .joinToString("; ")
        .replace(":; ", ": ")

    val bind = generateSequence(error) { it.cause }.take(20).firstOrNull { it is java.net.BindException }
    if (bind != null) {
        val ports = config?.let { " (appApiPort ${it.appApiPort} or mcpPort ${it.mcpPort} on ${it.host})" } ?: ""
        return "cannot listen on a port$ports: ${oneLine(bind.message)}; $BUSY_PORT_FIX, and ${doctorHint(configPath)}"
    }
    if (error is VaultLockedException) {
        return "the vault is locked (${oneLine(error.message)}); stop the other engine and start again"
    }
    if (error !is IllegalArgumentException && error !is IllegalStateException && error !is java.io.IOException) return null
    // The config is parsed by now: this is a damaged state file (.svod/backup.json, say). The message does not name
    // it and doctor does not check it, so keep the stack trace, which shows what was being read.
    if (config != null && error is kotlinx.serialization.SerializationException) return null
    if (config == null && configPath != null && !Files.isRegularFile(configPath)) {
        return "config file not found: $configPath; run svod-engine init to create one, or pass the path of your config.json"
    }
    val prefix = when {
        config != null -> ""
        error is kotlinx.serialization.SerializationException -> "cannot parse $configPath: "
        error is java.io.IOException -> "cannot read config: "
        else -> ""
    }
    // The message of most file system errors is only the path; the exception type carries the reason.
    val reason = when {
        error is java.nio.file.NoSuchFileException -> "no such file or folder: "
        error is java.nio.file.AccessDeniedException -> "permission denied: "
        error is java.nio.file.FileAlreadyExistsException -> "a file is in the way: "
        error is java.nio.file.FileSystemException && error.reason == null -> "file system error: "
        else -> ""
    }
    val message = oneLine(error.message).ifEmpty { error.javaClass.name }
    return "$prefix$reason$message; ${doctorHint(configPath)}"
}

internal fun usageText(): String = """
    |usage:
    |  svod-engine [config.json]
    |      start the engine (default vault ~/svod-vault when no config is given)
    |  svod-engine init [dir] [--embedder none|onnx-local] [--demo]
    |      write a new config.json in dir (default ~/svod) and print how to connect an agent
    |  svod-engine add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] [--vault ID]... [--write-path FOLDER]...
    |      add an agent with a new random token to an existing config and print how to connect it (engine stopped)
    |  svod-engine rotate-token <config.json> <agentId>
    |      replace one agent's token with a new random one and print how to connect it (engine stopped)
    |  svod-engine doctor [config.json] [--json] [--connect [--agent ID]]
    |      check the setup (config, secrets, vault, ports, model) without changing anything; exits 1 on any failure
    |      --connect logs in to the running engine (it must be running) with one agent's token and reports its tools, vaults and review setting
    |      --json prints one JSON object (check, level, path, message, fix) instead of text; same exit codes
    |  svod-engine service <config.json> [--install]
    |      print a launchd agent (macOS) or systemd user unit (Linux) that runs the engine with this config; release builds only
    |      --install writes it to your user folder, never over an existing file, and prints how to enable it
    |  svod-engine eval <config.json> <golden.jsonl>
    |      score search quality (recall@k, nDCG@10, MRR) on your vault against a golden set, then exit (engine stopped; never writes notes)
    |  svod-engine digest <config.json> [folder...]
    |      write a generated index.md and log.md into each folder (default: every top-level folder), then exit (engine stopped)
    |  svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>
    |      write the vault's active policies, preferences and procedures into a managed section of an agent instructions file, then exit (engine stopped)
    |  svod-engine lint <config.json> [--vault <id>] [--stale-days N] [--review-days N] [--code-root DIR] [--orphans] [--require-approved FOLDER] [--json]
    |      report expired notes, open contradictions, approved notes unchanged for N days (default 180), notes awaiting review for more than --review-days days (default 7) and broken wikilinks without changing anything; exits 1 when anything is found (engine stopped)
    |      --vault <id> lints that configured vault; without it, the default vault
    |      --code-root DIR also reports active notes naming a backticked repo-relative file path that is missing under DIR, and warns when the file was committed more than a day after the note (needs a full git clone; warnings alone keep exit code 0)
    |      --orphans also reports active notes no other note links to, as warnings (they alone keep exit code 0)
    |      --require-approved FOLDER also fails on active, non-private notes under FOLDER whose approval and text git history does not trace to a person (needs a full git clone)
    |      --json prints one JSON object (check, level, path, message, fix) instead of text; same exit codes
    |  svod-engine audit-verify <config.json> [--json]
    |      check each vault's agent audit-log hash chain without changing anything; exits 1 on the first edited, removed or reordered line
    |      --json prints one JSON object (check, level, path, message, fix) instead of text; same exit codes
    |  svod-engine audit-rotate <config.json>
    |      archive each vault's agent audit log under .svod/audit/archive/ and start a new one anchored to it; nothing is deleted (engine stopped)
    |  svod-engine undo-agent <config.json> <agent> --since <commit|date> [--vault <id>] [--apply]
    |      preview, or with --apply revert, everything one agent changed since a commit or date as one new commit authored svod-undo; later edits by others are skipped (engine stopped)
    |      --vault <id> acts on that configured vault; without it, the default vault
    |  svod-engine agent-report <config.json> [--since <date|instant>] [--vault <id>] [--json]
    |      per agent: commits, notes created, changed, deleted, moved and restored, notes waiting for review and audit-log outcomes; commits by people count as others; never writes (engine stopped)
    |      --vault <id> reports on that configured vault; without it, the default vault
    |      --json prints one JSON object (summary, agents) instead of text; exits 0 for a report, 2 for usage or vault errors
    |  svod-engine agents <config.json> [--json]
    |      list each agent's role, vault grants, tools, writePaths, token expiry and last write from the audit logs; never prints tokens; read-only, works with the engine running
    |  svod-engine review-digest <config.json> [--since <date|instant>] [--vault <id>] [--json] [--links [--url <base>]] [--format chat] [--quiet-if-empty]
    |      list notes waiting in the Memory review queue with the agent that last changed each, its age and the oldest wait, for cron, mail or a chat webhook; --since lists only items changed since then; never writes; read-only, works with the engine running
    |      --links adds a viewer link per note (default vault only; --url <base> sets the viewer address); --format chat prints one {"text": ...} JSON object for a Slack-style webhook; --quiet-if-empty prints nothing when the queue is empty
    |      --vault <id> lists that configured vault's queue; without it, the default vault's
    |  svod-engine review-stats <config.json> [--since <date|instant>] [--vault <id>] [--json]
    |      per proposing agent: memories approved, declined and waiting, and the declined paths; --since filters decisions, waiting is the whole queue; no note text or review reasons; never writes; read-only, works with the engine running
    |      --vault <id> reports on that configured vault; without it, the default vault
    |  svod-engine review <config.json> list|show <path>|approve <path>|decline <path> [--revision REV] [--reason TEXT] [--vault ID] [--url URL]
    |      review queued memories from a terminal, with the engine running; approve and decline need the --revision that show prints
    |      a shared engine needs your personal key in SVOD_API_KEY; --url replaces the App API address from the config, which is then not read
    |  svod-engine evidence-pack <config.json> --out <dir> [--since <date|instant>]
    |      write a new dated folder in dir with the doctor, lint, audit-verify, agent-report and agents (agents.json) JSON reports, the default vault's review decisions (reviews.json), manifest.json and SHA256SUMS; read-only, never writes into a vault, holds no note text (engine stopped); exits 1 when any included report finds something
    |  svod-engine restore-check <config.json> [--vault <id>] [--json]
    |      fetch each vault's backup ref into a temp folder, open and lint it there and compare it with the live vault; read-only, deletes the temp folder; exits 1 when a backup cannot be restored
    |  svod-engine stdio [--url <mcp-url>]
    |      bridge an MCP client that only starts local commands (Claude Desktop) to a running engine over stdin/stdout; token from SVOD_TOKEN
    |  svod-engine hook session-start|session-end [--url <mcp-url>] [--background]
    |      Claude Code hooks (opt-in): print the vault's active rules, or send the finished session to extract_memories for review; token from SVOD_TOKEN or SVOD_AGENT_TOKEN
    |      --background (session-end only) returns at once and sends in a second process, which logs to SVOD_HOOK_LOG
    |  svod-engine hook settings [--url <mcp-url>]
    |      print the Claude Code settings for both hooks, to merge into settings.json by hand; edits nothing and prints no token
    |  svod-engine import <config.json> <obsidian-dir> [into] [--dry-run]
    |      import an Obsidian vault into the configured vault, then exit (engine stopped)
    |      every import command takes --dry-run: it prints what would be imported and writes nothing, and works with the engine running
    |  svod-engine import-basic-memory <config.json> <basic-memory-dir> [into] [--dry-run]
    |      import a Basic Memory project (relations to titles/permalinks resolved), then exit (engine stopped)
    |  svod-engine import-notion <config.json> <notion-export-dir> [into] [--dry-run]
    |      import an unzipped Notion Markdown & CSV export (default into: notion; CSVs skipped), then exit (engine stopped)
    |  svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review] [--dry-run]
    |      import a Claude Code memory folder (type → tag, [[name]] links resolved, MEMORY.md skipped); --review marks notes status provisional for the review queue, then exit (engine stopped)
    |  svod-engine import-mem0 <config.json> <export.json> [into] [--review] [--dry-run]
    |      import a Mem0 JSON export, one note per memory (default into: mem0); --review marks them type fact, status provisional for the review queue, then exit (engine stopped)
    |  svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review] [--dry-run]
    |      import saved ChatGPT or Claude.ai memories (text list or simple JSON), one note per memory (default into: chatgpt-memory or claude-ai-memory); --review marks them type fact, status provisional, then exit (engine stopped)
    |  svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review] [--dry-run]
    |      import a JSON Lines file, one note per line (text, optional id/title/tags/created/type; default into: jsonl); --review marks them provisional for the review queue, then exit (engine stopped)
    |  svod-engine import-rules <config.json> <project-dir|rules-file> [into] [--dry-run]
    |      import CLAUDE.md, AGENTS.md and Cursor rule files, one policy note per section (default into: rules); all wait for review, then exit (engine stopped)
    |  svod-engine clone <remote> <dest-dir> <vaultId> [local-branch] [--branch <sync-branch>]
    |      clone an existing synced vault onto this machine, then exit
    |  svod-engine --help | -h
    |      print this help
    |  svod-engine --version | -V
    |      print the engine and App API contract versions
""".trimMargin()

internal fun versionText(): String =
    "svod-engine ${SvodNode.ENGINE_VERSION} (App API contract ${ApiCompatibility.CURRENT_CONTRACT_VERSION})"

/**
 * With no agents configured every MCP login is rejected (MCP auth only goes through the agent
 * registry), so say so — but keep running: agents can be added at runtime and the registry reloads.
 */
internal fun noAgentsWarning(config: SvodConfig): String? =
    if (config.agents.isNotEmpty()) null
    else "  warning: no agents configured — every MCP client will be rejected until you add one to " +
        "agents[] in the config or from the app (POST /api/v1/agents)"

/** The lines printed once the node is up. */
internal fun startupBanner(config: SvodConfig, appApiPort: Int, mcpPort: Int): List<String> = buildList {
    add("svod-engine ${SvodNode.ENGINE_VERSION} ready on java ${System.getProperty("java.version")}")
    add("  vault:   ${config.vaultPath}")
    add("  app api: http://${config.host}:$appApiPort  (loopback)")
    add("  mcp:     http://${config.host}:$mcpPort")
    noAgentsWarning(config)?.let(::add)
}

/**
 * Bootstrap a new machine into an existing synced vault:
 *   svod-engine clone <remote> <dest-dir> <vaultId> [branch] [--branch <sync-branch>]
 * Clones the canonical `refs/svod/sync/<vaultId>` from the remote into <dest-dir>; then point the
 * engine config at <dest-dir> with sync enabled + the same remote. Run while the daemon is stopped.
 */
private fun runClone(argv: List<String>) {
    // `--branch <name>`: the vault syncs through the plain remote branch refs/heads/<name> (syncBranch).
    val flag = argv.indexOf("--branch")
    require(flag < 0 || flag + 1 < argv.size) { "--branch needs a branch name" }
    val syncBranch = if (flag >= 0) argv[flag + 1] else null
    val args = if (flag >= 0) argv.filterIndexed { i, _ -> i != flag && i != flag + 1 } else argv
    require(args.size >= 3) { "usage: svod-engine clone <remote> <dest-dir> <vaultId> [local-branch] [--branch <sync-branch>]" }
    val (remote, dest, vaultId) = args
    dev.svod.engine.sync.SyncBootstrap.clone(
        remote, Paths.get(dest), vaultId, args.getOrNull(3) ?: "master", syncBranch = syncBranch,
    )
    println("clone: $vaultId ← $remote into $dest (sync ref ${syncBranch?.let { "refs/heads/$it" } ?: "refs/svod/sync/$vaultId"})")
    println("  next: add this dir to the engine config with sync enabled + the same remote, then start the engine")
}

/**
 * `svod-engine init [dir] [--embedder none|onnx-local] [--demo]`: write a new config, print the client setup.
 * `--demo` also seeds the vault with sample notes.
 */
private fun runInit(allArgs: List<String>) {
    val demo = "--demo" in allArgs
    val argv = allArgs.filter { it != "--demo" }
    val flag = argv.indexOf("--embedder")
    require(flag < 0 || flag + 1 < argv.size) { "--embedder needs a value (none or onnx-local)" }
    val embedder = if (flag >= 0) argv[flag + 1] else "none"
    val args = if (flag >= 0) argv.filterIndexed { i, _ -> i != flag && i != flag + 1 } else argv
    // A leftover option (`--embedder=onnx-local`, `--help`) must not become a directory name.
    require(args.size <= 1 && args.none { it.startsWith("-") }) { "usage: svod-engine init [dir] [--embedder none|onnx-local] [--demo]" }
    val dir = args.firstOrNull()?.let { Paths.get(it) } ?: Paths.get(System.getProperty("user.home"), "svod")
    val result = ConfigInit.write(dir, embedder, demo)
    val configPath = result.configPath.toAbsolutePath().toString()
    println("init: wrote $configPath")
    if (demo) {
        println("init: seeded demo vault at ${result.config.vaultPath} (${DemoVault.NOTES.size} notes: one awaits review, one duplicate for lint)")
    }
    println("  the agent token below is a secret; it is kept in that file (owner-only where supported)")
    println()
    val launcher = ConfigInit.resolveLauncher()
    println(ConfigInit.clientSetup(result.config, result.token, launcher))
    print(ConfigInit.nextSteps(result.configPath, demo, result.config, launcher))
}

/** The parsed arguments of `add-agent`. */
internal data class AddAgentArgs(
    val configPath: String,
    val agentId: String,
    val role: String = "WRITE",
    val name: String? = null,
    val vaults: List<String> = emptyList(),
    val writePaths: List<String> = emptyList(),
)

/** Options may stand before or after the two positionals; null on a usage error. */
internal fun parseAddAgentArgs(argv: List<String>): AddAgentArgs? {
    val positionals = mutableListOf<String>()
    var role: String? = null
    var name: String? = null
    val vaults = mutableListOf<String>()
    val writePaths = mutableListOf<String>()
    val rest = argv.iterator()
    while (rest.hasNext()) {
        val arg = rest.next()
        if (!arg.startsWith("-")) {
            positionals += arg
            continue
        }
        val value = if (rest.hasNext()) rest.next() else return null
        if (value.startsWith("--")) return null
        when {
            arg == "--role" && role == null -> role = value
            arg == "--name" && name == null -> name = value
            arg == "--vault" -> vaults += value
            arg == "--write-path" -> writePaths += value
            else -> return null
        }
    }
    if (positionals.size != 2) return null
    return AddAgentArgs(positionals[0], positionals[1], role ?: "WRITE", name, vaults, writePaths)
}

/** Adds the agent and returns the client setup as lines and exit code 0, or the error and exit code 2. */
internal fun addAgentReport(args: AddAgentArgs): Pair<List<String>, Int> =
    configEditReport("add-agent", args.configPath, "use POST /api/v1/agents on the running engine") {
        val result = ConfigInit.addAgent(
            Paths.get(args.configPath), args.agentId, args.role, args.name, args.vaults, args.writePaths,
        )
        val config = result.config
        val path = result.configPath.toAbsolutePath()
        buildList {
            add("add-agent: added agent '${args.agentId}' to $path")
            add("  the agent token below is a secret; it is kept in that file")
            if (ConfigInit.readableByOthers(path)) {
                add("  warning: other users can read that file; make it owner-only: chmod 600 ${ConfigInit.shellPath(path)}")
            }
            // A vault path that is not visible here (a container's path, say) hides the lock of a running engine.
            for (v in config.resolvedVaults().filterNot { java.nio.file.Files.isDirectory(Paths.get(it.path)) }) {
                add("  note: vault folder ${v.path} does not exist here, so a running engine could not be detected;")
                add("  if one uses this config (in a container, for example), restart it now or it may drop the new agent")
            }
            addAll(clientSetupLines(config, result.token, path))
        }
    }

/** The end of a successful config edit: the client setup for [token] and the start command. */
private fun clientSetupLines(config: SvodConfig, token: String, configPath: Path): List<String> = buildList {
    add("")
    add(ConfigInit.clientSetup(config, token))
    if (config.host in setOf("0.0.0.0", "::") && config.publicMcpUrl.isNullOrBlank()) {
        add("${config.host} is not an address to connect to: replace the host above with the server's name.")
    }
    add("Start the engine: svod-engine ${ConfigInit.shellPath(configPath)}")
}

/** The lines of [edit] with exit code 0, or a refusal of [command] with exit code 2. */
private fun configEditReport(
    command: String,
    configPath: String,
    onRunningEngine: String,
    edit: () -> List<String>,
): Pair<List<String>, Int> {
    fun failed(message: String) = listOf("svod-engine $command: $message") to 2
    return try {
        edit() to 0
    } catch (e: VaultLockedException) {
        failed("${e.message}; stop the engine first, or $onRunningEngine")
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        failed("cannot parse $configPath; run svod-engine doctor")
    } catch (e: IllegalArgumentException) {
        failed("${e.message}")
    } catch (e: IllegalStateException) {
        failed("${e.message}")
    } catch (e: java.io.IOException) {
        failed("cannot read or write ${e.message}")
    }
}

/** The parsed arguments of `rotate-token`. */
internal data class RotateTokenArgs(val configPath: String, val agentId: String)

/** Exactly two positionals and no options; null on a usage error. */
internal fun parseRotateTokenArgs(argv: List<String>): RotateTokenArgs? =
    if (argv.size != 2 || argv.any { it.startsWith("-") }) null else RotateTokenArgs(argv[0], argv[1])

/** Rotates the token and returns the client setup as lines and exit code 0, or the error and exit code 2. */
internal fun rotateTokenReport(args: RotateTokenArgs): Pair<List<String>, Int> =
    configEditReport(
        "rotate-token",
        args.configPath,
        "use a new token file with PUT /api/v1/agents/{id} on the running engine",
    ) {
        val result = ConfigInit.rotateToken(Paths.get(args.configPath), args.agentId)
        val config = result.config
        val path = result.configPath.toAbsolutePath()
        val tokenPath = result.tokenPath.toAbsolutePath()
        buildList {
            add("rotate-token: new token for agent '${args.agentId}' written to $tokenPath")
            add("  the agent token below is a secret; it is kept in that file")
            add("  the old token stops working when the engine starts again")
            if (result.tokenPath != result.configPath && !result.tokenPath.isAbsolute) {
                add("  note: the token ref is a relative path, read from the current folder; if the engine is started in")
                add("  another folder, it reads another file and the old token stays valid: run this command from there")
            }
            if (ConfigInit.readableByOthers(tokenPath)) {
                if (result.tokenPath == result.configPath) {
                    add("  warning: other users can read that file; make it owner-only: chmod 600 ${ConfigInit.shellPath(path)}")
                } else {
                    // No chmod 600: the group may be how the engine's user reads the file.
                    add("  warning: users other than its owner can read $tokenPath; check that each of them should")
                }
            }
            // A vault path that is not visible here (a container's path, say) hides the lock of a running engine.
            for (v in config.resolvedVaults().filterNot { java.nio.file.Files.isDirectory(Paths.get(it.path)) }) {
                add("  note: vault folder ${v.path} does not exist here, so a running engine could not be detected;")
                add("  if one uses this config, it accepts the old token until it is restarted and may write the old config back:")
                add("  stop it, run this command again if needed, and start it")
            }
            val expiresAt = result.agent.expiresAt
            if (expiresAt != null && SvodConfig.parseExpiresAt(expiresAt)?.isAfter(java.time.Instant.now()) == false) {
                add("  note: this agent's token expired at $expiresAt, so the agent will still be refused until you move")
                add("  or remove agents[].expiresAt in the config, or change it with PUT /api/v1/agents/{id} once the engine runs")
            }
            addAll(clientSetupLines(config, result.token, path))
        }
    }

/** `svod-engine rotate-token <config.json> <agentId>`: give one agent a new token; engine stopped. */
private fun runRotateToken(argv: List<String>) {
    val args = parseRotateTokenArgs(argv)
    if (args == null) {
        System.err.println("usage: svod-engine rotate-token <config.json> <agentId>")
        exitProcess(2)
    }
    val (lines, code) = rotateTokenReport(args)
    lines.forEach(if (code == 0) System.out::println else System.err::println)
    exitProcess(code)
}

/** `svod-engine add-agent <config.json> <agentId> [options]`: append an agent to a config; engine stopped. */
private fun runAddAgent(argv: List<String>) {
    val args = parseAddAgentArgs(argv)
    if (args == null) {
        System.err.println(
            "usage: svod-engine add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] " +
                "[--vault ID]... [--write-path FOLDER]...",
        )
        exitProcess(2)
    }
    val (lines, code) = addAgentReport(args)
    lines.forEach(if (code == 0) System.out::println else System.err::println)
    exitProcess(code)
}

/**
 * `svod-engine stdio [--url <mcp-url>]`: bridge stdin/stdout to a running engine's MCP endpoint. No config,
 * no node, no banner: stdout carries only JSON-RPC, everything else goes to stderr.
 */
private fun runStdio(argv: List<String>) {
    val usage = "usage: svod-engine stdio [--url <mcp-url>]  (token from SVOD_TOKEN)"
    val flag = argv.indexOf("--url")
    val rest = if (flag >= 0) argv.filterIndexed { i, _ -> i != flag && i != flag + 1 } else argv
    if ((flag >= 0 && flag + 1 >= argv.size) || rest.isNotEmpty()) {
        System.err.println(usage)
        exitProcess(2)
    }
    val url = mcpEndpoint(if (flag >= 0) argv[flag + 1] else null)
    // A malformed URL would otherwise only fail inside the first request, after the client is waiting.
    if (!isHttpUrl(url)) {
        System.err.println("svod-engine stdio: '$url' is not an http(s) URL; pass the engine's MCP endpoint, e.g. http://127.0.0.1:7518/mcp")
        exitProcess(2)
    }
    // Trimmed: a pasted token with a trailing newline is not a valid Authorization header value.
    val token = System.getenv("SVOD_TOKEN")?.trim()
    if (token.isNullOrEmpty()) {
        System.err.println("svod-engine stdio: SVOD_TOKEN is not set; put an agent token from the config in the client's env")
        exitProcess(2)
    }
    val timeoutMs = System.getenv("SVOD_BRIDGE_TIMEOUT_MS")?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: 60_000L
    // stdout carries only JSON-RPC: anything else that prints (logback's console appender writes to
    // System.out) goes to stderr instead of corrupting the stream.
    val out = java.io.OutputStreamWriter(System.out, Charsets.UTF_8)
    System.setOut(System.err)
    val input = System.`in`.bufferedReader(Charsets.UTF_8)
    dev.svod.engine.mcp.StdioBridge(url, token, input, out, System.err, java.time.Duration.ofMillis(timeoutMs)).run()
}

/** The engine's MCP endpoint for a client command: [flag] (`--url`), else `$SVOD_MCP_URL`, else the default. */
private fun mcpEndpoint(flag: String?): String =
    (flag ?: System.getenv("SVOD_MCP_URL")?.takeIf { it.isNotBlank() } ?: ConfigInit.mcpUrl(SvodConfig())).trim()

private fun isHttpUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty()
}

/** The hooks' agent token: `SVOD_TOKEN`, else `SVOD_AGENT_TOKEN` (the Claude Code plugin's); blank is missing. */
internal fun hookToken(env: (String) -> String?): String? =
    listOf("SVOD_TOKEN", "SVOD_AGENT_TOKEN").firstNotNullOfOrNull { env(it)?.trim()?.takeIf(String::isNotEmpty) }

/**
 * `svod-engine hook session-start|session-end [--url <mcp-url>] [--background]` and
 * `svod-engine hook settings [--url <mcp-url>]`; `--background` is for session-end only. Exit 1, never 2, for wrong
 * arguments: Claude Code reads exit 2 as "block". A hook that fails at run time exits 0, so it cannot get in the way
 * of a session; `settings` exits 1 for a URL it will not print.
 */
private fun runHook(argv: List<String>) {
    val event = argv.firstOrNull()
    var urlFlag: String? = null
    var background = false
    var valid = event in setOf("session-start", "session-end", "settings")
    var i = 1
    while (valid && i < argv.size) {
        when {
            argv[i] == "--url" && urlFlag == null && i + 1 < argv.size -> urlFlag = argv[++i]
            argv[i] == "--background" && event == "session-end" && !background -> background = true
            else -> valid = false
        }
        i++
    }
    if (!valid) {
        System.err.println(
            "usage: svod-engine hook session-start|session-end [--url <mcp-url>] [--background]  (token from SVOD_TOKEN or SVOD_AGENT_TOKEN)\n" +
                "       svod-engine hook settings [--url <mcp-url>]",
        )
        exitProcess(1)
    }
    if (event == "settings") return printHookSettings(urlFlag)
    // Before the URL and token checks, so that the background process reports them in the log.
    if (background) return dev.svod.engine.mcp.ClaudeCodeHookSetup.startSessionEnd(urlFlag, System.`in`, System.err)
    val url = mcpEndpoint(urlFlag)
    if (!isHttpUrl(url)) {
        System.err.println("svod-engine hook: the MCP URL is not an http(s) URL")
        return
    }
    val token = hookToken(System::getenv)
    if (token == null) {
        System.err.println("svod-engine hook: neither SVOD_TOKEN nor SVOD_AGENT_TOKEN is set")
        return
    }
    fun positive(name: String) = System.getenv(name)?.trim()?.toLongOrNull()?.takeIf { it > 0 }
    // stdout is what Claude Code reads: only the rule book goes there.
    val out = java.io.OutputStreamWriter(System.out, Charsets.UTF_8)
    System.setOut(System.err)
    val hook = dev.svod.engine.mcp.ClaudeCodeHook(
        url, token, System.`in`, out, System.err,
        timeout = positive("SVOD_HOOK_TIMEOUT_MS")?.let { java.time.Duration.ofMillis(it) },
        maxTranscriptChars = positive("SVOD_HOOK_MAX_TRANSCRIPT_CHARS")?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
            ?: dev.svod.engine.mcp.ClaudeCodeHook.DEFAULT_MAX_TRANSCRIPT_CHARS,
    )
    if (event == "session-start") hook.sessionStart() else hook.sessionEnd()
}

/** `svod-engine hook settings`: the settings JSON alone on stdout, notes on stderr. Edits nothing. */
private fun printHookSettings(urlFlag: String?) {
    val url = urlFlag?.trim()
    if (url != null) {
        val plain = isHttpUrl(url) &&
            java.net.URI(url).let { it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null }
        if (!plain) {
            System.err.println("svod-engine hook: --url must be an http(s) URL without user info, query or fragment")
            exitProcess(1)
        }
    }
    val launcher = ConfigInit.resolveLauncher()
    val windows = System.getProperty("os.name").startsWith("windows", ignoreCase = true)
    val json = dev.svod.engine.mcp.ClaudeCodeHookSetup.settingsJson(launcher, url, windows)
    System.out.write((json + "\n").toByteArray(Charsets.UTF_8))
    System.out.flush()
    System.err.println("Merge this by hand into ~/.claude/settings.json or a project's .claude/settings.json.")
    System.err.println("Set SVOD_TOKEN or SVOD_AGENT_TOKEN in the environment that starts Claude Code.")
    System.err.println("Session end needs a WRITE agent and memory.extractionProvider.")
    if (launcher == ConfigInit.DEFAULT_LAUNCHER) System.err.println("svod-engine must be on PATH.")
}

/** Removes every `--json` from [args]; the first value says whether one was present. */
internal fun splitJsonFlag(args: List<String>): Pair<Boolean, List<String>> =
    ("--json" in args) to args.filter { it != "--json" }

/**
 * Takes the first `--vault` and its value out of [args]: the id (null without the flag), the other args, and whether the
 * value is missing. A blank or dash-prefixed value counts as missing and stays in the args.
 */
internal fun splitVaultFlag(args: List<String>): Triple<String?, List<String>, Boolean> {
    val flag = args.indexOf("--vault")
    if (flag < 0) return Triple(null, args, false)
    val id = args.getOrNull(flag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") }
    val dropped = if (id == null) flag..flag else flag..flag + 1
    return Triple(id, args.filterIndexed { i, _ -> i !in dropped }, id == null)
}

/** The configured vault [vaultId] names, or the default vault when it is null; an unknown id never falls back. */
internal fun vaultPathFor(config: SvodConfig, vaultId: String?): Path {
    if (vaultId == null) return config.vault()
    val vault = requireNotNull(config.resolvedVaults().firstOrNull { it.id == vaultId }) { "unknown vault: $vaultId" }
    return Paths.get(vault.path)
}

/** The parsed arguments of `doctor`. */
internal data class DoctorArgs(val json: Boolean, val connect: Boolean, val agent: String?, val configPath: String?)

/** Options may stand anywhere; null on a usage error, and `--agent` needs `--connect`. */
internal fun parseDoctorArgs(argv: List<String>): DoctorArgs? {
    var json = false
    var connect = false
    var agent: String? = null
    var configPath: String? = null
    val rest = argv.iterator()
    while (rest.hasNext()) {
        val arg = rest.next()
        when {
            arg == "--json" -> json = true
            arg == "--connect" -> connect = true
            arg == "--agent" && agent == null ->
                agent = (if (rest.hasNext()) rest.next() else null)?.takeIf { it.isNotBlank() && !it.startsWith("-") } ?: return null
            arg.startsWith("-") || configPath != null -> return null
            else -> configPath = arg
        }
    }
    if (agent != null && !connect) return null
    return DoctorArgs(json, connect, agent, configPath)
}

/**
 * `svod-engine doctor [config.json] [--json] [--connect [--agent ID]]`: read-only setup check; exits 1 when any check
 * fails. `--connect` also logs in to the running engine (see [DoctorConnect]).
 */
private fun runDoctor(argv: List<String>) {
    val args = parseDoctorArgs(argv)
    if (args == null) {
        System.err.println("usage: svod-engine doctor [config.json] [--json] [--connect [--agent ID]]")
        exitProcess(2)
    }
    fun check(config: SvodConfig) =
        Doctor.run(config, expectRunning = args.connect) +
            (if (args.connect) DoctorConnect.run(config, args.agent) else emptyList())
    val checks = if (args.configPath == null) {
        check(SvodConfig.default(Paths.get(System.getProperty("user.home"), "svod-vault")))
    } else {
        val (config, fileChecks) = Doctor.checkConfigFile(Paths.get(args.configPath))
        if (config == null) fileChecks else fileChecks + check(config)
    }
    if (args.json) println(Doctor.formatJson(checks)) else Doctor.format(checks).forEach(::println)
    exitProcess(Doctor.exitCode(checks))
}

/** The parsed arguments of `service`. */
internal data class ServiceArgs(val configPath: String, val install: Boolean)

/** One config path, `--install` before or after it; null on a usage error. */
internal fun parseServiceArgs(argv: List<String>): ServiceArgs? {
    val rest = argv.filter { it != "--install" }
    if (rest.size != 1 || rest[0].startsWith("-")) return null
    return ServiceArgs(rest[0], "--install" in argv)
}

/** What `service` prints, and its exit code. [stdout] is printed as it is. */
internal data class ServiceReport(val stdout: String, val stderr: List<String>, val code: Int)

/**
 * The service file for [args]: printed (stdout holds only the file, so it can be redirected), or with `--install`
 * written to the user-level location under [home]. Refusals are one line and exit code 2. Takes no vault lock.
 */
internal fun serviceReport(args: ServiceArgs, osName: String, home: Path, launcher: String): ServiceReport {
    fun failed(message: String) = ServiceReport("", listOf("svod-engine service: $message"), 2)
    return try {
        val path = Paths.get(args.configPath).toAbsolutePath().normalize()
        ServiceFile.refusal(osName, launcher, path.toString())?.let { return failed(it) }
        val config = try {
            SvodConfig.loadOrThrowValidated(path)
        } catch (e: Exception) {
            return failed(startErrorLine(e, null, path) ?: throw e)
        }
        val service = ServiceFile.prepare(config, path.toString(), Files.readString(path), osName, home, launcher)
        val warnings = service.warnings.map { "warning: $it" }
        val enable = listOf("stop an engine started by hand first: it holds the port and the vault lock") +
            listOfNotNull(service.logDir?.takeIf { !args.install }?.let { "  mkdir -p ${ConfigInit.shellPath(it, windows = false)}" }) +
            service.enableCommands.map { "  $it" } +
            service.enableNote
        if (args.install) {
            ServiceFile.install(service)
            val lines = listOf("service: wrote ${service.target}", "to enable it:") + enable
            ServiceReport(lines.joinToString("\n", postfix = "\n"), warnings, 0)
        } else {
            val hints = listOf("service: save the output as ${service.target} (or run again with --install), then:") + enable
            ServiceReport(service.content, warnings + hints, 0)
        }
    } catch (e: IllegalArgumentException) {
        failed("${e.message}")
    } catch (e: IllegalStateException) {
        failed("${e.message}")
    } catch (e: java.io.IOException) {
        failed("cannot read or write ${e.message} (${e.javaClass.simpleName})")
    }
}

/** `svod-engine service <config.json> [--install]`: a launchd or systemd user service for the engine. */
private fun runService(argv: List<String>) {
    val args = parseServiceArgs(argv)
    if (args == null) {
        System.err.println("usage: svod-engine service <config.json> [--install]")
        exitProcess(2)
    }
    // UTF-8 whatever the locale says: the file declares it and holds paths.
    val out = java.io.PrintStream(System.out, true, Charsets.UTF_8)
    val err = java.io.PrintStream(System.err, true, Charsets.UTF_8)
    // As in runAgents: logback's console appender writes to System.out, which would put log lines into the file.
    System.setOut(System.err)
    val report = serviceReport(
        args, System.getProperty("os.name"), Paths.get(System.getProperty("user.home")), ConfigInit.resolveLauncher(),
    )
    report.stderr.forEach(err::println)
    out.print(report.stdout)
    out.flush()
    exitProcess(report.code)
}

/** `svod-engine eval <config.json> <golden.jsonl>`: score search on the vault; engine stopped, no notes written. */
private fun runEval(args: List<String>) {
    if (args.size != 2 || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine eval <config.json> <golden.jsonl>")
        exitProcess(2)
    }
    try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        VaultEval.run(config, Paths.get(args[1]))
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine eval: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine eval: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        // An unreadable config or golden file is a usage problem, not a crash.
        System.err.println("svod-engine eval: cannot read ${e.message}")
        exitProcess(2)
    }
}

/** `svod-engine digest <config.json> [folder...]`: generated index.md + log.md per folder; engine stopped. */
private fun runDigest(args: List<String>) {
    if (args.isEmpty() || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine digest <config.json> [folder...]")
        exitProcess(2)
    }
    try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(config.vault(), scope, SecretScanner(config.secretScanning)).use { engine ->
            val r = runBlocking { FolderDigest.run(engine, args.drop(1)) }
            println("digest: ${r.written.size} written, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped")
            r.skipped.forEach { (folder, reason) -> println("  skipped $folder: $reason") }
        }
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine digest: ${e.message} — stop the engine first (digest runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine digest: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine digest: cannot read ${e.message}")
        exitProcess(2)
    }
}

/**
 * Opens the config's default vault ([SvodConfig.vault], which honours `vaults` over `vaultPath`) and exports its
 * rules into [target]. The inside-the-vault guard uses the root the engine actually opened.
 */
internal fun exportRules(config: SvodConfig, target: Path): RulesExport.Result {
    val vault = config.vault()
    // SvodEngine.open creates and git-inits a missing root; a mistyped or unmounted vault would then export
    // zero rules and blank the managed section of an existing file.
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    // No configured vault may receive the file, not only the default one being exported.
    config.resolvedVaults().forEach { RulesExport.requireOutside(target, Paths.get(it.path)) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        runBlocking { RulesExport.export(engine, engine.root, target) }
    }
}

/** `svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>`: managed rules section; engine stopped. */
private fun runExportRules(args: List<String>) {
    if (args.size != 2 || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>")
        exitProcess(2)
    }
    try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        val r = exportRules(config, Paths.get(args[1]))
        println("export-rules: ${r.rules} rules → ${r.target} (${if (r.changed) "written" else "unchanged"})")
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine export-rules: ${e.message} — stop the engine first (export-rules runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine export-rules: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine export-rules: cannot read or write ${e.message}")
        exitProcess(2)
    }
}

/**
 * Lints the config's default vault ([SvodConfig.vault]), or the one [vaultId] names, and returns the report lines and the exit code: 1 when there
 * are failing findings, else 0. Writes nothing to the vault. With [json] the lines are one JSON object
 * `{command, exitCode, summary, findings:[{check, level, path, message, fix}]}`; the exit code is the same.
 * With [codeRoot] (`--code-root`), active notes naming a repo-relative file missing under it are reported too, and,
 * when it has a full git history, files committed more than a day after the note, as warnings (exit code unchanged).
 * With [orphans] (`--orphans`), notes nothing links to are reported as warnings: they alone leave the exit code 0.
 * Leaked secrets are always checked, whatever `secretScanning` is; the report holds the rule id and line, never the value.
 * With [requireApproved] (`--require-approved`), notes under that folder that no person's approval covers fail too; a
 * folder that is not in the vault, or a shallow vault clone, is an [IllegalArgumentException].
 */
internal fun lintReport(
    config: SvodConfig,
    staleDays: Int,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
    json: Boolean = false,
    reviewDays: Int = VaultLint.DEFAULT_REVIEW_DAYS,
    codeRoot: Path? = null,
    orphans: Boolean = false,
    requireApproved: String? = null,
    vaultId: String? = null,
): Pair<List<String>, Int> {
    val vault = vaultPathFor(config, vaultId)
    // SvodEngine.open would create and git-init a mistyped or unmounted vault path, or commit every file of an
    // existing directory that is not a vault yet.
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    if (codeRoot != null) require(Files.isDirectory(codeRoot)) { "code root not found: $codeRoot" }
    // In a shallow vault clone every old note seems to date from the boundary commit, which would hide changed files.
    val vaultShallow = codeRoot != null && CodeHistory.isShallow(vault)
    val codeHistory = codeRoot?.takeIf { !vaultShallow }?.let { CodeHistory.open(it) }
    val approvedFolder = requireApproved?.trim()?.trim('/')
    if (approvedFolder != null) {
        val segments = approvedFolder.split('/')
        require(segments.none { it.isBlank() || it.startsWith(".") } && segments.first() != "messy") {
            "--require-approved needs a folder of the vault, not messy/ or a dot-folder: $requireApproved"
        }
        require(hasFolder(vault, segments)) { "folder not found in the vault: $requireApproved" }
        require(!CodeHistory.isShallow(vault)) { "--require-approved needs the full git history; the vault is a shallow clone" }
    }
    val agentEmails = agentEmails(config)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val findings = SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        runBlocking {
            VaultLint.run(
                engine, staleDays, nowEpoch, reviewDays, codeRoot, scanSecrets = true, orphans = orphans, codeHistory = codeHistory,
                requireApproved = approvedFolder, agentEmails = agentEmails,
            )
        }
    }
    fun count(vararg kinds: VaultLint.Kind) = findings.count { it.kind in kinds }
    val expired = count(VaultLint.Kind.EXPIRED)
    val contradictions = count(VaultLint.Kind.DANGLING_CONTRADICTS, VaultLint.Kind.UNRESOLVED_CONTRADICTION)
    val stale = count(VaultLint.Kind.STALE)
    val pendingReview = count(VaultLint.Kind.PENDING_REVIEW)
    val brokenLinks = count(VaultLint.Kind.BROKEN_LINK)
    val duplicates = count(VaultLint.Kind.DUPLICATE)
    val missingCodeRefs = count(VaultLint.Kind.MISSING_CODE_REF)
    val changedCodeRefs = count(VaultLint.Kind.CHANGED_CODE_REF)
    val secrets = count(VaultLint.Kind.SECRET)
    val orphanCount = count(VaultLint.Kind.ORPHAN)
    val unapproved = count(VaultLint.Kind.UNAPPROVED)
    val expiringSoon = count(VaultLint.Kind.EXPIRING_SOON)
    val code = if (findings.any { VaultLint.level(it.kind) == "fail" }) 1 else 0
    if (json) {
        val obj = buildJsonObject {
            put("command", "lint")
            put("exitCode", code)
            putJsonObject("summary") {
                put("total", findings.size)
                put("expired", expired)
                put("expiringSoon", expiringSoon)
                put("contradictions", contradictions)
                put("stale", stale)
                put("pendingReview", pendingReview)
                put("brokenLinks", brokenLinks)
                put("duplicates", duplicates)
                put("secrets", secrets)
                put("missingCodeRefs", missingCodeRefs)
                put("changedCodeRefs", changedCodeRefs)
                if (codeRoot != null) put("codeHistoryChecked", codeHistory != null && !codeHistory.failed)
                put("orphans", orphanCount)
                put("staleDays", staleDays)
                put("reviewDays", reviewDays)
                if (vaultId != null) put("vault", vaultId)
                if (codeRoot != null) put("codeRoot", codeRoot.toAbsolutePath().toString())
                if (approvedFolder != null) {
                    put("unapproved", unapproved)
                    put("requireApproved", approvedFolder)
                }
            }
            putJsonArray("findings") {
                findings.forEach { f ->
                    addJsonObject {
                        put("check", VaultLint.label(f.kind))
                        put("level", VaultLint.level(f.kind))
                        put("path", f.path)
                        put("message", f.detail)
                        put("fix", VaultLint.fix(f.kind))
                    }
                }
            }
        }
        return listOf(obj.toString()) to code
    }
    val lines = ArrayList<String>()
    lines += "lint: ${findings.size} findings ($expired expired, $contradictions contradictions, " +
        "$stale stale, $pendingReview pending review, $brokenLinks broken links, $duplicates duplicates, " +
        "$secrets secrets" +
        (if (expiringSoon > 0) ", $expiringSoon expiring soon" else "") +
        (if (codeRoot != null) ", $missingCodeRefs missing code refs" else "") +
        (if (codeHistory != null) ", $changedCodeRefs changed code refs" else "") +
        (if (orphans) ", $orphanCount orphans" else "") +
        (if (approvedFolder != null) ", $unapproved unapproved" else "") + ")"
    if (vaultId != null) lines += "  vault: $vaultId"
    if (codeRoot != null && codeHistory == null) {
        lines += "  note: changed code refs not checked: the ${if (vaultShallow) "vault" else "code root"} has no full git history"
    } else if (codeHistory?.failed == true) {
        lines += "  note: changed code refs only partly checked: git log failed or timed out in the code root"
    }
    findings.forEach { lines += "  ${VaultLint.label(it.kind)}  ${it.path}  ${it.detail}" }
    return lines to code
}

/** Whether [segments] name a real directory under [vault], spelled exactly so (no symlink, no other letter case). */
private fun hasFolder(vault: Path, segments: List<String>): Boolean {
    var dir = vault
    for (name in segments) {
        dir = Files.list(dir).use { s -> s.filter { it.fileName.toString() == name }.findFirst().orElse(null) } ?: return false
        if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
    }
    return true
}

/**
 * `svod-engine lint <config.json> [--vault <id>] [--stale-days N] [--review-days N] [--code-root DIR] [--orphans] [--require-approved FOLDER] [--json]`: read-only
 * health report of the default vault, or the one `--vault` names; engine stopped. `--code-root` also checks repo-relative file paths named in active notes
 * (missing files fail; files committed after the note only warn);
 * `--orphans` also reports notes nothing links to (warnings); `--require-approved` also fails on notes under a folder
 * that no person's approval covers.
 */
private fun runLint(rawArgs: List<String>) {
    val usage = "usage: svod-engine lint <config.json> [--vault <id>] [--stale-days N] [--review-days N] [--code-root DIR] [--orphans] [--require-approved FOLDER] [--json]"
    val (vaultId, vaultArgv, vaultMissing) = splitVaultFlag(rawArgs)
    if (vaultMissing) {
        System.err.println("svod-engine lint: --vault needs a vault id")
        System.err.println(usage)
        exitProcess(2)
    }
    val (json, jsonArgv) = splitJsonFlag(vaultArgv)
    val orphans = "--orphans" in jsonArgv
    val argv = jsonArgv.filter { it != "--orphans" }
    val flag = argv.indexOf("--stale-days")
    val staleDays = if (flag < 0) 180 else argv.getOrNull(flag + 1)?.toIntOrNull()?.takeIf { it > 0 }
    val reviewFlag = argv.indexOf("--review-days")
    val reviewDays = if (reviewFlag < 0) VaultLint.DEFAULT_REVIEW_DAYS else argv.getOrNull(reviewFlag + 1)?.toIntOrNull()?.takeIf { it > 0 }
    val codeFlag = argv.indexOf("--code-root")
    val codeRootArg = if (codeFlag < 0) null else argv.getOrNull(codeFlag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") }
    val codeRootMissing = codeFlag >= 0 && codeRootArg == null
    val approvedFlag = argv.indexOf("--require-approved")
    val approvedArg = if (approvedFlag < 0) null else argv.getOrNull(approvedFlag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") }
    val approvedMissing = approvedFlag >= 0 && approvedArg == null
    // Drop each flag and its value before the positional check.
    val dropped = listOf(flag, reviewFlag, codeFlag, approvedFlag).filter { it >= 0 }.flatMap { listOf(it, it + 1) }.toSet()
    val args = argv.filterIndexed { i, _ -> i !in dropped }
    if (staleDays == null || reviewDays == null || codeRootMissing || approvedMissing || args.size != 1 || args.any { it.startsWith("-") }) {
        if (flag >= 0 && staleDays == null) System.err.println("svod-engine lint: --stale-days needs a positive whole number")
        if (reviewFlag >= 0 && reviewDays == null) System.err.println("svod-engine lint: --review-days needs a positive whole number")
        if (codeRootMissing) System.err.println("svod-engine lint: --code-root needs a directory")
        if (approvedMissing) System.err.println("svod-engine lint: --require-approved needs a folder")
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        lintReport(
            config, staleDays, json = json, reviewDays = reviewDays, codeRoot = codeRootArg?.let { Paths.get(it) }, orphans = orphans,
            requireApproved = approvedArg, vaultId = vaultId,
        )
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine lint: ${e.message} — stop the engine first (lint runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine lint: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine lint: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine lint: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        // An uncaught exception would exit the JVM with 1, the code that means "findings".
        System.err.println("svod-engine lint: failed: $e")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Per-agent report of the config's default vault, or the one [vaultId] names, since [since] (an ISO-8601 date or instant, else the whole history),
 * as lines and exit code 0. Commits are matched to agents by their `Svod-Agent` trailer, else by the author email of an
 * unbound configured agent; all other commits count as "others". Reads the audit log for outcome counts. Writes nothing.
 */
internal fun agentReportReport(
    config: SvodConfig,
    since: String?,
    json: Boolean = false,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
    vaultId: String? = null,
): Pair<List<String>, Int> {
    val vault = vaultPathFor(config, vaultId)
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    val sinceMs: Long? = since?.let {
        try {
            java.time.Instant.parse(it).toEpochMilli()
        } catch (_: java.time.format.DateTimeParseException) {
            try {
                java.time.LocalDate.parse(it).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
            } catch (_: java.time.format.DateTimeParseException) {
                throw IllegalArgumentException("since must be an ISO-8601 date or instant")
            }
        }
    }
    // Same email rule as undo-agent: only an unbound agent's author email identifies it.
    val unboundByEmail = config.agents.flatMap { a -> undoMatcher(config, a.agentId).emails.map { it to a.agentId } }.toMap()
    val identify: (dev.svod.engine.core.ChangeEntry) -> String? = { c -> c.agent ?: unboundByEmail[c.authorEmail] }
    // The git window gets the parsed instant, never the raw text: a branch or tag named like the date would
    // otherwise resolve as a commit and the commit window would disagree with the audit window.
    val sinceInstant = sinceMs?.let { java.time.Instant.ofEpochMilli(it).toString() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val report = SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        // Read the audit log only once the vault lock is held (a running engine fails fast above).
        val page = AuditLog.query(AuditLog.fileFor(vault), sinceMs = sinceMs, limit = Int.MAX_VALUE)
        val audit = page.entries.groupBy { it.agentId }
            .mapValues { (_, list) -> list.groupingBy { it.outcome }.eachCount() }
        runBlocking {
            AgentReport.build(engine, identify, config.agents.map { it.agentId }, sinceInstant, audit, page.skipped, nowEpoch)
        }
    }
    fun iso(epoch: Long?) = epoch?.let { java.time.Instant.ofEpochSecond(it).toString() }
    val agentCommits = report.rows.sumOf { it.commits }
    if (json) {
        val obj = buildJsonObject {
            put("command", "agent-report")
            put("exitCode", 0)
            putJsonObject("summary") {
                put("since", since)
                put("agents", report.rows.size)
                put("agentCommits", agentCommits)
                put("otherCommits", report.otherCommits)
                put("auditSkipped", report.auditSkipped)
                if (vaultId != null) put("vault", vaultId)
            }
            putJsonArray("agents") {
                report.rows.forEach { r ->
                    addJsonObject {
                        put("agent", r.agent)
                        put("configured", r.configured)
                        put("commits", r.commits)
                        put("created", r.created)
                        put("changed", r.changed)
                        put("deleted", r.deleted)
                        put("moved", r.moved)
                        put("restored", r.restored)
                        put("paths", r.paths)
                        put("firstAt", iso(r.firstEpoch))
                        put("lastAt", iso(r.lastEpoch))
                        putJsonArray("held") { r.held.forEach { add(it) } }
                        putJsonObject("audit") { r.audit.toSortedMap().forEach { (k, v) -> put(k, v) } }
                    }
                }
            }
        }
        return listOf(obj.toString()) to 0
    }
    val lines = ArrayList<String>()
    lines += "agent-report: ${report.rows.size} agents since ${since ?: "start"} " +
        "($agentCommits commits by agents, ${report.otherCommits} by others)"
    if (vaultId != null) lines += "  vault: $vaultId"
    report.rows.forEach { r ->
        fun a(k: String) = r.audit[k] ?: 0
        lines += "  ${r.agent}  commits ${r.commits}  created ${r.created}  changed ${r.changed}  deleted ${r.deleted}  " +
            "moved ${r.moved}  restored ${r.restored}  held ${r.held.size}  ok ${a("ok")}  blocked ${a("blocked")}  denied ${a("denied")}  " +
            "conflicts ${a("conflict")}  rate-limited ${a("rate_limited")}  last ${iso(r.lastEpoch) ?: "-"}"
        r.held.forEach { lines += "    held  $it" }
    }
    return lines to 0
}

/** `svod-engine agent-report <config.json> [--since <ISO date|instant>] [--vault <id>] [--json]`: read-only, engine stopped. */
private fun runAgentReport(rawArgs: List<String>) {
    val usage = "usage: svod-engine agent-report <config.json> [--since <date|instant>] [--vault <id>] [--json]"
    val (vaultId, vaultArgv, vaultMissing) = splitVaultFlag(rawArgs)
    if (vaultMissing) {
        System.err.println("svod-engine agent-report: --vault needs a vault id")
        System.err.println(usage)
        exitProcess(2)
    }
    val (json, argv) = splitJsonFlag(vaultArgv)
    val flag = argv.indexOf("--since")
    val since = if (flag >= 0) argv.getOrNull(flag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val args = if (flag >= 0) argv.filterIndexed { i, _ -> i != flag && i != flag + 1 } else argv
    if ((flag >= 0 && since == null) || args.size != 1 || args.any { it.startsWith("-") }) {
        if (flag >= 0 && since == null) System.err.println("svod-engine agent-report: --since needs an ISO date or instant")
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        agentReportReport(config, since, json, vaultId = vaultId)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine agent-report: ${e.message} — stop the engine first (agent-report runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine agent-report: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine agent-report: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine agent-report: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine agent-report: failed: $e")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Access of every configured agent as lines and exit code 0 (see [AgentAccessReport]). Takes no vault lock and writes
 * nothing.
 */
internal fun agentsReport(
    config: SvodConfig,
    json: Boolean = false,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
): Pair<List<String>, Int> {
    val report = AgentAccessReport.build(config, nowEpoch)
    val lines = if (json) listOf(AgentAccessReport.formatJson(report, nowEpoch)) else AgentAccessReport.formatText(report)
    return lines to 0
}

/** `svod-engine agents <config.json> [--json]`: read-only, works with the engine running. */
private fun runAgents(argv: List<String>) {
    val (json, args) = splitJsonFlag(argv)
    if (args.size != 1 || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine agents <config.json> [--json]")
        exitProcess(2)
    }
    // Only the report goes to stdout: loading a config with a stale grant logs a warning, and logback's console
    // appender writes to System.out, which would put a log line in front of the JSON.
    val out = System.out
    System.setOut(System.err)
    val (lines, code) = try {
        agentsReport(SvodConfig.loadOrThrowValidated(Paths.get(args[0])), json)
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        System.err.println("svod-engine agents: cannot parse ${args[0]}; run svod-engine doctor")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine agents: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine agents: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine agents: failed: $e")
        exitProcess(2)
    }
    lines.forEach(out::println)
    exitProcess(code)
}

/**
 * Digest of the notes waiting in the Memory review queue of the config's default vault, or the one [vaultId] names, as
 * lines and exit code 0:
 * who made each note's latest commit, when, and how long it has waited. [since] (an ISO-8601 date or instant) lists
 * only items changed since then. Reads the last committed state through [VaultReader], so it takes no vault lock and
 * works with the engine running. Writes nothing and prints no note text.
 *
 * [links] adds a viewer link per item, under [url] or else the config's own address, for the default vault only.
 * [chat] gives one `{"text": ...}` JSON object instead. [quietIfEmpty] gives no lines when the whole queue is empty.
 */
internal fun reviewDigestReport(
    config: SvodConfig,
    since: String?,
    json: Boolean = false,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
    vaultId: String? = null,
    links: Boolean = false,
    url: String? = null,
    chat: Boolean = false,
    quietIfEmpty: Boolean = false,
): Pair<List<String>, Int> {
    val vault = vaultPathFor(config, vaultId)
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    val sinceEpoch = sinceEpochSecond(since)
    val linkFor: ((String) -> String)? = if (!links) null else {
        val base = reviewLinkBase(config, vaultId, url)
        val link: (String) -> String = { MemoryReview.reviewLink(base, it) }
        link
    }
    val identify = commitAgent(config)
    val digest = VaultReader.open(vault).use { ReviewDigest.build(it, identify, sinceEpoch, nowEpoch) }
    if (quietIfEmpty && digest.pending == 0) return emptyList<String>() to 0
    if (chat) {
        val text = ReviewDigest.chatText(digest, since, vaultId, linkFor)
        return listOf(buildJsonObject { put("text", text) }.toString()) to 0
    }
    if (json) {
        val obj = buildJsonObject {
            put("command", "review-digest")
            put("exitCode", 0)
            putJsonObject("summary") {
                put("since", since)
                put("pending", digest.pending)
                put("shown", digest.items.size)
                put("oldestWaitDays", digest.oldestWaitDays)
                put("oldestPath", digest.oldestPath)
                if (vaultId != null) put("vault", vaultId)
            }
            putJsonArray("items") {
                digest.items.forEach { i ->
                    addJsonObject {
                        put("path", i.path)
                        put("type", i.type)
                        put("needsReview", i.needsReview)
                        put("agent", i.agent)
                        put("author", i.author)
                        put("changedAt", java.time.Instant.ofEpochSecond(i.changedEpoch).toString())
                        put("waitDays", i.waitDays)
                        if (linkFor != null) put("reviewUrl", linkFor(i.path))
                    }
                }
            }
        }
        return listOf(obj.toString()) to 0
    }
    val lines = ArrayList<String>()
    if (digest.pending == 0) {
        lines += "review-digest: nothing awaits review"
    } else {
        lines += "review-digest: ${digest.pending} pending, ${digest.items.size} shown since ${since ?: "start"}, " +
            "oldest waiting ${digest.oldestWaitDays} days (${digest.oldestPath})"
        digest.items.forEach {
            lines += "  ${it.waitDays}d  ${it.agent ?: it.author}  ${it.path}"
            if (linkFor != null) lines += "      ${linkFor(it.path)}"
        }
    }
    if (vaultId != null) lines.add(1, "  vault: $vaultId")
    return lines.map(::onOneLine) to 0
}

/** The viewer address for `review-digest --links`. A viewer link names no vault, so only the default vault has one. */
private fun reviewLinkBase(config: SvodConfig, vaultId: String?, url: String?): String {
    require(vaultId == null || vaultId == config.defaultVaultId()) {
        "--links works only for the default vault: a viewer link names no vault"
    }
    if (url != null) {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        // A login in the address would be sent to everyone who gets the digest. The message does not quote the value,
        // which may hold a password.
        require(
            uri != null && uri.scheme?.lowercase() in setOf("http", "https") && uri.rawAuthority != null &&
                '@' !in uri.rawAuthority && uri.rawQuery == null && uri.rawFragment == null,
        ) { "--url must be an http or https address without a login, query or fragment" }
        return if (url.endsWith("/")) url else "$url/"
    }
    val own = if (config.appApiPort == 0) null else ConfigInit.reviewViewerUrl(config, config.appApiPort)
    return requireNotNull(own) { "the config does not give the viewer's address; pass --url <base>" }
}

/** An ISO-8601 date (its start in UTC) or instant as epoch seconds; null without [since]. */
internal fun sinceEpochSecond(since: String?): Long? = since?.let {
    try {
        java.time.Instant.parse(it).epochSecond
    } catch (_: java.time.format.DateTimeParseException) {
        try {
            java.time.LocalDate.parse(it).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        } catch (_: java.time.format.DateTimeParseException) {
            throw IllegalArgumentException("since must be an ISO-8601 date or instant")
        }
    }
}

/** The agent of a commit: its `Svod-Agent` trailer, else the unbound agent with its author email, as in `undo-agent`. */
private fun commitAgent(config: SvodConfig): (dev.svod.engine.core.CommitInfo) -> String? {
    val unboundByEmail = config.agents.flatMap { a -> undoMatcher(config, a.agentId).emails.map { it to a.agentId } }.toMap()
    return { c -> c.agent ?: unboundByEmail[c.authorEmail] }
}

/**
 * [commitAgent], plus what an agent wrote before it was bound to a person: it has no trailer, but is still its
 * proposal. An address that a person uses too names nobody, as in [agentEmails].
 */
internal fun reviewIdentify(config: SvodConfig): (dev.svod.engine.core.CommitInfo) -> String? {
    val byCommit = commitAgent(config)
    val userEmails = config.users.mapNotNull { it.email?.trim()?.lowercase() }.toSet()
    val beforeBinding = config.agents.filter { it.user != null }
        .associate { (it.email ?: "${it.agentId}@agents.svod.local") to it.agentId }
        .filterKeys { it.trim().lowercase() !in userEmails }
    return { c -> byCommit(c) ?: beforeBinding[c.authorEmail] }
}

/**
 * Review outcomes per proposing agent for the config's default vault, or the one [vaultId] names, as lines and exit
 * code 0 (see [ReviewStats]). [since] (an ISO-8601 date or instant) keeps only decisions made since then; waiting is
 * the whole queue. Reads the last committed state through [VaultReader], so it works with the engine running. Writes
 * nothing and prints no note text or review reason.
 */
internal fun reviewStatsReport(
    config: SvodConfig,
    since: String?,
    json: Boolean = false,
    vaultId: String? = null,
    nowEpoch: Long = System.currentTimeMillis() / 1000,
): Pair<List<String>, Int> {
    val vault = vaultPathFor(config, vaultId)
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    // In a shallow clone the boundary commit seems to have written every older note, so its author would get them all.
    require(!CodeHistory.isShallow(vault)) { "review-stats needs the full git history; the vault is a shallow clone" }
    val sinceEpoch = sinceEpochSecond(since)
    val identify = reviewIdentify(config)
    val stats =VaultReader.open(vault).use { ReviewStats.build(it, identify, sinceEpoch, nowEpoch) }
    if (json) {
        val obj = buildJsonObject {
            put("command", "review-stats")
            put("exitCode", 0)
            putJsonObject("summary") {
                put("since", since)
                put("vault", vaultId)
                put("approved", stats.approved)
                put("declined", stats.declined)
                put("waiting", stats.waiting)
            }
            putJsonArray("agents") {
                stats.rows.forEach { r ->
                    addJsonObject {
                        put("agent", r.agent)
                        put("approved", r.approved)
                        put("declined", r.declined)
                        put("waiting", r.waiting)
                        putJsonArray("declinedPaths") { r.declinedPaths.forEach { add(it) } }
                    }
                }
            }
        }
        return listOf(obj.toString()) to 0
    }
    val lines = ArrayList<String>()
    lines += "review-stats: ${stats.approved} approved, ${stats.declined} declined, ${stats.waiting} waiting; " +
        "decisions since ${since ?: "start"}, waiting covers the whole queue"
    stats.rows.forEach { r ->
        lines += "  ${r.agent ?: "(no agent)"}  approved ${r.approved}  declined ${r.declined}  waiting ${r.waiting}"
        r.declinedPaths.forEach { lines += "    $it" }
    }
    return lines.map(::onOneLine) to 0
}

/** `svod-engine review-stats <config.json> [--since <ISO date|instant>] [--vault <id>] [--json]`: read-only, works with the engine running. */
private fun runReviewStats(rawArgs: List<String>) {
    val usage = "usage: svod-engine review-stats <config.json> [--since <date|instant>] [--vault <id>] [--json]"
    val (vaultId, vaultArgv, vaultMissing) = splitVaultFlag(rawArgs)
    if (vaultMissing) {
        System.err.println("svod-engine review-stats: --vault needs a vault id")
        System.err.println(usage)
        exitProcess(2)
    }
    val (json, argv) = splitJsonFlag(vaultArgv)
    val flag = argv.indexOf("--since")
    val since = if (flag >= 0) argv.getOrNull(flag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val args = if (flag >= 0) argv.filterIndexed { i, _ -> i != flag && i != flag + 1 } else argv
    if ((flag >= 0 && since == null) || args.size != 1 || args.any { it.startsWith("-") }) {
        if (flag >= 0 && since == null) System.err.println("svod-engine review-stats: --since needs an ISO date or instant")
        System.err.println(usage)
        exitProcess(2)
    }
    // As in runAgents: logback's console appender writes to System.out, which would put log lines in front of the JSON.
    val out = System.out
    System.setOut(System.err)
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        reviewStatsReport(config, since, json, vaultId = vaultId)
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        System.err.println("svod-engine review-stats: cannot parse ${args[0]}; run svod-engine doctor")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine review-stats: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine review-stats: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine review-stats: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine review-stats: failed: $e")
        exitProcess(2)
    }
    lines.forEach(out::println)
    exitProcess(code)
}

/** [s] with control characters and line separators as `\uXXXX`: a path is a client's text and could fake a report line. */
private fun onOneLine(s: String): String =
    if (s.none(::breaksLine)) s
    else buildString { for (c in s) if (breaksLine(c)) append("\\u%04x".format(c.code)) else append(c) }

private fun breaksLine(c: Char): Boolean = c.isISOControl() || c == '\u2028' || c == '\u2029'

/** The parsed arguments of `review-digest`. */
internal data class ReviewDigestArgs(
    val configPath: String,
    val since: String? = null,
    val vaultId: String? = null,
    val json: Boolean = false,
    val links: Boolean = false,
    val url: String? = null,
    val chat: Boolean = false,
    val quietIfEmpty: Boolean = false,
)

/** Options may stand anywhere, each once; null on a usage error, which [complain] explains for a missing value. */
internal fun parseReviewDigestArgs(argv: List<String>, complain: (String) -> Unit = {}): ReviewDigestArgs? {
    val positionals = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    var since: String? = null
    var vaultId: String? = null
    var url: String? = null
    var format: String? = null
    var i = 0
    // The next argument as the current option's value; a blank or dash-prefixed one is not taken.
    fun value(): String? = argv.getOrNull(i + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") }?.also { i++ }
    while (i < argv.size) {
        val arg = argv[i]
        if (!arg.startsWith("-")) {
            positionals += arg
        } else {
            if (!seen.add(arg)) return null
            when (arg) {
                "--json", "--links", "--quiet-if-empty" -> {}
                "--since" -> since = value() ?: run { complain("--since needs an ISO date or instant"); return null }
                "--vault" -> vaultId = value() ?: run { complain("--vault needs a vault id"); return null }
                "--url" -> url = value() ?: return null
                "--format" -> format = value()?.takeIf { it == "chat" } ?: return null
                else -> return null
            }
        }
        i++
    }
    val json = "--json" in seen
    val links = "--links" in seen
    if (positionals.size != 1 || (url != null && !links) || (format != null && json)) return null
    return ReviewDigestArgs(
        positionals[0], since, vaultId, json, links, url, format != null, "--quiet-if-empty" in seen,
    )
}

/**
 * `svod-engine review-digest <config.json> [--since <ISO date|instant>] [--vault <id>] [--json] [--links [--url <base>]]
 * [--format chat] [--quiet-if-empty]`: read-only, works with the engine running.
 */
private fun runReviewDigest(rawArgs: List<String>) {
    val usage = "usage: svod-engine review-digest <config.json> [--since <date|instant>] [--vault <id>] [--json] " +
        "[--links [--url <base>]] [--format chat] [--quiet-if-empty]"
    val args = parseReviewDigestArgs(rawArgs) { System.err.println("svod-engine review-digest: $it") }
    if (args == null) {
        System.err.println(usage)
        exitProcess(2)
    }
    // As in runAgents: logback's console appender writes to System.out, which would put log lines in front of the JSON.
    val out = System.out
    System.setOut(System.err)
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args.configPath))
        reviewDigestReport(
            config, args.since, args.json, vaultId = args.vaultId, links = args.links, url = args.url,
            chat = args.chat, quietIfEmpty = args.quietIfEmpty,
        )
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        System.err.println("svod-engine review-digest: cannot parse ${args.configPath}; run svod-engine doctor")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine review-digest: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine review-digest: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine review-digest: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine review-digest: failed: $e")
        exitProcess(2)
    }
    lines.forEach(out::println)
    exitProcess(code)
}

/** `svod-engine review <config.json> list|show|approve|decline`: the running engine's review queue, see [reviewReport]. */
private fun runReview(args: List<String>) {
    // UTF-8 whatever the locale says, so a C locale does not turn letters into `?`.
    val out = java.io.PrintStream(System.out, true, Charsets.UTF_8)
    val err = java.io.PrintStream(System.err, true, Charsets.UTF_8)
    // As in runAgents: logback's console appender writes to System.out, which would put log lines into the report.
    System.setOut(System.err)
    val (lines, code) = try {
        reviewReport(args, System.getenv("SVOD_API_KEY"))
    } catch (e: Exception) {
        // An uncaught exception would exit the JVM with 1, the code that means "refused".
        err.println("svod-engine review: failed: ${e.javaClass.simpleName}")
        exitProcess(2)
    }
    lines.forEach((if (code == 0) out else err)::println)
    exitProcess(code)
}

/** `svod-engine evidence-pack <config.json> --out <dir> [--since <ISO date|instant>]`: read-only, engine stopped. */
private fun runEvidencePack(argv: List<String>) {
    val usage = "usage: svod-engine evidence-pack <config.json> --out <dir> [--since <date|instant>]"
    val outFlag = argv.indexOf("--out")
    val out = if (outFlag >= 0) argv.getOrNull(outFlag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val sinceFlag = argv.indexOf("--since")
    val since = if (sinceFlag >= 0) argv.getOrNull(sinceFlag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val dropped = listOf(outFlag, sinceFlag).filter { it >= 0 }.flatMap { listOf(it, it + 1) }.toSet()
    val args = argv.filterIndexed { i, _ -> i !in dropped }
    if (out == null || (sinceFlag >= 0 && since == null) || args.size != 1 || args.any { it.startsWith("-") }) {
        if (outFlag < 0 || out == null) System.err.println("svod-engine evidence-pack: --out needs a directory")
        if (sinceFlag >= 0 && since == null) System.err.println("svod-engine evidence-pack: --since needs an ISO date or instant")
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        evidencePackReport(Paths.get(args[0]), Paths.get(out), since)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine evidence-pack: ${e.message} — stop the engine first (evidence-pack runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine evidence-pack: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine evidence-pack: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine evidence-pack: cannot read or write ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine evidence-pack: failed: $e")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/** `svod-engine restore-check <config.json> [--vault <id>] [--json]`: read-only, works with the engine running. */
private fun runRestoreCheck(argv: List<String>) {
    val usage = "usage: svod-engine restore-check <config.json> [--vault <id>] [--json]"
    val (json, rest) = splitJsonFlag(argv)
    val flag = rest.indexOf("--vault")
    val vaultId = if (flag >= 0) rest.getOrNull(flag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val args = if (flag >= 0) rest.filterIndexed { i, _ -> i != flag && i != flag + 1 } else rest
    if ((flag >= 0 && vaultId == null) || args.size != 1 || args.any { it.startsWith("-") }) {
        if (flag >= 0 && vaultId == null) System.err.println("svod-engine restore-check: --vault needs a vault id")
        System.err.println(usage)
        exitProcess(2)
    }
    // As in runAgents: logback's console appender writes to System.out, which would put log lines in front of the JSON.
    val out = System.out
    System.setOut(System.err)
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        dev.svod.engine.sync.PinnedHttps.enable(config.denyPrivateRemotes)
        restoreCheckReport(config, vaultId, json)
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        System.err.println("svod-engine restore-check: cannot parse ${args[0]}; run svod-engine doctor")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine restore-check: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine restore-check: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine restore-check: cannot read ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        // An uncaught exception would exit the JVM with 1, the code that means "cannot be restored".
        System.err.println("svod-engine restore-check: failed: $e")
        exitProcess(2)
    }
    lines.forEach(out::println)
    exitProcess(code)
}

/**
 * The matcher for `undo-agent`: an agent in [SvodConfig.agents] matches by its `Svod-Agent` trailer and, when it is not
 * bound to a person, by its author email (`email`, else `<agentId>@agents.svod.local`). A bound agent's commits carry
 * the person's email, so only the trailer can tell them apart. An agent not in the config matches by trailer, or by
 * author email when [agent] looks like one.
 */
internal fun undoMatcher(config: SvodConfig, agent: String): AgentUndo.AgentMatcher {
    val entry = config.agents.firstOrNull { it.agentId == agent }
    val emails = when {
        entry != null -> if (entry.user == null) setOf(entry.email ?: "${entry.agentId}@agents.svod.local") else emptySet()
        '@' in agent -> setOf(agent)
        else -> emptySet()
    }
    return AgentUndo.AgentMatcher(agent, emails)
}

/**
 * Author emails that mark an agent's commit. A user-bound agent's own email still marks the commits it made before it
 * was bound, unless a person uses it too.
 */
internal fun agentEmails(config: SvodConfig): Set<String> {
    val userEmails = config.users.mapNotNull { it.email?.trim()?.lowercase() }.toSet()
    return config.agents.flatMap { a ->
        undoMatcher(config, a.agentId).emails + listOfNotNull(a.email?.takeIf { it.trim().lowercase() !in userEmails })
    }.toSet()
}

private fun undoLine(a: UndoAction): String = when (a.kind) {
    UndoKind.RESTORE_CONTENT -> "  restore  ${a.path}"
    UndoKind.TRASH -> "  trash  ${a.path}"
    UndoKind.RESTORE_FROM_TRASH -> "  restore-from-trash  ${a.path}  (from ${a.trashPath})"
}

/**
 * Plans (and with [apply] makes) the undo of everything [agent] changed in the config's default vault, or the one
 * [vaultId] names, since [since], returning the report lines and exit code 0. Preview mode writes nothing. Run with the
 * engine stopped.
 */
internal fun undoAgentReport(
    config: SvodConfig,
    agent: String,
    since: String,
    apply: Boolean,
    vaultId: String? = null,
): Pair<List<String>, Int> {
    val vault = vaultPathFor(config, vaultId)
    // SvodEngine.open would create and git-init a mistyped or unmounted vault path.
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    require(agent.isNotBlank()) { "agent must not be blank" }
    val matcher = undoMatcher(config, agent)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        runBlocking {
            val plan = AgentUndo.plan(engine, matcher, since)
            val lines = ArrayList<String>()
            val counts = "${plan.actions.size} to revert, ${plan.skipped.size} skipped (${plan.commits.size} commits by $agent since $since)"
            if (!apply) {
                lines += "undo-agent: preview, nothing changed: $counts"
            } else {
                when (val out = AgentUndo.apply(engine, plan)) {
                    is UndoOutcome.Applied -> lines += "undo-agent: applied in commit ${out.commit}: $counts"
                    UndoOutcome.NothingToDo -> lines += "undo-agent: applied, nothing to revert: $counts"
                    is UndoOutcome.Stale -> throw IllegalStateException("the vault changed while planning (HEAD ${out.current}); run undo-agent again")
                }
            }
            if (vaultId != null) lines += "  vault: $vaultId"
            plan.actions.forEach { lines += undoLine(it) }
            plan.skipped.forEach { lines += "  skip  ${it.path}  (changed later by ${it.authorName} in ${it.commit})" }
            if (!apply && plan.actions.isNotEmpty()) lines += "  run again with --apply to make these changes in one commit"
            lines to 0
        }
    }
}

/** `svod-engine undo-agent <config.json> <agent> --since <commit|date> [--vault <id>] [--apply]`: engine stopped. */
private fun runUndoAgent(argv: List<String>) {
    val usage = "usage: svod-engine undo-agent <config.json> <agent> --since <commit|date> [--vault <id>] [--apply]"
    val (vaultId, vaultArgv, vaultMissing) = splitVaultFlag(argv)
    if (vaultMissing) {
        System.err.println("svod-engine undo-agent: --vault needs a vault id")
        System.err.println(usage)
        exitProcess(2)
    }
    val apply = "--apply" in vaultArgv
    val rest = vaultArgv.filter { it != "--apply" }
    val flag = rest.indexOf("--since")
    val since = if (flag >= 0) rest.getOrNull(flag + 1)?.takeIf { it.isNotBlank() && !it.startsWith("-") } else null
    val args = if (flag >= 0) rest.filterIndexed { i, _ -> i != flag && i != flag + 1 } else rest
    if (since == null || args.size != 2 || args.any { it.startsWith("-") }) {
        if (flag < 0 || since == null) System.err.println("svod-engine undo-agent: --since needs a commit id or an ISO date")
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        undoAgentReport(config, args[1], since, apply, vaultId = vaultId)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine undo-agent: ${e.message} — stop the engine first (undo-agent runs with the engine stopped)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine undo-agent: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine undo-agent: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine undo-agent: cannot read or write ${e.message}")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("svod-engine undo-agent: failed: $e")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * `svod-engine audit-verify <config.json> [--json]`: read-only check of each vault's agent audit-log hash chain.
 * Does not open the engine or take the vault lock, so it can run while the engine is up.
 */
private fun runAuditVerify(argv: List<String>) {
    val (json, args) = splitJsonFlag(argv)
    if (args.size != 1 || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine audit-verify <config.json> [--json]")
        exitProcess(2)
    }
    val config = try {
        SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine audit-verify: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine audit-verify: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine audit-verify: cannot read ${e.message}")
        exitProcess(2)
    }
    val (lines, code) = auditVerifyReport(config, json)
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * One line per configured vault and the exit code: 1 when any vault's chain is broken, else 2 when a
 * vault's log could not be read (one unreadable log does not hide the other vaults' results), else 0.
 * With [json] the lines are one JSON object with one finding per vault; the exit code is the same.
 */
internal fun auditVerifyReport(config: SvodConfig, json: Boolean = false): Pair<List<String>, Int> {
    var broken = 0
    var unreadable = 0
    val findings = ArrayList<JsonObject>()
    val lines = config.resolvedVaults().map { v ->
        val file = AuditLog.fileFor(Paths.get(v.path))
        // (level, message, fix): the text line is "vault <id>: <message>", the JSON finding carries the same message.
        val (level, message, fix) = try {
            val r = AuditLog.verify(file)
            when (r.status) {
                AuditChainReport.Status.ABSENT -> Triple("ok", "no audit log", null)
                AuditChainReport.Status.OK -> Triple("ok", "ok (${r.chained} chained, ${r.preChain} pre-chain, ${r.segments} archived segments)", null)
                AuditChainReport.Status.BROKEN -> {
                    broken++
                    Triple(
                        "fail", "BROKEN at line ${r.brokenLine}: ${r.reason}",
                        "restore the audit log from a backup and investigate the edit",
                    )
                }
            }
        } catch (e: java.io.IOException) {
            unreadable++
            Triple("fail", "cannot read the audit log: ${e.message}", "make the audit log readable")
        }
        if (json) {
            findings += buildJsonObject {
                put("check", "audit-chain")
                put("vault", v.id)
                put("level", level)
                put("path", file.toString())
                put("message", message)
                put("fix", fix)
            }
        }
        "vault ${v.id}: $message"
    }
    val code = if (broken > 0) 1 else if (unreadable > 0) 2 else 0
    if (!json) return lines to code
    val obj = buildJsonObject {
        put("command", "audit-verify")
        put("exitCode", code)
        putJsonObject("summary") {
            put("vaults", lines.size)
            put("ok", lines.size - broken - unreadable)
            put("broken", broken)
            put("unreadable", unreadable)
        }
        put("findings", JsonArray(findings))
    }
    return listOf(obj.toString()) to code
}

/** `svod-engine audit-rotate <config.json>`: archives each vault's agent audit log (engine stopped). */
private fun runAuditRotate(args: List<String>) {
    if (args.size != 1 || args.any { it.startsWith("-") }) {
        System.err.println("usage: svod-engine audit-rotate <config.json>")
        exitProcess(2)
    }
    val config = try {
        SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine audit-rotate: ${e.message}")
        exitProcess(2)
    } catch (e: IllegalStateException) {
        System.err.println("svod-engine audit-rotate: ${e.message}")
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("svod-engine audit-rotate: cannot read ${e.message}")
        exitProcess(2)
    }
    val (lines, code) = auditRotateReport(config)
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Rotates each vault's agent audit log under the vault lock and returns one line per vault with the exit code:
 * 1 when a vault's log was refused (broken chain or nothing chained), else 2 when a vault is locked by a running
 * engine or its files cannot be read or moved, else 0. One failing vault does not stop the others.
 */
internal fun auditRotateReport(config: SvodConfig, clock: () -> Long = System::currentTimeMillis): Pair<List<String>, Int> {
    var refused = 0
    var failed = 0
    val lines = config.resolvedVaults().map { v ->
        val root = Paths.get(v.path)
        val message = if (!Files.isDirectory(root)) {
            "no vault"
        } else try {
            val r = VaultLock.acquire(root).use { AuditLog.rotate(AuditLog.fileFor(root), clock) }
            when (r.status) {
                AuditRotateResult.Status.ROTATED -> "archived ${r.archivedChained} entries to archive/${r.segment}"
                AuditRotateResult.Status.NOTHING -> "nothing to rotate"
                AuditRotateResult.Status.REFUSED -> { refused++; "refused: ${r.reason}" }
            }
        } catch (_: VaultLockedException) {
            failed++
            "engine is running; stop it first"
        } catch (e: java.io.IOException) {
            failed++
            "cannot rotate the audit log: ${e.message}"
        }
        "vault ${v.id}: $message"
    }
    return lines to (if (refused > 0) 1 else if (failed > 0) 2 else 0)
}

private fun runImport(argv: List<String>) = runFolderImport("import", "<obsidian-dir>", argv) { source, engine, into ->
    ObsidianImport.import(source, engine, into = into)
}

private fun runImportBasicMemory(argv: List<String>) =
    runFolderImport("import-basic-memory", "<basic-memory-dir>", argv) { source, engine, into ->
        BasicMemoryImport.import(source, engine, into = into)
    }

private fun runImportNotion(argv: List<String>) = runFolderImport(
    "import-notion",
    "<notion-export-dir>",
    argv,
    skipLabel = "symlink, unreadable or database CSV",
) { source, engine, into -> NotionImport.import(source, engine, into = into.ifEmpty { "notion" }) }

private fun runFolderImport(
    command: String,
    dirName: String,
    argv: List<String>,
    skipLabel: String = "symlink or unreadable",
    run: suspend (Path, BatchWriter, String) -> ObsidianImport.Result,
) {
    val dryRun = "--dry-run" in argv
    val args = parseFolderImportArgs(argv.filter { it != "--dry-run" })
    if (args == null) {
        System.err.println("usage: svod-engine $command <config.json> $dirName [into] [--dry-run]")
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importFolderReport(config, Paths.get(args[1]), args.getOrNull(2) ?: "", dryRun, skipLabel, run)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine $command: ${e.message} — stop the engine first")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine $command: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Imports the Claude Code memory folder [source] into the config's default vault under [into] (default `claude-memory`)
 * and returns the report lines and exit code 0. With [review] the notes are `status: provisional`. Engine stopped,
 * unless [dryRun], which only reports.
 */
internal fun importClaudeMemoryReport(config: SvodConfig, source: Path, into: String, review: Boolean, dryRun: Boolean = false): Pair<List<String>, Int> {
    require(Files.isDirectory(source)) { "source is not a directory: $source" }
    if (dryRun) {
        val preview = ImportPreview(config.vault(), config.secretScanning)
        val r = runBlocking {
            ClaudeMemoryImport.import(source, preview, into = into.ifEmpty { "claude-memory" }, review = review)
        }
        return dryRunReport(r, preview, config.vault(), review, skipLabel = "symlink or unreadable") to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(config.vault(), scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking {
            ClaudeMemoryImport.import(source, engine, into = into.ifEmpty { "claude-memory" }, review = review)
        }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (present-but-differs / blocked): ${r.skipped.joinToString(", ")}"
        // Only Markdown notes reach the review queue; other files are copied as they are.
        val queued = r.imported.count { it.endsWith(".md") }
        if (review && queued > 0) {
            lines += "  $queued memories await review: GET /api/v1/memory/review or the app's review queue"
        }
        lines to 0
    }
}

/**
 * `--review` flag and the 2 to 3 positional arguments of `import-claude-memory`, or null for a usage error.
 * Claude Code names a project's folder after its path (`/home/me/app` becomes `-home-me-app`), so a relative
 * memory dir may start with a dash: with a path separator in it, it is a path and not an option.
 */
internal fun parseClaudeMemoryArgs(argv: List<String>): Pair<Boolean, List<String>>? {
    val args = argv.filter { it != "--review" }
    fun isOption(i: Int, arg: String) = arg.startsWith("-") && !(i == 1 && arg.any { it == '/' || it == '\\' })
    if (args.size !in 2..3 || args.withIndex().any { (i, arg) -> isOption(i, arg) }) return null
    return ("--review" in argv) to args
}

/**
 * The 2 to 3 positional arguments of `import`, `import-basic-memory` and `import-notion` (after `--dry-run` is taken
 * out), or null for a usage error. Same dash rule as [parseClaudeMemoryArgs]; there is no `--review` here.
 */
internal fun parseFolderImportArgs(argv: List<String>): List<String>? =
    if ("--review" in argv) null else parseClaudeMemoryArgs(argv)?.second

/** `svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review] [--dry-run]`: engine stopped unless a dry run. */
private fun runImportClaudeMemory(argv: List<String>) {
    val dryRun = "--dry-run" in argv
    val parsed = parseClaudeMemoryArgs(argv.filter { it != "--dry-run" })
    if (parsed == null) {
        System.err.println("usage: svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review] [--dry-run]")
        exitProcess(2)
    }
    val (review, args) = parsed
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importClaudeMemoryReport(config, Paths.get(args[1]), args.getOrNull(2) ?: "", review, dryRun)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine import-claude-memory: ${e.message} — stop the engine first")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine import-claude-memory: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Imports the Mem0 export file [export] into the config's default vault under [into] (default `mem0`) and returns the
 * report lines and exit code 0. With [review] the notes are `type: fact`, `status: provisional` (the review queue).
 * Run with the engine stopped, unless [dryRun], which only reports.
 */
internal fun importMem0Report(config: SvodConfig, export: Path, into: String, review: Boolean, dryRun: Boolean = false): Pair<List<String>, Int> {
    val vault = config.vault()
    // SvodEngine.open would create and git-init a mistyped or unmounted vault path.
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    require(Files.isRegularFile(export)) { "export is not a file: $export" }
    if (dryRun) {
        val preview = ImportPreview(vault, config.secretScanning)
        val r = runBlocking { Mem0Import.import(export, preview, into = into.ifEmpty { "mem0" }, review = review) }
        return dryRunReport(r, preview, vault, review) to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking { Mem0Import.import(export, engine, into = into.ifEmpty { "mem0" }, review = review) }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (present-but-differs / blocked): ${r.skipped.joinToString(", ")}"
        if (review && r.imported.isNotEmpty()) {
            lines += "  ${r.imported.size} memories await review: GET /api/v1/memory/review or the app's review queue"
        }
        lines to 0
    }
}

/** `svod-engine import-mem0 <config.json> <export.json> [into] [--review] [--dry-run]`: engine stopped unless a dry run. */
private fun runImportMem0(argv: List<String>) {
    val usage = "usage: svod-engine import-mem0 <config.json> <export.json> [into] [--review] [--dry-run]"
    val dryRun = "--dry-run" in argv
    val review = "--review" in argv
    val args = argv.filter { it != "--review" && it != "--dry-run" }
    if (args.size !in 2..3 || args.any { it.startsWith("-") }) {
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importMem0Report(config, Paths.get(args[1]), args.getOrNull(2) ?: "", review, dryRun)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine import-mem0: ${e.message} — stop the engine first (or use POST /api/v1/import while it runs)")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine import-mem0: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Imports the saved-memory file [export] from ChatGPT or Claude.ai into the config's default vault under [into]
 * (default `chatgpt-memory` or `claude-ai-memory`) and returns the report lines and exit code 0. With [review] the
 * notes are `type: fact`, `status: provisional`. Run with the engine stopped, unless [dryRun], which only reports.
 */
internal fun importChatMemoryReport(
    config: SvodConfig,
    export: Path,
    source: ChatMemoryImport.Source,
    into: String,
    review: Boolean,
    dryRun: Boolean = false,
): Pair<List<String>, Int> {
    val vault = config.vault()
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    require(Files.isRegularFile(export)) { "export is not a file: $export" }
    if (dryRun) {
        val preview = ImportPreview(vault, config.secretScanning)
        val r = runBlocking {
            ChatMemoryImport.import(export, preview, source, into = into.ifEmpty { source.defaultInto }, review = review)
        }
        return dryRunReport(r, preview, vault, review) to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking {
            ChatMemoryImport.import(export, engine, source, into = into.ifEmpty { source.defaultInto }, review = review)
        }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (duplicate / present-but-differs / blocked): ${r.skipped.joinToString(", ")}"
        if (review && r.imported.isNotEmpty()) {
            lines += "  ${r.imported.size} memories await review: GET /api/v1/memory/review or the app's review queue"
        }
        lines to 0
    }
}

/** `svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review] [--dry-run]`: engine stopped unless a dry run. */
private fun runImportChatMemory(argv: List<String>) {
    val usage = "usage: svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review] [--dry-run]"
    val dryRun = "--dry-run" in argv
    val review = "--review" in argv
    val rest = argv.filter { it != "--review" && it != "--dry-run" }
    val fromAt = rest.indexOf("--from")
    val source = rest.getOrNull(fromAt + 1)?.takeIf { fromAt >= 0 }?.let(ChatMemoryImport.Source::parse)
    val args = if (fromAt >= 0) rest.filterIndexed { i, _ -> i != fromAt && i != fromAt + 1 } else rest
    if (source == null || args.size !in 2..3 || args.any { it.startsWith("-") }) {
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importChatMemoryReport(config, Paths.get(args[1]), source, args.getOrNull(2) ?: "", review, dryRun)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine import-chat-memory: ${e.message} — stop the engine first")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine import-chat-memory: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Imports the JSON Lines file [export] into the config's default vault under [into] (default `jsonl`) and returns the
 * report lines and exit code 0. With [review] the notes are `type`d and `status: provisional`. Engine stopped, unless
 * [dryRun], which only reports.
 */
internal fun importJsonlReport(config: SvodConfig, export: Path, into: String, review: Boolean, dryRun: Boolean = false): Pair<List<String>, Int> {
    val vault = config.vault()
    require(Files.isDirectory(vault)) { "vault not found: $vault" }
    require(Files.exists(vault.resolve(".git"))) { "not a vault (no .git): $vault" }
    require(Files.isRegularFile(export)) { "export is not a file: $export" }
    if (dryRun) {
        val preview = ImportPreview(vault, config.secretScanning)
        val r = runBlocking { JsonlImport.import(export, preview, into = into.ifEmpty { "jsonl" }, review = review) }
        return dryRunReport(r, preview, vault, review) to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(vault, scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking { JsonlImport.import(export, engine, into = into.ifEmpty { "jsonl" }, review = review) }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (bad line / present-but-differs / blocked): ${r.skipped.joinToString(", ")}"
        if (review && r.imported.isNotEmpty()) {
            lines += "  ${r.imported.size} memories await review: GET /api/v1/memory/review or the app's review queue"
        }
        lines to 0
    }
}

/** `svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review] [--dry-run]`: engine stopped unless a dry run. */
private fun runImportJsonl(argv: List<String>) {
    val usage = "usage: svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review] [--dry-run]"
    val dryRun = "--dry-run" in argv
    val review = "--review" in argv
    val args = argv.filter { it != "--review" && it != "--dry-run" }
    if (args.size !in 2..3 || args.any { it.startsWith("-") }) {
        System.err.println(usage)
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importJsonlReport(config, Paths.get(args[1]), args.getOrNull(2) ?: "", review, dryRun)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine import-jsonl: ${e.message} — stop the engine first")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine import-jsonl: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * Imports the rule files of [source] (a project folder or one file) into the config's default vault under [into]
 * (default `rules`) and returns the report lines and exit code 0. Every note is `status: provisional`. Engine
 * stopped, unless [dryRun], which only reports.
 */
internal fun importRulesReport(config: SvodConfig, source: Path, into: String, dryRun: Boolean = false): Pair<List<String>, Int> {
    // SvodEngine.open creates a missing vault, so a bad source is refused before it.
    RulesImport.discover(source)
    if (dryRun) {
        val preview = ImportPreview(config.vault(), config.secretScanning)
        val r = runBlocking { RulesImport.import(source, preview, into = into.ifEmpty { "rules" }) }
        return dryRunReport(r, preview, config.vault(), review = true) to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(config.vault(), scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking { RulesImport.import(source, engine, into = into.ifEmpty { "rules" }) }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (present-but-differs / blocked / reason given): ${r.skipped.joinToString(", ")}"
        if (r.imported.isNotEmpty()) {
            lines += "  ${r.imported.size} memories await review: GET /api/v1/memory/review or the app's review queue"
        }
        lines.map(::onOneLine) to 0
    }
}

/** `svod-engine import-rules <config.json> <project-dir|rules-file> [into] [--dry-run]`: engine stopped unless a dry run. */
private fun runImportRules(argv: List<String>) {
    val dryRun = "--dry-run" in argv
    val args = parseFolderImportArgs(argv.filter { it != "--dry-run" })
    if (args == null) {
        System.err.println("usage: svod-engine import-rules <config.json> <project-dir|rules-file> [into] [--dry-run]")
        exitProcess(2)
    }
    val (lines, code) = try {
        val config = SvodConfig.loadOrThrowValidated(Paths.get(args[0]))
        importRulesReport(config, Paths.get(args[1]), args.getOrNull(2) ?: "", dryRun)
    } catch (e: VaultLockedException) {
        System.err.println("svod-engine import-rules: ${e.message} — stop the engine first")
        exitProcess(2)
    } catch (e: IllegalArgumentException) {
        System.err.println("svod-engine import-rules: ${e.message}")
        exitProcess(2)
    }
    lines.forEach(::println)
    exitProcess(code)
}

/**
 * The folder imports (`import`, `import-basic-memory`, `import-notion`): [run] imports [source] under [into] into the
 * config's default vault, and the report lines and exit code 0 are returned. With [dryRun] it runs against
 * [ImportPreview]; [skipLabel] names what the walk itself can skip. The real import needs the engine stopped.
 */
internal fun importFolderReport(
    config: SvodConfig,
    source: Path,
    into: String,
    dryRun: Boolean,
    skipLabel: String = "symlink or unreadable",
    run: suspend (Path, BatchWriter, String) -> ObsidianImport.Result,
): Pair<List<String>, Int> {
    // Same guard as POST /api/v1/import: a mistyped path must fail loudly, not report "1 skipped".
    require(Files.isDirectory(source)) { "source is not a directory: $source" }
    if (dryRun) {
        val preview = ImportPreview(config.vault(), config.secretScanning)
        val r = runBlocking { run(source, preview, into) }
        return dryRunReport(r, preview, config.vault(), review = false, skipLabel = skipLabel) to 0
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    return SvodEngine.open(config.vault(), scope, SecretScanner(config.secretScanning)).use { engine ->
        val r = runBlocking { run(source, engine, into) }
        val lines = ArrayList<String>()
        lines += "import: ${r.imported.size} imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped"
        if (r.skipped.isNotEmpty()) lines += "  skipped (present-but-differs / blocked): ${r.skipped.joinToString(", ")}"
        lines to 0
    }
}

/** How many would-import paths a dry run lists. */
private const val DRY_RUN_LIST = 20

/**
 * The report of a dry run. Skips that [preview] does not explain come from the importer itself: entry and line skips
 * carry their reason, and the folder walk's paths get [skipLabel].
 */
private fun dryRunReport(
    r: ObsidianImport.Result,
    preview: ImportPreview,
    vault: Path,
    review: Boolean,
    skipLabel: String? = null,
): List<String> = buildList {
    fun hits(found: Map<String, List<SecretScanner.Finding>>) = found.map { (path, list) ->
        "    $path: ${list.joinToString(", ") { "${it.rule} (line ${it.line})" }}"
    }
    val lineNote = "line numbers refer to the note as it would be written"
    add("dry run: ${r.imported.size} would be imported, ${r.unchanged.size} unchanged, ${r.skipped.size} skipped (nothing was written)")
    if (!Files.exists(vault)) {
        add("  the vault folder $vault does not exist; the import would create it")
    } else if (!Files.exists(vault.resolve(".git"))) {
        add("  the folder $vault is not a vault yet (no .git); the import would make it one and commit the files already in it")
    }
    if (r.imported.isNotEmpty()) {
        add("  would import:")
        r.imported.take(DRY_RUN_LIST).forEach { add("    $it") }
        if (r.imported.size > DRY_RUN_LIST) add("    and ${r.imported.size - DRY_RUN_LIST} more")
    }
    if (preview.blocked.isNotEmpty()) {
        add("  blocked by secret scanning ($lineNote):")
        addAll(hits(preview.blocked))
    }
    if (preview.differs.isNotEmpty()) {
        add("  already in the vault with different content:")
        preview.differs.forEach { add("    $it") }
    }
    val other = r.skipped.filter { it !in preview.blocked && it !in preview.differs }
    if (other.isNotEmpty()) {
        add("  not importable:")
        other.forEach { add(if (skipLabel == null) "    $it" else "    $it ($skipLabel)") }
    }
    if (preview.secretWarnings.isNotEmpty()) {
        add("  warning: secret scanning is off, so these notes would be imported with what looks like a secret ($lineNote):")
        addAll(hits(preview.secretWarnings))
    }
    // Only Markdown notes reach the review queue.
    val queued = r.imported.count { it.endsWith(".md") }
    if (review && queued > 0) add("  $queued memories would await review")
}.map(::onOneLine)
