package dev.svod.engine.memory

import dev.svod.engine.core.ChangeEntry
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
        identify: (ChangeEntry) -> String?,
        sinceEpoch: Long?,
        nowEpoch: Long,
    ): Digest {
        val all = ArrayList<Item>()
        for ((path, text) in engine.readAllNotes().entries.sortedBy { it.key }) {
            if (path.split('/').any { it.startsWith(".") } || path.startsWith(SESSIONS_PREFIX)) continue
            val doc = MarkdownChunker.parse(text)
            if (!VaultLint.awaitsReview(doc, nowEpoch)) continue
            val c = engine.history(path, 1).firstOrNull() ?: continue
            val entry = ChangeEntry(c.commit, c.authorName, c.authorEmail, c.epochSeconds, c.message, c.agent, emptyList(), 0, false)
            all += Item(
                path = path,
                type = doc.type,
                needsReview = doc.needsReview,
                agent = identify(entry),
                author = c.authorName,
                changedEpoch = c.epochSeconds,
                waitDays = maxOf(0L, (nowEpoch - c.epochSeconds) / 86400),
            )
        }
        val oldest = all.minWithOrNull(compareBy<Item> { it.changedEpoch }.thenBy { it.path })
        val shown = all.filter { sinceEpoch == null || it.changedEpoch >= sinceEpoch }
            .sortedWith(compareBy<Item> { it.changedEpoch }.thenBy { it.path })
        return Digest(all.size, shown, oldest?.waitDays, oldest?.path)
    }
}
