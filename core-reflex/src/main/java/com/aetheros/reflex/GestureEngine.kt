package com.aetheros.reflex

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.aetheros.common.Bounds
import kotlin.math.hypot

/**
 * Dispatches synthetic gestures through an [AccessibilityService].
 *
 * Every entry point refuses while [KillSwitch] is engaged. Return value is the
 * platform's dispatch result: true means the gesture was accepted for dispatch,
 * not that the target app reacted — that is [PostActionVerifier]'s job.
 */
object GestureEngine {

    private const val CLICK_DURATION_MS = 60L
    private const val LONG_CLICK_DURATION_MS = 600L

    /**
     * Points along a cubic Bezier from (startX, startY) to (endX, endY), inclusive
     * of both endpoints ([steps] segments, steps + 1 points). Both control points
     * are offset perpendicular to the straight line, giving the slight arc of a
     * human finger swipe instead of a robotic straight line. Pure function.
     */
    fun bezierPoints(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        steps: Int = 24,
    ): List<Pair<Float, Float>> {
        val segments = steps.coerceAtLeast(1)
        val dx = endX - startX
        val dy = endY - startY
        val distance = hypot(dx, dy)
        // Perpendicular unit vector; degenerate zero-length swipe stays a point.
        val normalX = if (distance > 0f) -dy / distance else 0f
        val normalY = if (distance > 0f) dx / distance else 0f
        val offset = distance * 0.15f
        val c1x = startX + dx / 3f + normalX * offset
        val c1y = startY + dy / 3f + normalY * offset
        val c2x = startX + dx * 2f / 3f + normalX * offset
        val c2y = startY + dy * 2f / 3f + normalY * offset

        return (0..segments).map { i ->
            val t = i.toFloat() / segments
            val u = 1f - t
            val x = u * u * u * startX + 3f * u * u * t * c1x +
                3f * u * t * t * c2x + t * t * t * endX
            val y = u * u * u * startY + 3f * u * u * t * c1y +
                3f * u * t * t * c2y + t * t * t * endY
            // Pin endpoints exactly; floating point at t=0/1 is already exact,
            // but make the contract explicit for callers and tests.
            when (i) {
                0 -> startX to startY
                segments -> endX to endY
                else -> x to y
            }
        }
    }

    /** Tap at the center of [bounds]. */
    fun click(service: AccessibilityService, bounds: Bounds): Boolean =
        tap(service, bounds, CLICK_DURATION_MS, "click")

    /** Long-press at the center of [bounds]. */
    fun longClick(service: AccessibilityService, bounds: Bounds): Boolean =
        tap(service, bounds, LONG_CLICK_DURATION_MS, "long_click")

    /** Curved swipe from (startX, startY) to (endX, endY) over [durationMs]. */
    fun swipe(
        service: AccessibilityService,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 300,
    ): Boolean {
        if (KillSwitch.isEngaged()) {
            ReflexAudit.event("gesture.refused", "swipe refused: kill switch engaged")
            return false
        }
        val points = bezierPoints(startX, startY, endX, endY)
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (point in points.drop(1)) {
                lineTo(point.first, point.second)
            }
        }
        val dispatched = dispatch(service, path, durationMs.coerceAtLeast(1))
        ReflexAudit.event(
            if (dispatched) "gesture.dispatched" else "gesture.dispatch_failed",
            "swipe (${startX.toInt()},${startY.toInt()})->(${endX.toInt()},${endY.toInt()}) " +
                "durationMs=$durationMs",
        )
        return dispatched
    }

    private fun tap(
        service: AccessibilityService,
        bounds: Bounds,
        durationMs: Long,
        label: String,
    ): Boolean {
        if (KillSwitch.isEngaged()) {
            ReflexAudit.event("gesture.refused", "$label refused: kill switch engaged")
            return false
        }
        if (!bounds.isValid || bounds.width <= 0 || bounds.height <= 0) {
            ReflexAudit.event("gesture.refused", "$label refused: invalid bounds $bounds")
            return false
        }
        val path = Path().apply {
            moveTo(bounds.centerX.toFloat(), bounds.centerY.toFloat())
            // A zero-length path can be rejected on some OEM builds; nudge 1px.
            lineTo(bounds.centerX.toFloat() + 1f, bounds.centerY.toFloat() + 1f)
        }
        val dispatched = dispatch(service, path, durationMs)
        ReflexAudit.event(
            if (dispatched) "gesture.dispatched" else "gesture.dispatch_failed",
            "$label center=(${bounds.centerX},${bounds.centerY}) durationMs=$durationMs",
        )
        return dispatched
    }

    private fun dispatch(service: AccessibilityService, path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }
}
