package com.aetheros.reflex

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aetheros.common.ActionPlan
import com.aetheros.common.Bounds
import com.aetheros.common.GestureType
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The reflex layer's hands and eyes.
 *
 * Maintains the latest [ScreenSnapshot] of the active window (throttled to one
 * capture per 50ms) and executes [ActionPlan]s only after [PreActionGate] allows
 * them. All automation entry points are on the companion so other modules never
 * hold the service instance directly.
 *
 * Kill switch, layer 3 of 3: pressing Volume Down while automation has run a plan
 * in the last [AUTOMATION_ACTIVE_WINDOW_MS] engages [KillSwitch]. The key event is
 * NOT consumed (onKeyEvent returns false), so the volume still changes normally —
 * the press is a panic signal, not a remapped button. Reset is explicit, from the
 * HUD panic button / notification, never automatic.
 */
class AetherAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastSnapshot: ScreenSnapshot? = null

    @Volatile
    private var lastCaptureMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        captureSnapshot()?.let { lastSnapshot = it }
        ReflexAudit.event("service.connected", "accessibility service connected")
        Log.i(TAG, "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastCaptureMs < CAPTURE_THROTTLE_MS) return
        captureSnapshot()?.let { lastSnapshot = it }
    }

    override fun onInterrupt() {
        Log.w(TAG, "interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            System.currentTimeMillis() - lastAutomationMs < AUTOMATION_ACTIVE_WINDOW_MS
        ) {
            KillSwitch.engage()
            ReflexAudit.event("kill_switch.volume_down", "engaged via volume-down during automation")
            Log.w(TAG, "kill switch engaged via volume-down")
        }
        // Never consume: volume keys keep their normal function.
        return false
    }

    /**
     * Captures a fresh snapshot of the active window, or null if there is none.
     *
     * Node conversion is capped at [MAX_DEPTH] levels and [MAX_NODES] nodes so a
     * pathological tree can never stall the reflex path. NodeInfo objects are
     * deliberately not recycled: recycle() is deprecated/no-op on API 33+, and on
     * older versions not recycling is safe (the pool just misses a reuse), whereas
     * recycling a node still referenced by the conversion would be a
     * use-after-recycle bug. The root from rootInActiveWindow is never recycled.
     */
    internal fun captureSnapshot(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        lastCaptureMs = System.currentTimeMillis()
        val counter = intArrayOf(0)
        val tree = convertNode(root, depth = 0, counter = counter)
        val snapshot = ScreenSnapshot(
            packageName = root.packageName?.toString() ?: "",
            timestampMs = System.currentTimeMillis(),
            root = tree,
            zobristHash = ZobristHasher.hash(tree),
            nodeCount = counter[0],
        )
        lastSnapshot = snapshot
        return snapshot
    }

    private fun convertNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
    ): UiNodeSnapshot? {
        if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return null
        counter[0]++

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val children = ArrayList<UiNodeSnapshot>()
        for (i in 0 until node.childCount) {
            if (counter[0] >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            convertNode(child, depth + 1, counter)?.let { children.add(it) }
        }

        return UiNodeSnapshot(
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            className = node.className?.toString(),
            viewId = node.viewIdResourceName,
            bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
            clickable = node.isClickable,
            visible = node.isVisibleToUser,
            enabled = node.isEnabled,
            children = children,
        )
    }

    /**
     * L2 of the Smart Eye: one screenshot of the current display via
     * AccessibilityService.takeScreenshot (API 30+; null below that, on
     * failure, or on protected content the system refuses to capture).
     * Returns a software ARGB_8888 bitmap safe for OCR; the hardware
     * buffer is always closed. Honest null, never a fabricated frame.
     */
    internal suspend fun takeScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (KillSwitch.isEngaged()) return null
        val executor = Executors.newSingleThreadExecutor()
        try {
            return suspendCancellableCoroutine { continuation ->
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    executor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            val bitmap = try {
                                val hardware = Bitmap.wrapHardwareBuffer(
                                    result.hardwareBuffer,
                                    result.colorSpace,
                                )
                                hardware?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (e: Exception) {
                                null
                            } finally {
                                try { result.hardwareBuffer.close() } catch (e: Exception) { }
                            }
                            if (continuation.isActive) continuation.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "screenshot failed code=$errorCode")
                            if (continuation.isActive) continuation.resume(null)
                        }
                    },
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "screenshot error: ${e.message}")
            return null
        } finally {
            executor.shutdown()
        }
    }

    private fun executePlan(plan: ActionPlan): Boolean {
        // Kill switch first, before any snapshot or gesture work: while engaged,
        // no plan executes, whatever its source or confidence. (PreActionGate and
        // GestureEngine re-check independently — defense in depth.)
        if (KillSwitch.isEngaged()) {
            ReflexAudit.event(
                "plan.blocked",
                "request=${plan.requestId} gesture=${plan.gesture} " +
                    "package=${plan.packageName} reason=kill switch engaged",
            )
            Log.w(TAG, "plan ${plan.requestId} blocked: kill switch engaged")
            return false
        }
        val snapshot = captureSnapshot() ?: lastSnapshot
        val decision = PreActionGate().evaluate(plan, snapshot, KillSwitch.isEngaged())
        if (!decision.allowed) {
            ReflexAudit.event(
                "plan.blocked",
                "request=${plan.requestId} gesture=${plan.gesture} " +
                    "package=${plan.packageName} reasons=${decision.reasons.joinToString("; ")}",
            )
            Log.w(TAG, "plan ${plan.requestId} blocked: ${decision.reasons.joinToString()}")
            return false
        }
        lastAutomationMs = System.currentTimeMillis()
        val dispatched = when (plan.gesture) {
            GestureType.CLICK ->
                plan.targetBounds?.let { GestureEngine.click(this, it) } ?: false
            GestureType.LONG_CLICK ->
                plan.targetBounds?.let { GestureEngine.longClick(this, it) } ?: false
            GestureType.SWIPE_UP -> swipeVertical(plan, snapshot, up = true)
            GestureType.SWIPE_DOWN -> swipeVertical(plan, snapshot, up = false)
            GestureType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            GestureType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            else -> {
                Log.w(TAG, "unsupported gesture ${plan.gesture}")
                false
            }
        }
        ReflexAudit.event(
            if (dispatched) "plan.dispatched" else "plan.dispatch_failed",
            "request=${plan.requestId} gesture=${plan.gesture} package=${plan.packageName}",
        )
        return dispatched
    }

    private fun swipeVertical(plan: ActionPlan, snapshot: ScreenSnapshot?, up: Boolean): Boolean {
        val rootBounds = snapshot?.root?.bounds
        val centerX = plan.targetBounds?.centerX?.toFloat()
            ?: rootBounds?.centerX?.toFloat()
            ?: (resources.displayMetrics.widthPixels / 2f)
        val centerY = plan.targetBounds?.centerY?.toFloat()
            ?: rootBounds?.centerY?.toFloat()
            ?: (resources.displayMetrics.heightPixels / 2f)
        val screenHeight = rootBounds?.height?.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels
        val distance = screenHeight * 0.4f
        val startY = if (up) centerY + distance / 2f else centerY - distance / 2f
        val endY = if (up) centerY - distance / 2f else centerY + distance / 2f
        return GestureEngine.swipe(this, centerX, startY, centerX, endY)
    }

    companion object {
        private const val TAG = "AetherReflex"
        private const val CAPTURE_THROTTLE_MS = 50L
        private const val MAX_DEPTH = 25
        private const val MAX_NODES = 800
        private const val AUTOMATION_ACTIVE_WINDOW_MS = 30_000L

        @Volatile
        var instance: AetherAccessibilityService? = null
            private set

        @Volatile
        private var lastAutomationMs: Long = 0L

        /** Fresh snapshot if the service is running, else the last captured one / null. */
        fun currentSnapshot(): ScreenSnapshot? {
            val service = instance ?: return null
            return service.captureSnapshot() ?: service.lastSnapshot
        }

        /** Smart Eye L2 screenshot, or null when unavailable/protected. */
        suspend fun takeScreenshotBitmap(): Bitmap? =
            instance?.takeScreenshotBitmap()

        /**
         * Gate-checks and executes [plan]. Returns false if the service is not
         * running, the gate blocks the plan, or dispatch is refused. A true result
         * means dispatch was accepted; verify the effect with [PostActionVerifier].
         */
        fun performPlan(plan: ActionPlan): Boolean {
            val service = instance
            if (service == null) {
                ReflexAudit.event(
                    "plan.blocked",
                    "request=${plan.requestId} gesture=${plan.gesture} " +
                        "package=${plan.packageName} reason=service not running",
                )
                return false
            }
            return service.executePlan(plan)
        }

        /**
         * Captures the current screen as the "after" snapshot and verifies
         * [plan]'s postcondition against [before]. The caller owns settle timing
         * (wait up to the postcondition timeout, then call this; retry is a fresh
         * plan through the gate, never a blind re-tap). Result is audit-logged by
         * [PostActionVerifier].
         */
        fun verifyPlan(plan: ActionPlan, before: ScreenSnapshot): VerificationResult {
            val after = currentSnapshot()
                ?: return VerificationResult(false, "no after snapshot: service not running")
                    .also {
                        ReflexAudit.event(
                            "verify.failure",
                            "request=${plan.requestId} detail=${it.detail}",
                        )
                    }
            return PostActionVerifier().verify(plan, before, after)
        }

        /**
         * Global Back. Deliberately allowed even while the kill switch is engaged:
         * Back/Home are exit actions, the safe direction. Targeted gestures and
         * plans remain blocked.
         */
        fun performBack(): Boolean {
            val done = instance?.performGlobalAction(GLOBAL_ACTION_BACK) ?: false
            ReflexAudit.event("global.back", "dispatched=$done")
            return done
        }

        /** Global Home; see [performBack] for the kill-switch rationale. */
        fun performHome(): Boolean {
            val done = instance?.performGlobalAction(GLOBAL_ACTION_HOME) ?: false
            ReflexAudit.event("global.home", "dispatched=$done")
            return done
        }
    }
}
