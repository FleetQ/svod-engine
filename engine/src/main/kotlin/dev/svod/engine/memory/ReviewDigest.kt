package dev.svod.engine.memory

import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.MarkdownChunker

/**
 * `svod-engine review-digest`: a read-only list of the notes waiting in the Memory review queue, each with who made its
 * latest commit, when, and how long it has waited. No note text goes into the digest, only path, type and the
 * needs-review flag. Nothing is written.
 */
object ReviewDigest {

    data class Item(
        val path: String,
        val type: String?,
        val needsReview: Boolean,
        val agent: String?,
        val author: String,
        val changedEpoch: Long,
        val waitDays: Long,
    )

    data class Digest(val pending: Int, val items: List<Item>, val oldestWaitDays: Long?, val oldestPath: String?)

    suspend fun build(
        engine: SvodEngine,
        identify: (CommitInfo) -> String?,
        sinceEpoch: Long?,
        nowEpoch: Long,
    ): Digest {
        val all = ArrayList<Item>()
        // readAllNotes already skips dot-directories (.trash/, .svod/) and dot-files.
        for ((path, text) in engine.readAllNotes()) {
            if (path.startsWith(SESSIONS_PREFIX)) continue
            val doc = MarkdownChunker.parse(text)
            if (!VaultLint.awaitsReview(doc, nowEpoch)) continue
            val c = engine.history(path, 1).firstOrNull() ?: continue
            all += Item(
                path = path,
                type = doc.type,
                needsReview = doc.needsReview,
                agent = identify(c),
                author = c.authorName,
                changedEpoch = c.epochSeconds,
                waitDays = maxOf(0L, (nowEpoch - c.epochSeconds) / 86400),
            )
        }
        // Oldest first; the first item is the oldest wait of the whole queue.
        all.sortWith(compareBy<Item> { it.changedEpoch }.thenBy { it.path })
        val oldest = all.firstOrNull()
        val shown = if (sinceEpoch == null) all else all.filter { it.changedEpoch >= sinceEpoch }
        return Digest(all.size, shown, oldest?.waitDays, oldest?.path)
    }
}
