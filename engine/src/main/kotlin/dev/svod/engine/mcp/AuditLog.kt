package dev.svod.engine.mcp

import dev.svod.engine.index.sha256Hex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/** One recorded action. Mutations are always audited; reads may be audited too. */
@Serializable
data class AuditEntry(
    val ts: Long,
    val agentId: String,
    val tool: String,
    val outcome: String,
    val path: String? = null,
    val target: String? = null,
    val revision: String? = null,
    val detail: String? = null,
    /** Note paths a `recalled` entry delivered. Omitted when null, so older lines keep their bytes and hashes. */
    val paths: List<String>? = null,
    /** The previous chained entry's [hash], or [AuditLog.GENESIS] for the first one. Null on pre-chain lines. */
    val prevHash: String? = null,
    /** Lowercase hex SHA-256 of this entry with [prevHash] set and [hash] left out ([AuditLog.hashOf]). */
    val hash: String? = null,
)

/**
 * Append-only audit trail of agent actions, one JSON object per line under
 * `.svod/audit/audit.log`. Appends are serialized per file and flushed so the trail is durable and
 * ordered. Each new entry carries [AuditEntry.prevHash] (the previous entry's hash, or [GENESIS])
 * and [AuditEntry.hash] (SHA-256 of the entry without `hash`), so the lines form a hash chain:
 * [verify] finds the first edited, removed or reordered line, or a line inserted after the chain
 * starts. Lines written before the chain existed have no hash and count as pre-chain. The chain has
 * no anchor outside the file, so a full rewrite, lines cut off the end and hash-less lines added
 * before the first chained line are not detected. [rotate] moves the log unchanged into `archive/` and starts
 * a new one whose first entry is a chained rotation anchor carrying the archived file's last hash; [verify]
 * follows the anchors back through every archived file.
 */
class AuditLog(private val file: Path, private val clock: () -> Long = System::currentTimeMillis) {

    // One lock per file: SvodNode and AppApiServer each build their own AuditLog for the same file.
    private val lock: Any = locks.computeIfAbsent(file.toAbsolutePath().normalize()) { Any() }

    init {
        Files.createDirectories(file.parent)
    }

    fun record(
        agentId: String,
        tool: String,
        outcome: String,
        path: String? = null,
        target: String? = null,
        revision: String? = null,
        detail: String? = null,
        paths: List<String>? = null,
    ) {
        synchronized(lock) {
            // Chain from the last decodable entry, skipping undecodable (torn) lines, so removing a torn line
            // restores a valid chain. A missing file or a pre-chain last entry starts the chain at GENESIS.
            val tail = readTail(file)
            val prev = tail.last?.hash ?: GENESIS
            val unhashed = AuditEntry(clock(), agentId, tool, outcome, path, target, revision, detail, paths, prevHash = prev)
            val entry = unhashed.copy(hash = hashOf(unhashed))
            // A torn last line (crash mid-write) has no newline: end it first so the new entry is not glued onto it.
            val line = (if (tail.endsWithNewline) "" else "\n") + json.encodeToString(AuditEntry.serializer(), entry) + "\n"
            // Agent ids and note paths: owner-only, like the App API audit (creates 0600, restricts an older 0644 file).
            dev.svod.engine.security.SecretFiles.append(file, line)
        }
    }

    /** Read the trail back (for inspection / tests). */
    fun entries(): List<AuditEntry> {
        if (!Files.isRegularFile(file)) return emptyList()
        return Files.readAllLines(file).filter { it.isNotBlank() }.map { json.decodeFromString(AuditEntry.serializer(), it) }
    }

