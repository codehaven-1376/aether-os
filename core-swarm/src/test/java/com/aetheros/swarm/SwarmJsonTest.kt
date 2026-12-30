package com.aetheros.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SwarmJsonTest {

    @Test
    fun escape_quotesBackslashesAndControls() {
        assertEquals("say \\\"hi\\\"", SwarmJson.escape("say \"hi\""))
        assertEquals("a\\\\b", SwarmJson.escape("a\\b"))
        assertEquals("line1\\nline2\\ttab", SwarmJson.escape("line1\nline2\ttab"))
        assertEquals("plain", SwarmJson.escape("plain"))
    }

    @Test
    fun extractContent_readsChatCompletion() {
        val json = """{"choices":[{"message":{"role":"assistant","content":"Hello\nworld"}}]}"""
        assertEquals("Hello\nworld", SwarmJson.extractContent(json))
    }

    @Test
    fun extractContent_unescapesQuotesAndUnicode() {
        val json = """{"choices":[{"message":{"content":"\"A\" \u0042"}}]}"""
        assertEquals("\"A\" \u0042", SwarmJson.extractContent(json))
    }

    @Test
    fun extractContent_missingFieldIsNull() {
        assertNull(SwarmJson.extractContent("""{"error":{"message":"bad key"}}"""))
        assertNull(SwarmJson.extractContent("not json"))
    }
}
