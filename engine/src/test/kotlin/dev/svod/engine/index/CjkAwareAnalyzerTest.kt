package dev.svod.engine.index

import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute
import kotlin.test.Test
import kotlin.test.assertEquals

class CjkAwareAnalyzerTest {

    /** term@positionIncrement[start,end) for every token the analyzer emits. */
    private fun tokens(a: Analyzer, text: String): List<String> {
        val out = ArrayList<String>()
        a.tokenStream("text", text).use { ts ->
            val term = ts.addAttribute(CharTermAttribute::class.java)
            val pos = ts.addAttribute(PositionIncrementAttribute::class.java)
            val off = ts.addAttribute(OffsetAttribute::class.java)
            ts.reset()
            while (ts.incrementToken()) out += "$term@${pos.positionIncrement}[${off.startOffset()},${off.endOffset()})"
            ts.end()
        }
        return out
    }

    private fun terms(a: Analyzer, text: String): List<String> = tokens(a, text).map { it.substringBefore('@') }

    @Test
    fun `non-CJK text tokenises exactly like StandardAnalyzer`() {
        val samples = listOf(
            "The Quick, brown fox jumps over the lazy dog! 42 times in 2026.",
            "Mail ops@example.org about v1.35.0 — it's DONE; isn't it?",
            "Привет, Мир! Это тест: бекъп 3.14 и ещё ОДИН.",
            "MixedCase snake_case kebab-case CamelCase123",
        )
        StandardAnalyzer().use { std ->
            CjkAwareAnalyzer(outputUnigrams = true).use { idx ->
                CjkAwareAnalyzer(outputUnigrams = false).use { q ->
                    for (s in samples) {
                        val expected = tokens(std, s)
                        assertEquals(expected, tokens(idx, s), "index analyzer on: $s")
                        assertEquals(expected, tokens(q, s), "query analyzer on: $s")
                    }
                }
            }
        }
    }

    @Test
    fun `index analyzer emits pairs plus single characters, query analyzer pairs only`() {
        CjkAwareAnalyzer(outputUnigrams = true).use { idx ->
            assertEquals(setOf("北", "京", "大", "学", "北京", "京大", "大学"), terms(idx, "北京大学").toSet())
        }
        CjkAwareAnalyzer(outputUnigrams = false).use { q ->
            assertEquals(listOf("北京", "京大", "大学"), terms(q, "北京大学"))
            assertEquals(listOf("서울", "울에", "에서"), terms(q, "서울에서"))
            assertEquals(listOf("会社"), terms(q, "会社"))
            // A lone CJK character is still emitted, so one-character queries keep working.
            assertEquals(listOf("猫"), terms(q, "猫"))
            // Pairs never cross a non-CJK token.
            assertEquals(listOf("kotlin", "と", "機械", "械学", "学習"), terms(q, "Kotlin と 機械学習"))
        }
    }

    @Test
    fun `query positions after a CJK run line up with the index`() {
        /** Absolute position of every token, the way phrase queries see them. */
        fun positions(a: Analyzer, text: String): Map<String, Int> {
            var p = -1
            return tokens(a, text).associate { t ->
                p += t.substringAfter('@').substringBefore('[').toInt()
                t.substringBefore('@') to p
            }
        }
        val text = "서울에서 살아요 機械学習 kotlin と 本"
        CjkAwareAnalyzer(outputUnigrams = true).use { idx ->
            CjkAwareAnalyzer(outputUnigrams = false).use { q ->
                val indexed = positions(idx, text)
                for ((term, pos) in positions(q, text)) assertEquals(indexed[term], pos, "position of $term")
            }
        }
    }

    @Test
    fun `full-width Latin is folded and normalize matches the token stream`() {
        CjkAwareAnalyzer(outputUnigrams = false).use { q ->
            assertEquals(listOf("kotlin"), terms(q, "ＫＯＴＬＩＮ"))
            assertEquals("kotlin", q.normalize("text", "ＫｏｔＬｉｎ").utf8ToString())
        }
    }
}
