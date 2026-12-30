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
 * Fail-closed check run immediately before any identity route runs.
 *
 * A plan is allowed only if ALL of these hold:
 *  - kill switch not engaged (parameter or the live [KillSwitch]),
 *  - [ActionContract.validate] reports no contract errors,
 *  - neither the plan package nor the on-screen package is a protected zone
 *    (banking, billing, PIN/lock screens — see core-common ProtectedZones),
 *  - the identified target's label is not protected text
 *    (password / PIN / OTP style targets),
 *  - a snapshot exists, is for the same package as the plan, and is fresh (<= 5s),
 *  - confidence >= 0.5 for clicks / long-clicks,
 *  - click/long-click plans carry a real target identity (a plan has
 *    no coordinates at all — zero-coordinate law),
 *  - the caller verified the identity ([ActionPlan.verifiedIdentity]).
 *
 * BACK / HOME / RECENTS are untargeted global actions: identity and
 * confidence checks are skipped for them, but kill switch, contract,
 * protected-zone and snapshot freshness checks still apply.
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
            plan.gesture == GestureType.LONG_CLICK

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
            val identity = plan.targetIdentity
            if (identity == null || !identity.hasIdentity) {
                reasons.add("missing target identity for ${plan.gesture}")
            } else {
                val label = identity.label
                if (!label.isNullOrBlank() &&
                    ProtectedZones.isProtectedText(label)
                ) {
                    reasons.add("protected target text")
                }
                // The live node carrying this identity must not be a
                // protected target either (label may have changed).
                val liveLabel = snapshot?.root?.flatten()
                    ?.firstOrNull { node ->
                        (identity.viewId != null &&
                            node.viewId == identity.viewId) ||
                            (label != null &&
                                (node.text == label ||
                                    node.contentDescription == label))
                    }
                    ?.let { it.text ?: it.contentDescription }
                if (!liveLabel.isNullOrBlank() &&
                    ProtectedZones.isProtectedText(liveLabel)
                ) {
                    reasons.add("protected target text")
                }
            }
            if (!plan.verifiedIdentity) {
                reasons.add("identity not verified")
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
    }
}
