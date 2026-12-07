package dev.svod.engine.index

import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.LowerCaseFilter
import org.apache.lucene.analysis.TokenStream
import org.apache.lucene.analysis.cjk.CJKBigramFilter
import org.apache.lucene.analysis.cjk.CJKWidthFilter
import org.apache.lucene.analysis.standard.StandardTokenizer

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
 * There is no stop filter on purpose: Lucene 9's `StandardAnalyzer()` uses an empty stop set, and the
 * width and bigram filters leave non-CJK tokens untouched, so other languages tokenise exactly as before.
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
        return TokenStreamComponents(src, ts)
    }

    /** Used by the query parser for prefix and fuzzy terms, which skip tokenisation. */
    override fun normalize(fieldName: String, `in`: TokenStream): TokenStream = LowerCaseFilter(CJKWidthFilter(`in`))
}
