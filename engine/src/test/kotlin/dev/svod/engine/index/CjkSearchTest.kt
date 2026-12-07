package dev.svod.engine.index

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keyword (BM25) search over Chinese, Japanese and Korean text, through the full IndexService. */
class CjkSearchTest {

    private fun IndexService.kw(text: String): List<String> =
        search(SearchQuery(text, mode = SearchMode.KEYWORD, limit = 50)).hits.map { it.path }.distinct()

    @Test
    fun `Chinese two-character query matches the word, not the two characters apart`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 城市\n我住在北京")
            fx.seed("b.md", "# 戏曲\n京剧在北方很流行")
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                assertEquals(setOf("a.md"), idx.kw("北京").toSet())
            }
        }
    }

    @Test
    fun `Japanese two-character query matches the word, not the two characters apart`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 予定\n明日は会社に行きます")
            fx.seed("b.md", "# 話題\n社会問題と会議について")
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                assertEquals(setOf("a.md"), idx.kw("会社").toSet())
            }
        }
    }

    @Test
    fun `Korean word matches with a particle attached`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 생활\n저는 서울에서 살아요")
            fx.seed("b.md", "# 여행\n부산은 바다가 좋아요")
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                assertEquals(setOf("a.md"), idx.kw("서울").toSet())
            }
        }
    }

    @Test
    fun `quoted phrases spanning several CJK runs still match`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("a.md", "# 생활\n저는 서울에서 살아요")
            fx.seed("b.md", "# 学習\n機械学習 Kotlin の本")
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                assertEquals(setOf("a.md"), idx.kw("\"서울에서 살아요\"").toSet())
                assertEquals(setOf("b.md"), idx.kw("\"機械学習 Kotlin\"").toSet())
                assertEquals(setOf("b.md"), idx.kw("\"Kotlin の\"").toSet())
            }
        }
    }

    @Test
    fun `single characters and mixed-script notes are still found`() = runBlocking {
        IndexFixture.create().use { fx ->
            fx.seed("cat.md", "# ペット\n黒猫が好き")
            fx.seed("mixed.md", "# Notes\nKotlin と 機械学習")
            fx.seed("apart.md", "# 別\n機械の話と学習の話")
            fx.newIndex(FakeEmbedder("f")).use { idx ->
                assertEquals(setOf("cat.md"), idx.kw("猫").toSet())
                assertEquals(setOf("mixed.md"), idx.kw("kotlin").toSet())
                val ml = idx.kw("機械学習")
                assertTrue("mixed.md" in ml, "mixed note found by its CJK word: $ml")
                assertEquals("mixed.md", ml.first(), "the note with the contiguous word ranks first: $ml")
            }
        }
    }
}
