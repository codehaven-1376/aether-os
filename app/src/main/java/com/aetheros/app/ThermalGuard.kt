package com.aetheros.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.aetheros.common.AetherWorkers
import com.aetheros.common.ThermalPolicy
import com.aetheros.common.ThermalState

/**
 * Android side of the thermal/battery governor: reads real
 * PowerManager thermal status + battery level and feeds the pure
 * [ThermalPolicy] decision into the shared worker mesh and byte
 * governor. Hot phone or low battery -> fewer effective workers,
 * LOW (dream) lane paused, byte rates scaled down. Judge/action
 * lanes keep running so a task never dies mid-flight from heat.
 */
object ThermalGuard {

    @Volatile
    private var listening = false

    fun start(context: Context) {
        val appContext = context.applicationContext
        applyNow(appContext)
        if (listening) return
        listening = true
        val power = appContext.getSystemService(PowerManager::class.java)
        // API 29+ (minSdk 29): thermal status listener is available.
        power?.addThermalStatusListener { applyNow(appContext) }
    }

    fun applyNow(context: Context) {
        val power = context.getSystemService(PowerManager::class.java)
        val thermal = ThermalState.fromAndroidStatus(
            power?.currentThermalStatus ?: 0,
        )
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val level = batteryIntent
            ?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent
            ?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) {
            level * 100 / scale
        } else {
            -1
        }
        val status = batteryIntent
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val decision = ThermalPolicy.decide(
            thermal = thermal,
            batteryPercent = percent,
            charging = charging,
            cores = AetherWorkers.mesh.parallelism,
        )
        AetherWorkers.mesh.applyGovernor(decision)
        AetherWorkers.bytes.applyRateScale(decision.byteRateScale)
    }
}
