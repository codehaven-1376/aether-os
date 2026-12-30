package com.aetheros.app.hud

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Button
import com.aetheros.app.AuditLog
import com.aetheros.reflex.KillSwitch

/**
 * Floating red STOP button shown in the overlay window. One tap engages the
 * kill switch: pending automation is locked until the user resets it in the
 * app. This is layer 1 of the 3-layer kill switch (floating button,
 * notification action, in-app panic button).
 */
class PanicButtonView(context: Context) : Button(context) {

    init {
        text = "STOP"
        setTextColor(Color.WHITE)
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = true
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        setPadding(padH, padV, padH, padV)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28f * density
            setColor(Color.rgb(198, 40, 40))
            setStroke((2 * density).toInt(), Color.WHITE)
        }
        contentDescription = "Panic stop: lock all automation"
        setOnClickListener {
            KillSwitch.engage()
            AuditLog.record(context, "Kill switch engaged (panic button)")
            HudOverlayService.updateStatus("KILLED - automation locked")
            val vibrator = context.getSystemService(Vibrator::class.java)
            vibrator?.vibrate(
                VibrationEffect.createOneShot(200L, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }
}
