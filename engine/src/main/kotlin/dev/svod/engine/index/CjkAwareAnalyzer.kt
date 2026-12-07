package dev.svod.engine.index

import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.LowerCaseFilter
import org.apache.lucene.analysis.TokenFilter
import org.apache.lucene.analysis.TokenStream
import org.apache.lucene.analysis.cjk.CJKBigramFilter
import org.apache.lucene.analysis.cjk.CJKWidthFilter
import org.apache.lucene.analysis.standard.StandardTokenizer
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute
import org.apache.lucene.analysis.tokenattributes.TypeAttribute

/**
 * The keyword (BM25) analyzer: StandardAnalyzer for everything except Chinese, Japanese and Korean,
 * whose runs become overlapping character pairs.
 *
 * StandardTokenizer splits Han and Hiragana into single characters and keeps a Hangul word, particle
 * included, as one token. Neither works for search: "北京" would match any note with 北 and 京
 * anywhere, and "서울" would never match "서울에서". [CJKBigramFilter] turns each CJK run into
 * overlapping pairs, which behave like words for BM25.
 *
 * Indexing ([outputUnigrams] = true) writes the pairs AND the single characters; queries
 * ([outputUnigrams] = false) use the pairs only, so a two-character query must match that pair.
 * A lone CJK character (a one-character query, or one between non-CJK tokens) has no pair and is
 * still emitted as itself, so it matches the indexed single characters.
 *
 * There is no stop filter on purpose: Lucene 9's `StandardAnalyzer()` uses an empty stop set. The bigram
 * filter leaves non-CJK tokens untouched, and the width filter changes only full-width forms: full-width
 * Latin letters and digits (`ＫＯＴＬＩＮ`, `１２３`) are folded to ASCII, and half-width katakana to
 * full-width. Apart from that, other languages tokenise exactly as with StandardAnalyzer.
 */
class CjkAwareAnalyzer(private val outputUnigrams: Boolean) : Analyzer() {

    override fun createComponents(fieldName: String): TokenStreamComponents {
        val src = StandardTokenizer()
        var ts: TokenStream = CJKWidthFilter(src)
        ts = LowerCaseFilter(ts)
        ts = CJKBigramFilter(
            ts,
            CJKBigramFilter.HAN or CJKBigramFilter.HIRAGANA or CJKBigramFilter.KATAKANA or CJKBigramFilter.HANGUL,
            outputUnigrams,
        )
        if (!outputUnigrams) ts = PairRunGapFilter(ts)
        return TokenStreamComponents(src, ts)
    }

    /** Used by the query parser for prefix and fuzzy terms, which skip tokenisation. */
    override fun normalize(fieldName: String, `in`: TokenStream): TokenStream = LowerCaseFilter(CJKWidthFilter(`in`))

    /**
     * Query side only: keeps phrase positions in line with the index. Indexed, a run of n CJK characters
     * spans n positions (its single characters, each pair sharing its first character's position); as
     * pairs only it spans n-1. Without this, a quoted phrase with a token after a CJK run
     * (`"서울에서 살아요"`, `"機械学習 Kotlin"`) is one position short and never matches. The token that
     * follows a run of pairs is moved one position further.
     */
    private class PairRunGapFilter(input: TokenStream) : TokenFilter(input) {
        private val type = addAttribute(TypeAttribute::class.java)
        private val offset = addAttribute(OffsetAttribute::class.java)
        private val posInc = addAttribute(PositionIncrementAttribute::class.java)

        // End offset of the previous token when it was a pair, else -1.
        private var prevPairEnd = -1

        override fun incrementToken(): Boolean {
            if (!input.incrementToken()) return false
            val isPair = type.type() == CJKBigramFilter.DOUBLE_TYPE
            // Pairs of one run overlap by a character; anything else after a pair starts a new run.
            if (prevPairEnd >= 0 && !(isPair && offset.startOffset() < prevPairEnd)) {
                posInc.positionIncrement = posInc.positionIncrement + 1
            }
            prevPairEnd = if (isPair) offset.endOffset() else -1
            return true
        }

        override fun reset() {
            super.reset()
            prevPairEnd = -1
        }
    }
}
