package com.aetheros.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeywordIntentPrefetchTest {

    private val prefetch = KeywordIntentPrefetch()

    @Test
    fun `english keywords map to intents`() {
        assertEquals("click", prefetch.prefetch("click this button").intent)
        assertEquals("open", prefetch.prefetch("open settings").intent)
        assertEquals("stop", prefetch.prefetch("stop the video").intent)
        assertEquals("back", prefetch.prefetch("go back").intent)
        assertEquals("scroll", prefetch.prefetch("scroll down").intent)
    }

    @Test
    fun `roman urdu keywords map to intents`() {
        assertEquals("open", prefetch.prefetch("settings kholo").intent)
        assertEquals("stop", prefetch.prefetch("video band karo").intent)
        assertEquals("stop", prefetch.prefetch("ruko").intent)
        assertEquals("back", prefetch.prefetch("wapas jao").intent)
        assertEquals("scroll", prefetch.prefetch("neeche karo").intent)
        assertEquals("scroll", prefetch.prefetch("upar le jao").intent)
        assertEquals("click", prefetch.prefetch("is par dabao").intent)
    }

    @Test
    fun `destructive keywords map to destructive intents`() {
        assertEquals("delete", prefetch.prefetch("ye file delete karo").intent)
        assertEquals("pay", prefetch.prefetch("payment kar do").intent)
        assertEquals("send", prefetch.prefetch("message bhejo").intent)
    }

    @Test
    fun `exact match has high confidence and unknown has low`() {
        assertTrue(prefetch.prefetch("kholo").confidence >= 0.9f)

        val unknown = prefetch.prefetch("aaj mausam kaisa hai")
        assertEquals(KeywordIntentPrefetch.INTENT_UNKNOWN, unknown.intent)
        assertTrue(unknown.confidence < VoiceGate.MIN_INTENT_CONFIDENCE)
    }

    @Test
    fun `partial word prefix matches with lower confidence`() {
        val partial = prefetch.prefetch("kho")
        assertEquals("open", partial.intent)
        assertTrue(partial.confidence < prefetch.prefetch("kholo").confidence)
        assertTrue(partial.confidence >= VoiceGate.MIN_INTENT_CONFIDENCE)
    }

    @Test
    fun `empty transcript is unknown with zero confidence`() {
        val guess = prefetch.prefetch("   ")
        assertEquals(KeywordIntentPrefetch.INTENT_UNKNOWN, guess.intent)
        assertEquals(0f, guess.confidence, 0f)
    }
}
