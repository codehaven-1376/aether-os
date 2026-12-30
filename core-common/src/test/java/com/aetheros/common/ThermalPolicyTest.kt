package com.aetheros.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPolicyTest {

    @Test
    fun androidStatusMapping() {
        assertEquals(ThermalState.NOMINAL, ThermalState.fromAndroidStatus(0))
        assertEquals(ThermalState.NOMINAL, ThermalState.fromAndroidStatus(1))
        assertEquals(ThermalState.WARM, ThermalState.fromAndroidStatus(2))
        assertEquals(ThermalState.HOT, ThermalState.fromAndroidStatus(3))
        assertEquals(ThermalState.CRITICAL, ThermalState.fromAndroidStatus(4))
        assertEquals(ThermalState.CRITICAL, ThermalState.fromAndroidStatus(6))
    }

    @Test
    fun nominalRunsFull() {
        val decision = ThermalPolicy.decide(ThermalState.NOMINAL, 80, false, 8)
        assertEquals(8, decision.parallelism)
        assertTrue(decision.pausedLanes.isEmpty())
        assertEquals(1.0, decision.byteRateScale, 0.001)
    }

    @Test
    fun hotHalvesWorkersAndPausesLow() {
        val decision = ThermalPolicy.decide(ThermalState.HOT, 80, false, 8)
        assertEquals(4, decision.parallelism)
        assertEquals(setOf(Lane.LOW), decision.pausedLanes)
        assertEquals(0.5, decision.byteRateScale, 0.001)
    }

    @Test
    fun criticalKeepsJudgeAliveOnOneWorker() {
        val decision = ThermalPolicy.decide(ThermalState.CRITICAL, 50, false, 8)
        assertEquals(1, decision.parallelism)
        assertEquals(setOf(Lane.LOW, Lane.NORMAL), decision.pausedLanes)
        assertTrue(Lane.CRITICAL !in decision.pausedLanes)
        assertTrue(Lane.HIGH !in decision.pausedLanes)
    }

    @Test
    fun lowBatteryActsHotUnlessCharging() {
        val draining = ThermalPolicy.decide(ThermalState.NOMINAL, 10, false, 8)
        assertEquals(setOf(Lane.LOW), draining.pausedLanes)
        assertEquals(4, draining.parallelism)

        val charging = ThermalPolicy.decide(ThermalState.NOMINAL, 10, true, 8)
        assertEquals(8, charging.parallelism)
        assertTrue(charging.pausedLanes.isEmpty())
    }
}
