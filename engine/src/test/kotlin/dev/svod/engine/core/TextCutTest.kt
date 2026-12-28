package dev.svod.engine.core

import dev.svod.engine.index.MarkdownChunker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextCutTest {

    @Test
    fun `a cut never leaves half an emoji`() {
        val text = "ab😀cd"
        assertEquals(listOf("", "a", "ab", "ab", "ab😀", "ab😀c", "ab😀cd", "ab😀cd"), (0..7).map(text::takeWhole))
        assertEquals("cd", text.sliceWhole(3, 6))
        assertEquals("😀cd", text.sliceWhole(2, 6))
        assertEquals("", text.sliceWhole(3, 3))
        assertEquals("", "😀".sliceWhole(1, 1))
        assertEquals("", "".takeWhole(5))
    }

    @Test
    fun `a word longer than a chunk is split between emoji and nothing is lost`() {
        val word = "x" + "😀".repeat(3000)
        val chunks = MarkdownChunker.parse(word).chunks.map { it.text }
        assertEquals(word, chunks.joinToString(""))
        assertTrue(chunks.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
    }
}