    companion object {
        private val lenient = Json { ignoreUnknownKeys = true }
        /** The writer's format; encodeDefaults=false keeps older lines and the field order unchanged. */
        private val json = Json { encodeDefaults = false }
        private val locks = ConcurrentHashMap<Path, Any>()
        private const val TAIL_CHUNK = 8192

        /** [AuditEntry.outcome] of a `context_pack` delivery, and the most paths one such line holds. */
        const val RECALLED = "recalled"
        const val RECALL_PATHS_PER_LINE = 100
        private const val RECALL_TOOL = "context_pack"

        /** [AuditEntry.prevHash] of the first chained entry. */
        val GENESIS: String = "0".repeat(64)

        /** Lowercase hex SHA-256 of the UTF-8 JSON of [e] without its hash (fields in declaration order). */
        fun hashOf(e: AuditEntry): String = sha256Hex(json.encodeToString(AuditEntry.serializer(), e.copy(hash = null)))

        /** The vault's agent audit trail file. */
        fun fileFor(vaultRoot: Path): Path = vaultRoot.resolve(".svod").resolve("audit").resolve("audit.log")

        /** The last decodable entry of a file (null when none) and whether the file is empty or ends with '\n'. */
        private class Tail(val last: AuditEntry?, val endsWithNewline: Boolean)

        /**
         * Reads [file] backwards from the end in chunks, line by line, and returns the last non-blank line that
         * decodes as an [AuditEntry]; undecodable (torn, garbage, not UTF-8) lines are skipped.
         */
        private fun readTail(file: Path): Tail {
            if (!Files.isRegularFile(file)) return Tail(null, true)
            FileChannel.open(file, StandardOpenOption.READ).use { ch ->
                var pos = ch.size()
                var buf = ByteArray(0)   // file bytes [pos, pos + end) not yet split into lines
                var end = 0
                var endsWithNewline = true
                while (true) {
                    var nl = end - 1
                    while (nl >= 0 && buf[nl] != '\n'.code.toByte()) nl--
                    if (nl < 0 && pos > 0L) {
                        val n = minOf(TAIL_CHUNK.toLong(), pos).toInt()
                        pos -= n
                        val chunk = ByteBuffer.allocate(n)
                        while (chunk.hasRemaining()) {
                            if (ch.read(chunk, pos + chunk.position()) < 0) break
                        }
                        if (buf.isEmpty() && chunk.position() > 0) endsWithNewline = chunk.array()[chunk.position() - 1] == '\n'.code.toByte()
                        buf = chunk.array().copyOf(chunk.position()) + buf.copyOf(end)
                        end = buf.size
                        continue
                    }
                    val line = decodeStrict(buf.copyOfRange(nl + 1, end))
                    if (line != null && line.isNotBlank()) {
                        val e = runCatching { lenient.decodeFromString(AuditEntry.serializer(), line) }.getOrNull()
                        if (e != null) return Tail(e, endsWithNewline)
                    }
                    if (nl < 0) return Tail(null, endsWithNewline)
                    end = nl
                }
            }
        }

        private fun decodeStrict(raw: ByteArray): String? = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString()
        }.getOrNull()

        /**
         * Raw lines split on '\n', each decoded on its own with a strict UTF-8 decoder (null when not valid
         * UTF-8), so a torn multi-byte character spoils only its own line, never the whole read.
         */
        private fun splitLines(bytes: ByteArray): List<String?> {
            val lines = ArrayList<String?>()
            var start = 0
            for (k in bytes.indices) if (bytes[k] == '\n'.code.toByte()) { lines += decodeStrict(bytes.copyOfRange(start, k)); start = k + 1 }
            if (start < bytes.size) lines += decodeStrict(bytes.copyOfRange(start, bytes.size))
            return lines
        }

        /**
         * Read-only check of [file]'s hash chain; never creates or writes anything. Leading lines without
         * a hash are pre-chain (so hash-less lines added before the first chained line are not detected).
         * From the first chained line on, every non-blank line must decode, be byte-for-byte its canonical
         * encoding (no extra keys, reordered keys or changed whitespace), carry a hash equal to [hashOf] and a
         * prevHash equal to the previous line's hash ([GENESIS] for the first). Stops at the first failure
         * with its 1-based line number. Blank lines are skipped. A failing last line with no newline is
         * reported as incomplete: it may still be being written, or was torn by a crash.
         */
        fun verify(file: Path): AuditChainReport {
            val archiveDir = archiveDirFor(file)
            val archived = segmentsIn(archiveDir)
            if (!Files.isRegularFile(file)) {
                if (archived.isNotEmpty()) {
                    return AuditChainReport(AuditChainReport.Status.BROKEN, 0, 0, 1L, "archived segment not linked from the live log (live log missing)")
                }
                return AuditChainReport(AuditChainReport.Status.ABSENT, 0, 0, null, null)
            }
            val visited = HashSet<String>()
            val r = walk(file, archiveDir, visited)
            if (r.status != AuditChainReport.Status.OK) return r
            val stray = archived.map { it.fileName.toString() }.filter { it !in visited }.minOrNull()
            if (stray != null) {
                return r.copy(status = AuditChainReport.Status.BROKEN, brokenLine = 1L, headHash = null, lastHash = null, reason = "archived segment archive/$stray not linked from the live log")
            }
            return r
        }

