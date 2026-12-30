package com.aetheros.app.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticIntentTest {

    private fun intentOf(text: String) =
        SemanticIntentClassifier.classify(text)

    @Test
    fun stopMeaningInAnyWords() {
        assertEquals(SemanticIntent.STOP, intentOf("ruko").intent)
        assertEquals(SemanticIntent.STOP, intentOf("band kar do yar").intent)
        assertEquals(SemanticIntent.STOP, intentOf("please stop this now").intent)
        assertEquals(SemanticIntent.STOP, intentOf("bas bas ho gaya").intent)
        assertEquals(SemanticIntent.STOP, intentOf("بند کرو").intent)
    }

    @Test
    fun openAppWithSlot() {
        val roman = intentOf("whatsapp kholo")
        assertEquals(SemanticIntent.OPEN_APP, roman.intent)
        assertEquals("whatsapp", roman.target)
        val english = intentOf("please launch youtube")
        assertEquals(SemanticIntent.OPEN_APP, english.intent)
        assertEquals("youtube", english.target)
        assertEquals(SemanticIntent.OPEN_APP, intentOf("zara camera kholna").intent)
    }

    @Test
    fun tapBackHomeScroll() {
        assertEquals(SemanticIntent.TAP, intentOf("search dabao").intent)
        assertEquals(SemanticIntent.BACK, intentOf("wapas jao").intent)
        assertEquals(SemanticIntent.SCROLL_DOWN, intentOf("neeche scroll karo").intent)
        assertEquals(SemanticIntent.SCROLL_UP, intentOf("upar jao").intent)
    }

    @Test
    fun destructiveAndQuestion() {
        assertEquals(SemanticIntent.DESTRUCTIVE, intentOf("paise bhejo").intent)
        assertEquals(
            SemanticIntent.QUESTION,
            intentOf("how does photosynthesis work").intent,
        )
    }

    @Test
    fun unclearAsksInsteadOfGuessing() {
        assertTrue(intentOf("asdf qwer").needsClarification)
        assertTrue(intentOf("kuch khana hai").needsClarification)
    }
}
