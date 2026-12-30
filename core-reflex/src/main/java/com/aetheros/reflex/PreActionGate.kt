package com.aetheros.reflex

import com.aetheros.common.ActionContract
import com.aetheros.common.ActionPlan
import com.aetheros.common.GestureType
import com.aetheros.common.ProtectedZones

/** Outcome of [PreActionGate.evaluate]: allowed, or every reason it was blocked. */
data class GateDecision(
    val allowed: Boolean,
    val reasons: List<String>,
)

/**
 * Fail-closed check run immediately before any gesture is dispatched.
 *
 * A plan is allowed only if ALL of these hold:
 *  - kill switch not engaged (parameter or the live [KillSwitch]),
 *  - [ActionContract.validate] reports no contract errors,
 *  - neither the plan package nor the on-screen package is a protected zone
 *    (banking, billing, PIN/lock screens — see core-common ProtectedZones),
 *  - the text of the node under the target bounds is not protected text
 *    (password / PIN / OTP style targets),
 *  - a snapshot exists, is for the same package as the plan, and is fresh (<= 5s),
 *  - confidence >= 0.5 for clicks / long-clicks,
 *  - target bounds are present, positive, and screen-sized (not huge) for
 *    targeted gestures,
 *  - the caller verified the pre-action bounds ([ActionPlan.verifiedPreBounds]).
 *
 * BACK / HOME are untargeted: bounds, confidence and verified-bounds checks are
 * skipped for them, but kill switch, contract, protected-zone and snapshot
 * freshness checks still apply.
 */
class PreActionGate {

    fun evaluate(
        plan: ActionPlan,
        snapshot: ScreenSnapshot?,
        killSwitchEngaged: Boolean,
    ): GateDecision {
        val reasons = mutableListOf<String>()

        if (killSwitchEngaged || KillSwitch.isEngaged()) {
            reasons.add("kill switch engaged")
        }

        ActionContract.validate(plan).forEach { error ->
            reasons.add("contract: $error")
        }

        if (ProtectedZones.isProtectedPackage(plan.packageName)) {
            reasons.add("protected package: ${plan.packageName}")
        }
        if (snapshot != null && ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            reasons.add("protected package on screen: ${snapshot.packageName}")
        }

        val targeted = plan.gesture == GestureType.CLICK ||
            plan.gesture == GestureType.LONG_CLICK ||
            plan.gesture == GestureType.SWIPE_UP ||
            plan.gesture == GestureType.SWIPE_DOWN

        if (snapshot == null) {
            reasons.add("no screen snapshot")
        } else {
            if (snapshot.packageName != plan.packageName) {
                reasons.add(
                    "snapshot package mismatch: plan=${plan.packageName} " +
                        "screen=${snapshot.packageName}"
                )
            }
            val ageMs = System.currentTimeMillis() - snapshot.timestampMs
            if (ageMs > MAX_SNAPSHOT_AGE_MS) {
                reasons.add("stale snapshot: ${ageMs}ms old (max ${MAX_SNAPSHOT_AGE_MS}ms)")
            }
        }

        if ((plan.gesture == GestureType.CLICK || plan.gesture == GestureType.LONG_CLICK) &&
            plan.confidence < MIN_CLICK_CONFIDENCE
        ) {
            reasons.add("confidence ${plan.confidence} below $MIN_CLICK_CONFIDENCE for click")
        }

        if (targeted) {
            val bounds = plan.targetBounds
            if (bounds == null) {
                reasons.add("missing target bounds for ${plan.gesture}")
            } else {
                if (!bounds.isValid || bounds.width <= 0 || bounds.height <= 0) {
                    reasons.add("invalid target bounds: $bounds")
                }
                if (bounds.width > MAX_BOUNDS_PX || bounds.height > MAX_BOUNDS_PX) {
                    reasons.add("target bounds implausibly large: $bounds")
                }
                if (bounds.centerX < 0 || bounds.centerY < 0 ||
                    bounds.centerX > MAX_BOUNDS_PX || bounds.centerY > MAX_BOUNDS_PX
                ) {
                    reasons.add("target center off-screen: $bounds")
                }
                // Protected-text check on the node actually under the target.
                val targetText = snapshot?.root?.let { root ->
                    root.flatten()
                        .filter {
                            bounds.centerX in it.bounds.left..it.bounds.right &&
                                bounds.centerY in it.bounds.top..it.bounds.bottom
                        }
                        .minByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
                        ?.let { node -> node.text ?: node.contentDescription }
                }
                if (!targetText.isNullOrBlank() && ProtectedZones.isProtectedText(targetText)) {
                    reasons.add("protected target text")
                }
            }
            if (!plan.verifiedPreBounds) {
                reasons.add("pre-action bounds not verified")
            }
        }

        val decision = GateDecision(allowed = reasons.isEmpty(), reasons = reasons)
        ReflexAudit.event(
            if (decision.allowed) "gate.allowed" else "gate.blocked",
            "request=${plan.requestId} gesture=${plan.gesture} package=${plan.packageName} " +
                "source=${plan.source} reasons=${reasons.joinToString("; ")}",
        )
        return decision
    }

    companion object {
        const val MAX_SNAPSHOT_AGE_MS = 5_000L
        const val MIN_CLICK_CONFIDENCE = 0.5
        const val MAX_BOUNDS_PX = 10_000
    }
}
