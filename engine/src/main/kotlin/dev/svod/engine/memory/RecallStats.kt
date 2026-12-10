package dev.svod.engine.memory

import dev.svod.engine.core.AtomicFile
import dev.svod.engine.security.SecretFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * How often `context_pack` returned each note, per vault, in `.svod/recall/stats.json` (outside git; notes are never
 * changed). `svod-engine lint --unrecalled-days N` reads it to list active notes nobody recalled lately.
 *
 * The file holds only note paths, counts and epoch seconds, never note text, and is kept owner-only.
 */
object RecallStats {

    @Serializable
    data class Entry(val count: Long, val lastAt: Long)

    /** [since] is when tracking started (the file was created); [notes] is keyed by vault-relative path. */
    @Serializable
    data class Stats(val since: Long, val notes: Map<String, Entry> = emptyMap())

    private val json = Json { ignoreUnknownKeys = true }

    // One lock per file: several SvodTools may serve the same vault.
    private val locks = ConcurrentHashMap<Path, Any>()

    fun fileFor(vaultRoot: Path): Path = vaultRoot.resolve(".svod").resolve("recall").resolve("stats.json")

    /** Null when no stats were recorded yet; an empty [Stats] (since 0) when the file cannot be decoded. */
    fun load(vaultRoot: Path): Stats? {
        val file = fileFor(vaultRoot)
        if (!Files.isRegularFile(file)) return null
        return runCatching { json.decodeFromString(Stats.serializer(), Files.readString(file)) }
            .getOrElse { Stats(since = 0) }
    }

    /** Adds 1 to the count of each distinct path in [paths] and stamps it with [nowEpoch]. */
    fun record(vaultRoot: Path, paths: Collection<String>, nowEpoch: Long) {
        if (paths.isEmpty()) return
        val file = fileFor(vaultRoot)
        val lock = locks.computeIfAbsent(file.toAbsolutePath().normalize()) { Any() }
        synchronized(lock) {
            val current = load(vaultRoot)
            // A missing or unreadable file starts tracking afresh from now.
            val base = if (current == null || current.since <= 0) Stats(since = nowEpoch) else current
            val notes = HashMap(base.notes)
            for (p in paths.toSet()) {
                val prev = notes[p]
                notes[p] = Entry((prev?.count ?: 0) + 1, nowEpoch)
            }
            val updated = Stats(base.since, notes.toSortedMap())
            if (!Files.isDirectory(file.parent)) SecretFiles.write(file, "") // creates the directory owner-only
            AtomicFile.write(file, json.encodeToString(Stats.serializer(), updated).toByteArray(Charsets.UTF_8))
            SecretFiles.restrict(file)
        }
    }
}
