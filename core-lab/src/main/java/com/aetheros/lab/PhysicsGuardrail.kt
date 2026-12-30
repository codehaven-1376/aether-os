package com.aetheros.lab

import kotlin.math.abs

/**
 * Sanity checks that keep lab/AI claims inside basic physics: matching
 * dimensions, energy conservation, and speed = distance / time.
 * Deliberately small and strict — unknown units are rejected, not guessed.
 */
object PhysicsGuardrail {

    data class Quantity(val value: Double, val unit: String)

    private val dimensions: Map<String, String> = mapOf(
        "m" to "length",
        "km" to "length",
        "cm" to "length",
        "s" to "time",
        "ms" to "time",
        "min" to "time",
        "kg" to "mass",
        "g" to "mass",
        "m/s" to "speed",
        "hz" to "frequency",
        "j" to "energy",
        "w" to "power",
    )

    /**
     * Physical dimension of [unit] ("length", "time", "mass", "speed",
     * "frequency", "energy", "power"), or null if the unit is not known.
     * Matching is case-insensitive and ignores surrounding whitespace.
     */
    fun dimensionOf(unit: String): String? = dimensions[unit.trim().lowercase()]

    /** True only when both units are known and share the same dimension. */
    fun isConsistent(a: Quantity, b: Quantity): Boolean {
        val dimensionA = dimensionOf(a.unit) ?: return false
        val dimensionB = dimensionOf(b.unit) ?: return false
        return dimensionA == dimensionB
    }

    /**
     * True when [outputJoules] does not exceed [inputJoules] by more than
     * [toleranceFraction] (measurement slack). Negative energies are
     * rejected outright.
     */
    fun checkEnergyConservation(
        inputJoules: Double,
        outputJoules: Double,
        toleranceFraction: Double = 0.05,
    ): Boolean {
        if (inputJoules < 0.0 || outputJoules < 0.0 || toleranceFraction < 0.0) return false
        return outputJoules <= inputJoules * (1.0 + toleranceFraction)
    }

    /**
     * True when [claimedMps] matches `distanceM / timeS` within 1% relative
     * tolerance (plus a tiny absolute epsilon for near-zero speeds).
     * Non-positive time or negative distance/claim is rejected.
     */
    fun validateSpeed(distanceM: Double, timeS: Double, claimedMps: Double): Boolean {
        if (timeS <= 0.0 || distanceM < 0.0 || claimedMps < 0.0) return false
        val expectedMps = distanceM / timeS
        val tolerance = expectedMps * 0.01 + 1e-9
        return abs(claimedMps - expectedMps) <= tolerance
    }
}
