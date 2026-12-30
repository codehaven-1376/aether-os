package com.aetheros.lab

import com.aetheros.lab.PhysicsGuardrail.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicsGuardrailTest {

    @Test
    fun dimensionOf_knownUnits() {
        assertEquals("length", PhysicsGuardrail.dimensionOf("m"))
        assertEquals("length", PhysicsGuardrail.dimensionOf("km"))
        assertEquals("length", PhysicsGuardrail.dimensionOf("cm"))
        assertEquals("time", PhysicsGuardrail.dimensionOf("s"))
        assertEquals("time", PhysicsGuardrail.dimensionOf("ms"))
        assertEquals("time", PhysicsGuardrail.dimensionOf("min"))
        assertEquals("mass", PhysicsGuardrail.dimensionOf("kg"))
        assertEquals("mass", PhysicsGuardrail.dimensionOf("g"))
        assertEquals("speed", PhysicsGuardrail.dimensionOf("m/s"))
        assertEquals("frequency", PhysicsGuardrail.dimensionOf("Hz"))
        assertEquals("energy", PhysicsGuardrail.dimensionOf("J"))
        assertEquals("power", PhysicsGuardrail.dimensionOf("W"))
        assertNull(PhysicsGuardrail.dimensionOf("furlong"))
    }

    @Test
    fun isConsistent_sameDimensionOnly() {
        assertTrue(PhysicsGuardrail.isConsistent(Quantity(1.0, "km"), Quantity(500.0, "m")))
        assertFalse(PhysicsGuardrail.isConsistent(Quantity(1.0, "kg"), Quantity(1.0, "s")))
        assertFalse(PhysicsGuardrail.isConsistent(Quantity(1.0, "m"), Quantity(1.0, "parsec")))
    }

    @Test
    fun checkEnergyConservation_outputCannotExceedInput() {
        assertTrue(PhysicsGuardrail.checkEnergyConservation(100.0, 90.0))
        assertTrue(PhysicsGuardrail.checkEnergyConservation(100.0, 104.0))
        assertFalse(PhysicsGuardrail.checkEnergyConservation(100.0, 120.0))
        assertFalse(PhysicsGuardrail.checkEnergyConservation(-100.0, 50.0))
    }

    @Test
    fun validateSpeed_distanceOverTime() {
        assertTrue(PhysicsGuardrail.validateSpeed(100.0, 10.0, 10.0))
        assertFalse(PhysicsGuardrail.validateSpeed(100.0, 10.0, 20.0))
        assertFalse(PhysicsGuardrail.validateSpeed(100.0, 0.0, 10.0))
    }
}
