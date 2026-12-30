package com.aetheros.lab

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.camera2.CameraManager

/**
 * Reports what this device actually has — sensors, their declared max
 * rates, Wi-Fi RTT support and camera count — as flat string entries.
 * Nothing here claims a capability the hardware did not declare.
 */
object CapabilityProbe {

    fun probe(context: Context): Map<String, String> {
        val appContext = context.applicationContext
        val result = LinkedHashMap<String, String>()
        val lab = SensorLab(appContext)

        val sensorManager =
            appContext.getSystemService(Context.SENSOR_SERVICE)
                as? android.hardware.SensorManager
        val sensors = sensorManager?.getSensorList(Sensor.TYPE_ALL) ?: emptyList()
        result["sensors.count"] = sensors.size.toString()
        result["sensors"] = sensors.joinToString(", ") { it.name }
        for (sensor in sensors) {
            result["sensor.${sensor.type}.name"] = sensor.name
            result["sensor.${sensor.type}.maxRateHz"] =
                lab.maxRateHz(sensor.type).toString()
        }

        // Speaker/mic response above ~18 kHz varies wildly by device and is
        // often filtered out entirely; only a loopback recording can prove it.
        result["ultrasonic"] = "device-dependent, verify by loopback test"

        result["wifiRtt"] = appContext.packageManager
            .hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
            .toString()

        val cameraManager =
            appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        result["camera.count"] = try {
            (cameraManager?.cameraIdList?.size ?: 0).toString()
        } catch (e: Exception) {
            "unknown (${e.javaClass.simpleName})"
        }

        return result
    }
}
