package dev.svod.engine.core

/**
 * The text from [begin] to [end], without a character cut in half at either edge. An emoji takes two chars; one of them
 * alone cannot be written as UTF-8, and a single one fails the whole HTTP response.
 */
fun String.sliceWhole(begin: Int, end: Int): String {
    fun splits(at: Int) = at in 1 until length && this[at].isLowSurrogate() && this[at - 1].isHighSurrogate()
    val from = if (splits(begin)) begin + 1 else begin
    val to = if (splits(end)) end - 1 else end
    return if (from < to) substring(from, to) else ""
}

/** The first [n] chars, or one fewer when the cut would split a character. */
fun String.takeWhole(n: Int): String = sliceWhole(0, n.coerceIn(0, length))
