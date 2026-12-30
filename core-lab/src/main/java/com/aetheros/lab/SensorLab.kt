package com.aetheros.lab

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * One sensor sample.
 *
 * @param type sensor name as reported by Android (e.g. the accelerometer's
 *   vendor name), matching the strings from [SensorLab.availableSensors].
 * @param values raw axis values exactly as delivered by [SensorEvent.values].
 * @param timestampMs monotonic timestamp in milliseconds, derived from
 *   [SensorEvent.timestamp] (nanoseconds since boot). This is NOT wall-clock
 *   time; use it only for intervals between readings.
 */
data class SensorReading(
    val type: String,
    val values: List<Float>,
    val timestampMs: Long,
)

/**
 * Thin, honest wrapper over [SensorManager].
 *
 * Rates: [start] requests [SensorManager.SENSOR_DELAY_FASTEST], but Android
 * treats that as a hint — the hardware/firmware decides the real rate.
 * [maxRateHz] reports the sensor's declared ceiling from
 * [Sensor.getMinDelay]; it never promises that rate will be delivered.
 */
class SensorLab(context: Context) {

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private var listener: SensorEventListener? = null

    /** Names of every sensor present on this device. Empty if unavailable. */
    fun availableSensors(): List<String> =
        sensorManager?.getSensorList(Sensor.TYPE_ALL)?.map { it.name } ?: emptyList()

    /**
     * Declared maximum rate for the default sensor of [sensorType]
     * (a `Sensor.TYPE_*` constant), in Hz.
     *
     * Returns 0f when the sensor is absent, or when it reports a min delay
     * of 0 (on-change / one-shot sensors have no meaningful fixed rate).
     * This is the hardware ceiling, not a guaranteed delivery rate.
     */
    fun maxRateHz(sensorType: Int): Float {
        val sensor = sensorManager?.getDefaultSensor(sensorType) ?: return 0f
        val minDelayUs = sensor.minDelay
        if (minDelayUs <= 0) return 0f
        return 1_000_000f / minDelayUs.toFloat()
    }

    /**
     * Starts streaming the default sensor of [sensorType] at
     * [SensorManager.SENSOR_DELAY_FASTEST]. Any previous stream is stopped
     * first, so at most one sensor streams at a time through this instance.
     *
     * @return true if registration succeeded, false if the sensor (or the
     *   sensor service) is absent or registration was refused.
     */
    fun start(sensorType: Int, onReading: (SensorReading) -> Unit): Boolean {
        val manager = sensorManager ?: return false
        val sensor = manager.getDefaultSensor(sensorType) ?: return false
        stop()
        val newListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                onReading(
                    SensorReading(
                        type = event.sensor.name,
                        values = event.values.toList(),
                        timestampMs = event.timestamp / 1_000_000L,
                    )
                )
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val registered = manager.registerListener(
            newListener,
            sensor,
            SensorManager.SENSOR_DELAY_FASTEST,
        )
        if (registered) {
            listener = newListener
        }
        return registered
    }

    /** Stops streaming and unregisters the listener. Safe to call repeatedly. */
    fun stop() {
        val current = listener ?: return
        sensorManager?.unregisterListener(current)
        listener = null
    }
}
