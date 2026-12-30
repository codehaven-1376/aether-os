package com.aetheros.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import com.aetheros.vision.ImageQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single-frame visual-QC capture. Started only after fresh user consent via
 * [MediaProjectionActivity]; captures exactly one frame, computes
 * [ImageQuality] metrics on its pixels, publishes a text summary to
 * [lastResult], then stops itself. Android 14 order is honoured:
 * startForeground(mediaProjection) runs before getMediaProjection().
 */
class MediaProjectionService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var captured = false

    @Volatile
    private var cleaning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startAsForeground()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode == 0 || data == null) {
            reportResult("Consent data missing")
            stopSelf()
            return START_NOT_STICKY
        }

        thread = HandlerThread("aether-projection").apply { start() }
        handler = Handler(thread!!.looper)

        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = manager.getMediaProjection(resultCode, data)
        projection = mediaProjection
        // Callback must be registered before createVirtualDisplay (API 34+).
        mediaProjection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    cleanup()
                }
            },
            handler
        )

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            onFrameAvailable(r, width, height)
        }, handler)

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "AETHER-OS QC",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        // Safety net: never linger if no frame arrives.
        handler?.postDelayed({
            if (!captured) {
                reportResult("No frame received")
                cleanup()
                stopSelf()
            }
        }, 6_000L)

        return START_NOT_STICKY
    }

    private fun onFrameAvailable(reader: ImageReader, width: Int, height: Int) {
        if (captured) return
        val image: Image = reader.acquireLatestImage() ?: return
        captured = true
        try {
            val pixels = imageToPixels(image, width, height)
            val metrics = ImageQuality.analyze(pixels, width, height)
            val score = ImageQuality.aestheticScore(metrics)
            reportResult(
                "Size: ${width} x $height\n" +
                    "Sharpness: ${"%.1f".format(metrics.sharpness)}\n" +
                    "Brightness: ${"%.1f".format(metrics.brightness)}\n" +
                    "Contrast: ${"%.1f".format(metrics.contrast)}\n" +
                    "Score: ${"%.3f".format(score)}"
            )
        } catch (e: Exception) {
            reportResult("Frame analysis failed")
        } finally {
            image.close()
            cleanup()
            stopSelf()
        }
    }

    /** RGBA_8888 plane to packed ARGB IntArray, honouring row padding. */
    private fun imageToPixels(image: Image, width: Int, height: Int): IntArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val pixels = IntArray(width * height)
        val rowBytes = ByteArray(rowStride)
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            val toRead = minOf(rowStride, buffer.remaining())
            buffer.get(rowBytes, 0, toRead)
            for (x in 0 until width) {
                val offset = x * pixelStride
                if (offset + 3 >= rowBytes.size) break
                val r = rowBytes[offset].toInt() and 0xFF
                val g = rowBytes[offset + 1].toInt() and 0xFF
                val b = rowBytes[offset + 2].toInt() and 0xFF
                val a = rowBytes[offset + 3].toInt() and 0xFF
                pixels[y * width + x] =
                    (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return pixels
    }

    private fun cleanup() {
        // projection.stop() can re-enter via Callback.onStop; guard recursion.
        if (cleaning) return
        cleaning = true
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            // Already released.
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        imageReader = null
        try {
            projection?.stop()
        } catch (e: Exception) {
            // Already stopped.
        }
        projection = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "AETHER-OS screen QC",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Single-frame screen quality capture"
                }
            )
        }
    }

    private fun startAsForeground() {
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AETHER-OS capturing one frame")
            .setContentText("Single-frame visual QC. Stops automatically.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"

        private const val CHANNEL_ID = "aether_projection"
        private const val NOTIFICATION_ID = 2002

        private val _lastResult = MutableStateFlow("No frame captured yet")
        val lastResult: StateFlow<String> = _lastResult.asStateFlow()

        fun reportResult(text: String) {
            _lastResult.value = text
        }
    }
}
