package com.aetheros.app.hud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.aetheros.app.AuditLog
import com.aetheros.app.KillSwitchReceiver
import com.aetheros.common.Bounds
import com.aetheros.reflex.KillSwitch

/**
 * Overlay HUD foreground service (specialUse): a non-touchable full-screen
 * layer drawing only an extremely small app logo in the corner.
 * exactly like a human finger. Backend only, not a
 * screen; stopping is by voice, with the notification STOP action as the
 * silent fallback. Redraws invalidate only the dirty region (union of
 * the old and new pill/target rects).
 */
class HudOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var hudView: HudView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(WindowManager::class.java)
        createChannel()
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            // Overlay permission not granted yet; do not crash, just stop.
            stopSelf()
            return START_NOT_STICKY
        }
        addOverlayViews()
        hudView?.setStatus(statusText)
        hudView?.setTarget(targetBounds)
        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlayViews()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun addOverlayViews() {
        if (hudView == null) {
            val view = HudView(this)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            try {
                windowManager.addView(view, params)
                hudView = view
            } catch (e: Exception) {
                stopSelf()
                return
            }
        }
    }

    private fun removeOverlayViews() {
        hudView?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                // Already removed.
            }
        }
        hudView = null
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "AETHER-OS HUD",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Overlay HUD status and stop"
                }
            )
        }
    }

    private fun startAsForeground() {
        val stopIntent = Intent(this, KillSwitchReceiver::class.java).apply {
            action = KillSwitchReceiver.ACTION_KILL_SWITCH
        }
        val stopPending = PendingIntent.getBroadcast(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AETHER-OS HUD running")
            .setContentText("Overlay active. Tap STOP to lock automation.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "STOP",
                    stopPending
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Touch-transparent layer that intentionally draws nothing. */
    private class HudView(context: Context) : View(context) {

        private var status: String = "AETHER-OS"
        private var target: Bounds? = null

        private val density = resources.displayMetrics.density
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 18, 18, 24)
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 14f * density
            textAlign = Paint.Align.CENTER
        }
        private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 194, 168)
            style = Paint.Style.FILL
            alpha = 200
        }
        private val killedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(198, 40, 40)
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }

        fun setStatus(text: String) {
            if (text == status) return
            val dirty = pillRect()
            status = text
            dirty.union(pillRect())
            invalidate(dirty)
        }

        fun setTarget(bounds: Bounds?) {
            // Deliberately draws nothing: taps must look human, no ring.
            target = bounds
        }

        private fun pillRect(): Rect {
            val textWidth = textPaint.measureText(status)
            val padH = 18f * density
            val pillWidth = textWidth + padH * 2
            val pillHeight = 36f * density
            val left = (width - pillWidth) / 2f
            val top = 40f * density
            return Rect(
                left.toInt(),
                top.toInt(),
                (left + pillWidth).toInt(),
                (top + pillHeight).toInt()
            )
        }

        private fun targetRect(): Rect? {
            val b = target ?: return null
            return Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Only an extremely small app logo in the top corner.
            // No pill, no ring, no words, nothing at the tap point.
            val size = 26f * density
            val x0 = width - size - 12f * density
            val y0 = 12f * density
            val k = size / 108f
            fun px(x: Float) = x0 + x * k
            fun py(y: Float) = y0 + y * k
            val path = Path().apply {
                moveTo(px(54f), py(18f))
                lineTo(px(88f), py(90f)); lineTo(px(72f), py(90f))
                lineTo(px(64f), py(72f)); lineTo(px(44f), py(72f))
                lineTo(px(36f), py(90f)); lineTo(px(20f), py(90f))
                close()
            }
            canvas.drawPath(path, logoPaint)
        }
    }

    companion object {
        private const val CHANNEL_ID = "aether_hud"
        private const val NOTIFICATION_ID = 2001

        @Volatile
        private var instance: HudOverlayService? = null

        @Volatile
        private var statusText: String = "AETHER-OS ready"

        @Volatile
        private var targetBounds: Bounds? = null

        val isRunning: Boolean
            get() = instance != null

        fun start(context: Context) {
            AuditLog.record(context, "HUD started")
            val intent = Intent(context, HudOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            AuditLog.record(context, "HUD stopped")
            context.stopService(Intent(context, HudOverlayService::class.java))
        }

        fun updateStatus(text: String) {
            statusText = text
            instance?.hudView?.setStatus(text)
        }

        fun showTarget(bounds: Bounds?) {
            targetBounds = bounds
            instance?.hudView?.setTarget(bounds)
        }
    }
}
