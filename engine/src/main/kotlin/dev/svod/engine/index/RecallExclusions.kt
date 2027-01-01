package dev.svod.engine.index

/**
 * Why default recall leaves one note out, for showing next to the open note. It restates
 * [LuceneIndex.buildFilter] with no search filters for a single parsed note; `RecallExclusionsTest`
 * compares the two over the same vault, so change them together. `private` notes are not in that filter:
 * they are never indexed. No reason does not mean a search returns the note: ranking, limits, filters
 * and grants still apply.
 */
object RecallExclusions {

    const val PRIVATE = "private"
    const val SESSION = "session"
    const val MESSY = "messy"

    /** The reasons for the note at [path], in a fixed order; empty when none applies. */
    fun of(path: String, doc: ParsedDoc, includeMessy: Boolean, nowEpoch: Long): List<String> = buildList {
        if (doc.private) add(PRIVATE)
        if (path.startsWith("messy/sessions/")) add(SESSION)
        else if (!includeMessy && path.startsWith("messy/")) add(MESSY)
        if (doc.status == "revoked") add(SearchResult.WITHHELD_REVOKED)
        if (doc.supersededBy != null) add(SearchResult.WITHHELD_SUPERSEDED)
        if (doc.expiresAt != null && doc.expiresAt <= nowEpoch) add(SearchResult.WITHHELD_EXPIRED)
        if (doc.status == "provisional") add(SearchResult.WITHHELD_PROVISIONAL)
    }
}
