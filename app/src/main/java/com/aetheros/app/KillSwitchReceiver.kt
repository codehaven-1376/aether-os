package com.aetheros.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aetheros.app.hud.HudOverlayService
import com.aetheros.reflex.KillSwitch

/**
 * Notification "Stop" action target: engages the kill switch (automation
 * locked) and tears the HUD overlay down.
 */
class KillSwitchReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        KillSwitch.engage()
        AuditLog.record(context, "Kill switch engaged (notification)")
        HudOverlayService.stop(context)
    }

    companion object {
        const val ACTION_KILL_SWITCH = "com.aetheros.app.ACTION_KILL_SWITCH"
    }
}
