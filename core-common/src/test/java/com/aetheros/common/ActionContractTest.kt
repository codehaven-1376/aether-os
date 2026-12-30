package com.aetheros.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionContractTest {

    private val json = """
        {
          "schema_version": 1,
          "request_id": "req-1",
          "ts_ms": 1767000000000,
          "expiry_ms": 1767000060000,
          "package_name": "com.example.app",
          "screen_hash_before": 42,
          "expected_postcondition": "hash_changed",
          "gesture": "tap",
          "target_bounds": {"left": 10, "top": 20, "right": 110, "bottom": 120},
          "source": "local_llm",
          "confidence": 0.9,
          "verified_pre_bounds": true
        }
    """.trimIndent()

    @Test
    fun `valid JSON parses and validates clean`() {
        val plan = ActionContract.fromJson(json)
        assertNotNull(plan)
        assertEquals(GestureType.CLICK, plan!!.gesture)
        assertEquals(ActionSource.LOCAL_LLM, plan.source)
        assertEquals(PostconditionType.HASH_CHANGED, plan.expectedPostcondition.type)
        assertTrue(ActionContract.validate(plan).isEmpty())
    }

    @Test
    fun `round trip preserves the plan`() {
        val plan = ActionContract.fromJson(json)!!
        val again = ActionContract.fromJson(ActionContract.toJson(plan))
        assertEquals(plan, again)
    }

    @Test
    fun `free-text postcondition becomes text present`() {
        val plan = ActionContract.fromJson(
            json.replace("\"hash_changed\"", "\"Settings is visible\""),
        )!!
        assertEquals(PostconditionType.TEXT_PRESENT, plan.expectedPostcondition.type)
        assertEquals("Settings is visible", plan.expectedPostcondition.expectedText)
    }

    @Test
    fun `malformed JSON is refused`() {
        assertNull(ActionContract.fromJson("{not json"))
        assertNull(ActionContract.fromJson(""))
        assertNull(ActionContract.fromJson("{}"))
        assertNull(ActionContract.fromJson(json.replace("\"tap\"", "\"explode\"")))
    }

    @Test
    fun `validate flags bad confidence and expiry`() {
        val plan = ActionContract.fromJson(json)!!.copy(
            confidence = 1.5,
            expiryMs = 1L,
        )
        val errors = ActionContract.validate(plan)
        assertTrue(errors.any { it.contains("confidence") })
        assertTrue(errors.any { it.contains("expiry") })
    }

    @Test
    fun `protected zones block billing and pin text`() {
        assertTrue(ProtectedZones.isProtectedPackage("com.android.vending"))
        assertTrue(ProtectedZones.isProtectedPackage("com.example.bankapp"))
        assertTrue(ProtectedZones.isProtectedText("Enter PIN"))
        assertTrue(!ProtectedZones.isProtectedPackage("com.example.app"))
    }

    @Test
    fun `audit sanitizer strips secrets and digit runs`() {
        val cleaned = AuditLogger.sanitize("otp=123456 card 4242424242424242 ok")
        assertTrue(!cleaned.contains("123456"))
        assertTrue(!cleaned.contains("4242424242424242"))
    }
}
