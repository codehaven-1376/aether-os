package com.aetheros.reflex

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreActionGateTest {

    private val gate = PreActionGate()

    @After
    fun tearDown() {
        KillSwitch.reset()
    }

    @Test
    fun `valid plan on fresh snapshot is allowed`() {
        val snapshot = TestFixtures.snapshot()
        val plan = TestFixtures.plan(screenHashBefore = snapshot.zobristHash)
        val decision = gate.evaluate(plan, snapshot, killSwitchEngaged = false)
        assertTrue("expected allowed, reasons=${decision.reasons}", decision.allowed)
    }

    @Test
    fun `kill switch blocks everything`() {
        val snapshot = TestFixtures.snapshot()
        val decision = gate.evaluate(TestFixtures.plan(), snapshot, killSwitchEngaged = true)
        assertFalse(decision.allowed)
        assertTrue(decision.reasons.any { it.contains("kill switch") })
    }

    @Test
    fun `engaged global kill switch blocks even if parameter is false`() {
        KillSwitch.engage()
        val decision = gate.evaluate(TestFixtures.plan(), TestFixtures.snapshot(), false)
        assertFalse(decision.allowed)
    }

    @Test
    fun `protected package is blocked`() {
        val snapshot = TestFixtures.snapshot(packageName = "com.android.vending")
        val plan = TestFixtures.plan(packageName = "com.android.vending")
        val decision = gate.evaluate(plan, snapshot, killSwitchEngaged = false)
        assertFalse(decision.allowed)
        assertTrue(decision.reasons.any { it.contains("protected") })
    }

    @Test
    fun `low confidence click is blocked`() {
        val decision = gate.evaluate(
            TestFixtures.plan(confidence = 0.3),
            TestFixtures.snapshot(),
            killSwitchEngaged = false,
        )
        assertFalse(decision.allowed)
        assertTrue(decision.reasons.any { it.contains("confidence") })
    }

    @Test
    fun `stale snapshot is blocked`() {
        val stale = TestFixtures.snapshot(
            timestampMs = System.currentTimeMillis() - 10_000L,
        )
        val decision = gate.evaluate(TestFixtures.plan(), stale, killSwitchEngaged = false)
        assertFalse(decision.allowed)
        assertTrue(decision.reasons.any { it.contains("stale") })
    }

    @Test
    fun `package mismatch is blocked`() {
        val decision = gate.evaluate(
            TestFixtures.plan(packageName = "com.other.app"),
            TestFixtures.snapshot(packageName = "com.example.app"),
            killSwitchEngaged = false,
        )
        assertFalse(decision.allowed)
    }

    @Test
    fun `unverified pre-bounds are blocked`() {
        val decision = gate.evaluate(
            TestFixtures.plan(verifiedPreBounds = false),
            TestFixtures.snapshot(),
            killSwitchEngaged = false,
        )
        assertFalse(decision.allowed)
    }
}
