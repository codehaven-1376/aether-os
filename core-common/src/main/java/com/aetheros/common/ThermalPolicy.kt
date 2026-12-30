package com.aetheros.common

/**
 * Thermal/battery governor policy (pure, unit-tested). The Android
 * side (app module) feeds real PowerManager thermal status + battery
 * level in; this decides how hard the worker mesh and byte governor
 * may run. Thousands of workers and crore-scale bytes are only useful
 * if the phone does not cook itself doing them.
 */
enum class ThermalState {
    NOMINAL,
    WARM,
    HOT,
    CRITICAL,
    ;

    companion object {
        /**
         * Map Android PowerManager thermal status ints
         * (THERMAL_STATUS_NONE=0 .. SHUTDOWN=6) without depending on
         * Android types in core-common.
         */
        fun fromAndroidStatus(status: Int): ThermalState = when {
            status <= 1 -> NOMINAL // NONE, LIGHT
            status == 2 -> WARM // MODERATE
            status == 3 -> HOT // SEVERE
            else -> CRITICAL // CRITICAL, EMERGENCY, SHUTDOWN
        }
    }
}

data class GovernorDecision(
    /** Effective worker parallelism cap (CRITICAL still pre-empts). */
    val parallelism: Int,
    /** Lanes whose queued work waits until conditions improve. */
    val pausedLanes: Set<Lane>,
    /** Byte-rate multiplier for ByteGovernor.applyRateScale. */
    val byteRateScale: Double,
)

object ThermalPolicy {

    /**
     * Decide from thermal state + battery. Rules:
     *  - NOMINAL: full parallelism, nothing paused.
     *  - WARM: 3/4 parallelism; LOW paused only if battery is also low.
     *  - HOT: half parallelism, LOW paused, byte rates halved.
     *  - CRITICAL: 1 worker, LOW+NORMAL paused, byte rates at 0.25.
     *    Judge/action (CRITICAL/HIGH) still runs: stopping the agent
     *    entirely when hot would break the user's task mid-flight.
     *  - Low battery (<15%, not charging) behaves at least like HOT
     *    for pausing purposes, whatever the thermometer says.
     */
    fun decide(
        thermal: ThermalState,
        batteryPercent: Int,
        charging: Boolean,
        cores: Int,
    ): GovernorDecision {
        val safeCores = cores.coerceAtLeast(1)
        val lowBattery = batteryPercent in 0..14 && !charging
        val effective = if (lowBattery && thermal.ordinal < ThermalState.HOT.ordinal) {
            ThermalState.HOT
        } else {
            thermal
        }
        return when (effective) {
            ThermalState.NOMINAL -> GovernorDecision(
                parallelism = safeCores,
                pausedLanes = emptySet(),
                byteRateScale = 1.0,
            )
            ThermalState.WARM -> GovernorDecision(
                parallelism = maxOf(1, safeCores * 3 / 4),
                pausedLanes = if (batteryPercent in 0..19 && !charging) {
                    setOf(Lane.LOW)
                } else {
                    emptySet()
                },
                byteRateScale = 0.75,
            )
            ThermalState.HOT -> GovernorDecision(
                parallelism = maxOf(1, safeCores / 2),
                pausedLanes = setOf(Lane.LOW),
                byteRateScale = 0.5,
            )
            ThermalState.CRITICAL -> GovernorDecision(
                parallelism = 1,
                pausedLanes = setOf(Lane.LOW, Lane.NORMAL),
                byteRateScale = 0.25,
            )
        }
    }
}
