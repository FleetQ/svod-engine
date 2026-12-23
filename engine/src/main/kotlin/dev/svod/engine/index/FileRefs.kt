package dev.svod.engine.index

/** Repo-relative file paths a memory is tied to (frontmatter `files`, the `file` search filter). */
object FileRefs {

    /** Longer paths are refused: Lucene throws on a term over 32766 bytes, which would break indexing the note. */
    private const val MAX_LENGTH = 1000

    private val DRIVE = Regex("^[A-Za-z]:")

    /**
     * [raw] with `\` turned into `/`, leading `./` dropped and `//` collapsed; null when it is blank, absolute,
     * holds a `..` segment or is too long. A trailing `/` is kept (in a filter it means a folder). Case is kept.
     */
    fun normalize(raw: String): String? {
        var p = raw.trim().replace('\\', '/')
        if (p.length > MAX_LENGTH || p.startsWith("/") || DRIVE.containsMatchIn(p)) return null
        p = p.replace(Regex("/{2,}"), "/")
        while (p.startsWith("./")) p = p.removePrefix("./")
        if (p.isBlank() || p == "." || p.split('/').any { it == ".." }) return null
        return p
    }
}