        /** The archived segment files [rotate] left in [archiveDir]. */
        private fun segmentsIn(archiveDir: Path): List<Path> {
            if (!Files.isDirectory(archiveDir)) return emptyList()
            return try {
                Files.list(archiveDir).use { s -> s.filter { SEGMENT_NAME.matches(it.fileName.toString()) }.toList() }
            } catch (e: java.io.UncheckedIOException) {
                throw e.cause ?: e   // callers handle IOException as "cannot read"
            }
        }

        /**
         * Which agents `context_pack` delivered [path] (exact match) to, from the live log [file] and its archived
         * segments, newest last delivery first. Read-only. Does not check the hash chain (see [verify]).
         */
        fun recalls(file: Path, path: String): AuditRecalls {
            var recordedSince: Long? = null
            val byAgent = LinkedHashMap<String, AgentRecall>()
            val skipped = forEachRecall(file) { e ->
                recordedSince = minOf(e.ts, recordedSince ?: e.ts)
                if (e.paths?.contains(path) != true) return@forEachRecall
                val a = byAgent[e.agentId]
                byAgent[e.agentId] = if (a == null) AgentRecall(e.agentId, e.ts, e.ts, 1)
                else AgentRecall(e.agentId, minOf(a.firstTs, e.ts), maxOf(a.lastTs, e.ts), a.count + 1)
            }
            return AuditRecalls(byAgent.values.sortedByDescending { it.lastTs }, recordedSince, skipped)
        }

        /**
         * The paths `context_pack` delivered at or after [sinceMs], from the live log [file] and its archived
         * segments. Read-only. Does not check the hash chain (see [verify]).
         */
        fun deliveries(file: Path, sinceMs: Long): AuditDeliveries {
            var recordedSince: Long? = null
            val paths = HashSet<String>()
            val skipped = forEachRecall(file) { e ->
                recordedSince = minOf(e.ts, recordedSince ?: e.ts)
                if (e.ts >= sinceMs) paths += e.paths.orEmpty()
            }
            return AuditDeliveries(paths, recordedSince, skipped)
        }

        /** Calls [action] on every `context_pack` delivery, archived segments first; returns the undecodable lines. */
        private fun forEachRecall(file: Path, action: (AuditEntry) -> Unit): Int {
            var skipped = 0
            // plusElement: a Path is itself an Iterable<Path>, so `+ file` would add its name parts.
            for (f in segmentsIn(archiveDirFor(file)).plusElement(file)) {
                if (!Files.isRegularFile(f)) continue
                for (line in splitLines(Files.readAllBytes(f))) {
                    if (line != null && line.isBlank()) continue
                    val e = line?.let { runCatching { lenient.decodeFromString(AuditEntry.serializer(), it) }.getOrNull() }
                    if (e == null) { skipped++; continue }
                    if (e.tool == RECALL_TOOL && e.outcome == RECALLED) action(e)
                }
            }
            return skipped
        }

        /** Verifies one file of the chain; [visited] collects the archived segment names reached through anchors. */
        private fun walk(file: Path, archiveDir: Path, visited: MutableSet<String>): AuditChainReport {
            val bytes = Files.readAllBytes(file)
            val lines = splitLines(bytes)
            val lastUnterminated = bytes.isNotEmpty() && bytes.last() != '\n'.code.toByte()
            var chained = 0
            var preChain = 0
            var prev: String? = null
            var segments = 0
            lines.forEachIndexed { i, line ->
                fun broken(reason: String): AuditChainReport {
                    val r = if (lastUnterminated && i == lines.lastIndex) {
                        "incomplete last line (still being written or torn by a crash; run again): $reason"
                    } else reason
                    return AuditChainReport(AuditChainReport.Status.BROKEN, chained, preChain, i + 1L, r)
                }
                if (line != null && line.isBlank()) return@forEachIndexed
                val e = line?.let { runCatching { lenient.decodeFromString(AuditEntry.serializer(), it) }.getOrNull() }
                    ?: return broken("undecodable line")
                if (e.hash == null) {
                    if (prev != null) return broken("unchained line after the chain started (inserted)")
                    preChain++
                    return@forEachIndexed
                }
                if (line != json.encodeToString(AuditEntry.serializer(), e)) {
                    return broken("line not in canonical form (line edited)")
                }
                if (e.hash != hashOf(e)) return broken("hash mismatch (line edited)")
                if (e.prevHash != (prev ?: GENESIS)) {
                    if (prev != null || e.prevHash == null) {
                        return broken("prevHash mismatch (a line before it was removed, reordered or inserted)")
                    }
                    // The first chained line may be a rotation anchor pointing at an archived segment.
                    if (e.tool != ROTATE_TOOL || e.agentId != ROTATE_AGENT) {
                        return broken("prevHash mismatch (a line before it was removed, reordered or inserted)")
                    }
                    val name = e.target?.takeIf { it.startsWith("archive/") }?.removePrefix("archive/")
                    if (name == null || !SEGMENT_NAME.matches(name)) return broken("rotation anchor names no valid archived segment")
                    val seg = archiveDir.resolve(name)
                    if (!Files.isRegularFile(seg)) return broken("archived segment archive/$name missing")
                    if (!visited.add(name)) return broken("archived segment archive/$name linked twice")
                    val sub = walk(seg, archiveDir, visited)
                    if (sub.status != AuditChainReport.Status.OK) {
                        return broken("archive/$name line ${sub.brokenLine}: ${sub.reason}")
                    }
                    if (sub.lastHash != e.prevHash) return broken("archive/$name last hash does not match the rotation anchor")
                    chained += sub.chained
                    preChain += sub.preChain
                    segments += sub.segments + 1
                }
                prev = e.hash
                chained++
            }
            return AuditChainReport(AuditChainReport.Status.OK, chained, preChain, null, null, headHash = prev, segments = segments)
        }

