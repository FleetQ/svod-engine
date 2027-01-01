package dev.svod.engine.memory

import dev.svod.engine.core.CommitInfo
import dev.svod.engine.core.VaultReader
import dev.svod.engine.index.MarkdownChunker

/**
 * `svod-engine review-digest`: a read-only list of the notes waiting in the Memory review queue, each with who made its
 * latest commit, when, and how long it has waited. No note text goes into the digest, only path, type and the
 * needs-review flag. It reads the committed state through a [VaultReader], so it works beside a running engine.
 * Nothing is written.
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

    private const val CHAT_ITEM_CAP = 20

    /** The digest as a Slack-style message: at most [CHAT_ITEM_CAP] items, oldest first, with a link when [linkFor] is set. */
    fun chatText(digest: Digest, since: String?, vaultId: String?, linkFor: ((String) -> String)?): String {
        val vault = if (vaultId == null) "" else ", vault $vaultId"
        if (digest.pending == 0) return "review-digest: nothing awaits review$vault"
        val shown = if (since == null) "" else ", ${digest.items.size} shown since $since"
        val lines = ArrayList<String>()
        lines += "review-digest: ${digest.pending} pending$shown, oldest waiting ${digest.oldestWaitDays} days$vault"
        digest.items.take(CHAT_ITEM_CAP).forEach { i ->
            val link = if (linkFor == null) "" else " <${linkFor(i.path)}|Review>"
            lines += "${i.waitDays}d ${chatEscape(i.agent ?: i.author)} ${chatEscape(i.path)}$link"
        }
        val more = digest.items.size - CHAT_ITEM_CAP
        if (more > 0) lines += "...and $more more"
        return lines.joinToString("\n")
    }

    /** A client's text as a code span that cannot mention anyone, form a link or start a new line. */
    private fun chatEscape(s: String): String {
        val oneLine = s.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("")
        val plain = oneLine.replace('`', '\'')
            .replace("@", "@\u200B")
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return "`$plain`"
    }

    fun build(
        vault: VaultReader,
        identify: (CommitInfo) -> String?,
        sinceEpoch: Long?,
        nowEpoch: Long,
    ): Digest {
        val all = ArrayList<Item>()
        // forEachNote already skips dot-directories (.trash/, .svod/) and dot-files.
        vault.forEachNote note@{ path, text ->
            if (path.startsWith(SESSIONS_PREFIX)) return@note
            val doc = MarkdownChunker.parse(text)
            if (!VaultLint.awaitsReview(doc, nowEpoch)) return@note
            // No text, or all of it `<private>`: never indexed, so the queue cannot list it and a link would not open it.
            if (doc.chunks.isEmpty()) return@note
            val c = vault.lastCommit(path) ?: return@note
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
