package com.aetheros.reflex

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReflexAuditTest {

    @Test
    fun `sanitize redacts credentials digit runs and emails`() {
        val clean = ReflexAudit.sanitize(
            "login password=hunter2 pin: 123456 otp=998877 card 4111111111111111 " +
                "user imran@example.com package=com.example.app",
        )
        assertFalse(clean.contains("hunter2"))
        assertFalse(clean.contains("123456"))
        assertFalse(clean.contains("998877"))
        assertFalse(clean.contains("4111111111111111"))
        assertFalse(clean.contains("imran@example.com"))
        assertTrue(clean.contains("com.example.app"))
    }

    @Test
    fun `sanitize strips control characters and truncates`() {
        val clean = ReflexAudit.sanitize("a\nb\tc " + "x".repeat(500))
        assertFalse(clean.contains("\n"))
        assertTrue(clean.length <= 303)
    }

    @Test
    fun `kill switch state transitions are real`() {
        KillSwitch.reset()
        assertFalse(KillSwitch.isEngaged())
        KillSwitch.engage()
        assertTrue(KillSwitch.isEngaged())
        assertTrue(KillSwitch.engaged.value)
        KillSwitch.reset()
        assertFalse(KillSwitch.isEngaged())
    }
}