        /** Where [rotate] moves the log: `archive` next to the audit file. */
        fun archiveDirFor(file: Path): Path = file.parent.resolve("archive")

        /** Entry fields of the anchor that starts a new log after [rotate]. */
        const val ROTATE_AGENT = "svod-audit-rotate"
        const val ROTATE_TOOL = "audit-rotate"
        private val SEGMENT_NAME = Regex("""^audit-[0-9]{8}T[0-9]{9}Z(-[0-9]+)?\.log$""")
        private val SEGMENT_STAMP = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(java.time.ZoneOffset.UTC)

        /**
         * Archives [file] unchanged as `archive/audit-<UTC timestamp>.log` next to it and starts a new log whose first
         * entry is a chained anchor carrying the archived file's last hash. Refuses (moves nothing) when the chain is
         * broken or has no chained entry. Nothing is deleted or rewritten. Run with the engine stopped.
         */
        fun rotate(file: Path, clock: () -> Long = System::currentTimeMillis): AuditRotateResult {
            synchronized(locks.computeIfAbsent(file.toAbsolutePath().normalize()) { Any() }) {
                val rep = verify(file)
                when (rep.status) {
                    AuditChainReport.Status.ABSENT -> return AuditRotateResult(AuditRotateResult.Status.NOTHING, null, 0, null)
                    AuditChainReport.Status.BROKEN -> return AuditRotateResult(
                        AuditRotateResult.Status.REFUSED, null, 0, "chain is BROKEN at line ${rep.brokenLine}: ${rep.reason}",
                    )
                    AuditChainReport.Status.OK -> {}
                }
                val last = rep.lastHash
                    ?: return AuditRotateResult(AuditRotateResult.Status.REFUSED, null, 0, "no chained entry to anchor to")
                val archived = Files.readAllLines(file).count { l ->
                    l.isNotBlank() && runCatching { lenient.decodeFromString(AuditEntry.serializer(), l) }.getOrNull()?.hash != null
                }
                val ts = clock()
                val dir = archiveDirFor(file)
                Files.createDirectories(dir)
                val stamp = SEGMENT_STAMP.format(java.time.Instant.ofEpochMilli(ts))
                var name = "audit-$stamp.log"
                var n = 2
                while (Files.exists(dir.resolve(name))) name = "audit-$stamp-${n++}.log"
                val target = dir.resolve(name)
                val unhashed = AuditEntry(
                    ts, ROTATE_AGENT, ROTATE_TOOL, "ok", target = "archive/$name",
                    detail = "$archived chained entries archived", prevHash = last,
                )
                val anchor = unhashed.copy(hash = hashOf(unhashed))
                // Write the new log beside the live one first, then swap with two renames, so a failure never
                // leaves the vault without a live log (which would break the chain for good).
                val fresh = file.resolveSibling(file.fileName.toString() + ".rotate-tmp")
                dev.svod.engine.security.SecretFiles.write(fresh, json.encodeToString(AuditEntry.serializer(), anchor) + "\n")
                try {
                    Files.move(file, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } catch (e: java.io.IOException) {
                    Files.deleteIfExists(fresh)
                    throw e
                }
                try {
                    Files.move(fresh, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } catch (e: java.io.IOException) {
                    runCatching { Files.move(target, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
                    throw e
                }
                return AuditRotateResult(AuditRotateResult.Status.ROTATED, name, archived, null)
            }
        }

        /**
         * Read-only query over [file], newest first. Never creates, writes or truncates the file (so it does
         * not construct an [AuditLog], whose init creates directories). Each line's [AuditRecord.seq] is its
         * 1-based line number, a stable cursor: [before] drops entries with seq >= before. A line that does
         * not decode (garbage, a half-written last line) is skipped and counted in [AuditPage.skipped].
         * [outcomes] null or empty means any outcome; [sinceMs] keeps entries with ts >= sinceMs.
         */
        fun query(
            file: Path,
            agent: String? = null,
            outcomes: Set<String>? = null,
            sinceMs: Long? = null,
            before: Long? = null,
            limit: Int = 100,
        ): AuditPage {
            if (!Files.isRegularFile(file)) return AuditPage(emptyList(), 0, 0, null)
            var skipped = 0
            val matches = ArrayList<AuditRecord>()
            // A torn multi-byte character spoils only its own line (skipped), never the whole read.
            splitLines(Files.readAllBytes(file)).forEachIndexed { i, line ->
                if (line == null) { skipped++; return@forEachIndexed }
                if (line.isBlank()) return@forEachIndexed
                val e = runCatching { lenient.decodeFromString(AuditEntry.serializer(), line) }.getOrNull()
                if (e == null) { skipped++; return@forEachIndexed }
                if (agent != null && e.agentId != agent) return@forEachIndexed
                if (!outcomes.isNullOrEmpty() && e.outcome !in outcomes) return@forEachIndexed
                if (sinceMs != null && e.ts < sinceMs) return@forEachIndexed
                matches += AuditRecord(i + 1L, e.ts, e.agentId, e.tool, e.outcome, e.path, e.target, e.revision, e.detail, e.paths)
            }
            matches.reverse()   // lines are in append order, so reversed is seq descending
            val eligible = if (before == null) matches else matches.filter { it.seq < before }
            val page = eligible.take(limit.coerceAtLeast(0))
            val next = if (eligible.size > page.size && page.isNotEmpty()) page.last().seq else null
            return AuditPage(page, matches.size, skipped, next)
        }
    }
}

/** An [AuditEntry] with its 1-based line number in the trail. */
@Serializable
data class AuditRecord(
    val seq: Long,
    val ts: Long,
    val agentId: String,
    val tool: String,
    val outcome: String,
    val path: String? = null,
    val target: String? = null,
    val revision: String? = null,
    val detail: String? = null,
    val paths: List<String>? = null,
)

/** One agent's deliveries of a note: first and last time (epoch ms) and how many `context_pack` lines named it. */
data class AgentRecall(val agentId: String, val firstTs: Long, val lastTs: Long, val count: Int)

/**
 * Result of [AuditLog.recalls]. [recordedSince] is the earliest recorded delivery of any note (null when none),
 * [skipped] counts undecodable lines.
 */
data class AuditRecalls(val agents: List<AgentRecall>, val recordedSince: Long?, val skipped: Int)

/**
 * Result of [AuditLog.deliveries]. [recordedSince] is the earliest recorded delivery of any age (null when none),
 * [skipped] counts undecodable lines.
 */
data class AuditDeliveries(val paths: Set<String>, val recordedSince: Long?, val skipped: Int)

/**
 * One page of [AuditLog.query]. [total] counts all matches of the filters (before paging); [skipped]
 * counts undecodable lines; [nextBefore] is the cursor for the next (older) page, null when none remain.
 */
data class AuditPage(val entries: List<AuditRecord>, val total: Int, val skipped: Int, val nextBefore: Long?)

/**
 * Result of [AuditLog.verify]: [chained] and [preChain] count the lines checked before any break;
 * [brokenLine] (1-based) and [reason] are set only when [status] is BROKEN. [headHash] is the hash of the
 * last chained line; set only when [status] is OK and at least one line is chained, else null. [lastHash]
 * is the same value; [segments] counts the archived files followed through rotation anchors, and
 * [chained] and [preChain] include those files.
 */
data class AuditChainReport(
    val status: Status,
    val chained: Int,
    val preChain: Int,
    val brokenLine: Long?,
    val reason: String?,
    val headHash: String? = null,
    val lastHash: String? = headHash,
    val segments: Int = 0,
) {
    enum class Status { ABSENT, OK, BROKEN }
}

/** Result of [AuditLog.rotate]: [segment] is the archived file's name, [reason] is set when REFUSED. */
data class AuditRotateResult(val status: Status, val segment: String?, val archivedChained: Int, val reason: String?) {
    enum class Status { ROTATED, NOTHING, REFUSED }
}
