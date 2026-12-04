package dev.flow.dictation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechChunksTest {
    @Test
    fun shortTextStaysOnePiece() {
        assertEquals(listOf("Hello there. How are you?"), SpeechChunks.split("Hello there. How are you?"))
    }

    @Test
    fun longTextSplitsAtSentenceEnds() {
        val chunks = SpeechChunks.split("This is a fairly long sentence. ".repeat(60), 300)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 300 && it.endsWith(".") })
    }

    @Test
    fun veryLongSentenceKeepsEveryWord() {
        val words = (0 until 200).map { "word$it" }
        val chunks = SpeechChunks.split(words.joinToString(" "), 100)
        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(words, chunks.joinToString(" ").split(" "))
    }
}
