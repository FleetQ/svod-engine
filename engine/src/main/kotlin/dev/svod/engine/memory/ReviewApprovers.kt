package dev.svod.engine.memory

import dev.svod.engine.core.VaultPath
import java.text.Normalizer

/**
 * `memory.approvers`: vault folder -> user ids who, besides engine admins, may approve, decline or reopen
 * the memories in it. The most specific folder wins and does not inherit its parent's approvers.
 * A rule about review actions only; it does not stop file writes.
 */
class ReviewApprovers(approvers: Map<String, List<String>>) {

    private val rules: Map<String, List<String>> =
        approvers.entries.mapNotNull { (folder, ids) -> normalize(folder)?.let { it to ids } }.toMap()

    /** The approvers of the folder covering [path]; null when no rule applies. */
    fun approversOf(path: String): List<String>? {
        var folder = normalize(path) ?: return null
        while (true) {
            rules[folder]?.let { return it }
            val cut = folder.lastIndexOf('/')
            if (cut < 0) return null
            folder = folder.substring(0, cut)
        }
    }

    fun mayReview(path: String, userId: String, admin: Boolean): Boolean =
        admin || approversOf(path)?.contains(userId) != false

    companion object {
        /**
         * Lower-cased, because a case-insensitive disk opens `Security/x.md` as `security/x.md`, and in NFC,
         * because a folder named on macOS can hold decomposed letters (`й`, `é`) the config has composed.
         */
        fun normalize(raw: String): String? =
            VaultPath.ofOrNull(raw)?.value?.lowercase()?.let { Normalizer.normalize(it, Normalizer.Form.NFC) }
    }
}
