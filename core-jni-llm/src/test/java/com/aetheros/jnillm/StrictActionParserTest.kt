package com.aetheros.jnillm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictActionParserTest {

    private fun actionJson(confidence: Double): String = """
        {
          "schema_version": 1,
          "request_id": "req-0001",
          "ts_ms": 1767000000000,
          "expiry_ms": 1767000060000,
          "package_name": "com.example.app",
          "screen_hash_before": 123456789,
          "expected_postcondition": "settings screen is visible",
          "gesture": "tap",
          "target_bounds": {"left": 10, "top": 20, "right": 110, "bottom": 120},
          "source": "local_llm",
          "confidence": $confidence,
          "verified_pre_bounds": true
        }
    """.trimIndent()

    @Test
    fun `valid high-confidence JSON parses to a plan with no errors`() {
        val (plan, errors) = StrictActionParser.parseWithErrors(actionJson(0.9))
        assertNotNull(plan)
        assertTrue(errors.isEmpty())
        assertNotNull(StrictActionParser.parse(actionJson(0.9)))
    }

    @Test
    fun `confidence exactly at the threshold is accepted`() {
        assertNotNull(StrictActionParser.parse(actionJson(0.5)))
    }

    @Test
    fun `low-confidence JSON is refused with a reason`() {
        val (plan, errors) = StrictActionParser.parseWithErrors(actionJson(0.49))
        assertNull(plan)
        assertTrue(errors.any { it.contains("confidence", ignoreCase = true) })
        assertNull(StrictActionParser.parse(actionJson(0.1)))
    }

    @Test
    fun `malformed JSON is refused`() {
        val (plan, errors) = StrictActionParser.parseWithErrors("{not json at all")
        assertNull(plan)
        assertTrue(errors.isNotEmpty())
        assertNull(StrictActionParser.parse(""))
        assertNull(StrictActionParser.parse("   "))
        assertNull(StrictActionParser.parse("{}"))
    }

    @Test
    fun `grammar constrains the contract keys and enums`() {
        val grammar = GbnfGrammar.ACTION_JSON_GRAMMAR
        for (key in listOf(
            "schema_version", "request_id", "package_name", "gesture",
            "target_bounds", "confidence", "verified_pre_bounds",
        )) {
            assertTrue("grammar missing key $key", grammar.contains(key))
        }
        assertTrue(grammar.contains("root ::="))
        assertEquals(true, grammar.contains("tap"))
    }
}
