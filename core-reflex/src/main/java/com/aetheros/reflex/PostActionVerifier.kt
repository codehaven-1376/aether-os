package com.aetheros.reflex

import com.aetheros.common.ActionPlan
import com.aetheros.common.PostconditionType

/** Outcome of [PostActionVerifier.verify], with a human-readable detail for the audit log. */
data class VerificationResult(
    val success: Boolean,
    val detail: String,
)

/**
 * Checks the plan's expected postcondition against the before/after snapshots.
 *
 * The Zobrist hash alone is never treated as proof for text/package postconditions:
 * each [PostconditionType] is checked against its own evidence (screen text,
 * package name, or hash), because a correct tap can leave the hash unchanged and
 * a clock tick can change a naive hash. (Our canonical hash already masks clocks,
 * but the postcondition is still the authority.)
 *
 * This verifier is a pure function of the two snapshots. Waiting for the UI to
 * settle (up to the postcondition timeout) and any bounded retry are the caller's
 * job: capture `after`, verify, and only re-plan if this returns failure.
 */
class PostActionVerifier {

    fun verify(
        plan: ActionPlan,
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): VerificationResult {
        val postcondition = plan.expectedPostcondition
        val expectedText = postcondition.expectedText?.trim()
        val expectedPackage = postcondition.expectedPackage?.trim()
        val hashChanged = before.zobristHash != after.zobristHash
        val packageChanged = before.packageName != after.packageName

        val result = when (postcondition.type) {
            PostconditionType.HASH_CHANGED ->
                if (hashChanged) {
                    VerificationResult(true, "screen hash changed")
                } else {
                    VerificationResult(false, "screen hash unchanged")
                }

            PostconditionType.ANY_CHANGE ->
                if (hashChanged || packageChanged || before.allText() != after.allText()) {
                    VerificationResult(true, "screen changed")
                } else {
                    VerificationResult(false, "no change detected")
                }

            PostconditionType.TEXT_PRESENT -> {
                if (expectedText.isNullOrEmpty()) {
                    VerificationResult(false, "TEXT_PRESENT without expectedText")
                } else if (after.allText().contains(expectedText, ignoreCase = true)) {
                    VerificationResult(true, "expected text present: '$expectedText'")
                } else {
                    VerificationResult(false, "expected text not found: '$expectedText'")
                }
            }

            PostconditionType.TEXT_ABSENT -> {
                if (expectedText.isNullOrEmpty()) {
                    VerificationResult(false, "TEXT_ABSENT without expectedText")
                } else if (!after.allText().contains(expectedText, ignoreCase = true)) {
                    VerificationResult(true, "text absent as expected: '$expectedText'")
                } else {
                    VerificationResult(false, "text still present: '$expectedText'")
                }
            }

            PostconditionType.NODE_GONE -> {
                if (expectedText.isNullOrEmpty()) {
                    VerificationResult(false, "NODE_GONE without expectedText")
                } else if (!after.allText().contains(expectedText, ignoreCase = true)) {
                    val wasPresent = before.allText().contains(expectedText, ignoreCase = true)
                    VerificationResult(
                        true,
                        if (wasPresent) {
                            "node gone: '$expectedText'"
                        } else {
                            "node already absent before action: '$expectedText'"
                        },
                    )
                } else {
                    VerificationResult(false, "node still present: '$expectedText'")
                }
            }

            PostconditionType.PACKAGE_CHANGED -> {
                when {
                    !packageChanged ->
                        VerificationResult(false, "package unchanged: ${after.packageName}")
                    !expectedPackage.isNullOrEmpty() && after.packageName != expectedPackage ->
                        VerificationResult(
                            false,
                            "package changed to ${after.packageName}, expected $expectedPackage",
                        )
                    else ->
                        VerificationResult(
                            true,
                            "package changed: ${before.packageName} -> ${after.packageName}",
                        )
                }
            }

            PostconditionType.PACKAGE_EQUALS -> {
                if (expectedPackage.isNullOrEmpty()) {
                    VerificationResult(false, "PACKAGE_EQUALS without expectedPackage")
                } else if (after.packageName == expectedPackage) {
                    VerificationResult(true, "package is $expectedPackage")
                } else {
                    VerificationResult(
                        false,
                        "package is ${after.packageName}, expected $expectedPackage",
                    )
                }
            }

            else -> {
                // Unknown/future postcondition type: fall back to the strongest
                // evidence the plan actually carries, never to blind success.
                when {
                    !expectedPackage.isNullOrEmpty() ->
                        if (after.packageName == expectedPackage) {
                            VerificationResult(true, "package is $expectedPackage")
                        } else {
                            VerificationResult(
                                false,
                                "package is ${after.packageName}, expected $expectedPackage",
                            )
                        }
                    !expectedText.isNullOrEmpty() ->
                        if (after.allText().contains(expectedText, ignoreCase = true)) {
                            VerificationResult(true, "expected text present: '$expectedText'")
                        } else {
                            VerificationResult(false, "expected text not found: '$expectedText'")
                        }
                    hashChanged -> VerificationResult(true, "screen hash changed")
                    else -> VerificationResult(false, "no postcondition evidence of change")
                }
            }
        }
        ReflexAudit.event(
            if (result.success) "verify.success" else "verify.failure",
            "request=${plan.requestId} postcondition=${postcondition.type} " +
                "package=${after.packageName} detail=${result.detail}",
        )
        return result
    }
}
