package com.aetheros.jnillm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JudgeVerdictParserTest {

    @Test
    fun approveJsonApproves() {
        val verdict = JudgeVerdictParser.parse(
            """{"approve":true,"reason":"Send button visible hai"}""",
        )
        assertTrue(verdict.approve)
        assertEquals("Send button visible hai", verdict.reason)
    }

    @Test
    fun rejectJsonRejectsWithReason() {
        val verdict = JudgeVerdictParser.parse(
            """{"approve": false, "reason": "Ye delete button hai"}""",
        )
        assertFalse(verdict.approve)
        assertEquals("Ye delete button hai", verdict.reason)
    }

    @Test
    fun jsonInsideProseStillParses() {
        val verdict = JudgeVerdictParser.parse(
            """Theek hai. {"approve":true,"reason":"ok"} bas.""",
        )
        assertTrue(verdict.approve)
    }

    @Test
    fun unparseableNeverApproves() {
        assertFalse(JudgeVerdictParser.parse("haan kar do").approve)
        assertFalse(JudgeVerdictParser.parse("").approve)
        assertFalse(JudgeVerdictParser.parse(null).approve)
        assertFalse(JudgeVerdictParser.parse("""{"approve":"yes"}""").approve)
    }
}
