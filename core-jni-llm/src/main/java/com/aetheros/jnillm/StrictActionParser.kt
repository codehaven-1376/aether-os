package com.aetheros.jnillm

import com.aetheros.common.ActionContract
import com.aetheros.common.ActionPlan

/**
 * The only door LLM output may walk through before it can become an action.
 *
 * A plan is accepted only when all three hold:
 *  1. the JSON parses into an [ActionPlan] via [ActionContract.fromJson],
 *  2. [ActionContract.validate] reports no errors (schema, bounds sanity,
 *     expiry, protected packages, ...), and
 *  3. the model's own confidence is at least [MIN_CONFIDENCE].
 *
 * Anything else yields null plus a list of human-readable reasons. Streaming
 * partial JSON must never be handed here mid-generation for execution; parse
 * only the complete document, then re-check the pre-action gate before firing.
 */
object StrictActionParser {

    /** Plans below this confidence are refused, however well-formed. */
    const val MIN_CONFIDENCE: Double = 0.5

    /** Parse + validate [json]; the plan, or null if anything is off. */
    fun parse(json: String): ActionPlan? = parseWithErrors(json).first

    /**
     * Parse + validate [json], returning the plan (null on any failure) paired
     * with every error found. The error list is empty exactly when the plan
     * is non-null.
     */
    fun parseWithErrors(json: String): Pair<ActionPlan?, List<String>> {
        if (json.isBlank()) {
            return null to listOf("empty JSON document")
        }

        val plan: ActionPlan = try {
            ActionContract.fromJson(json)
        } catch (e: Exception) {
            return null to listOf("JSON parse failed: ${e.message ?: e.javaClass.simpleName}")
        } ?: return null to listOf("JSON did not contain a valid action plan")

        val errors = mutableListOf<String>()
        try {
            errors += ActionContract.validate(plan)
        } catch (e: Exception) {
            errors += "validation failed: ${e.message ?: e.javaClass.simpleName}"
        }

        val confidence = plan.confidence.toDouble()
        if (confidence.isNaN() || confidence < MIN_CONFIDENCE) {
            errors += "confidence $confidence is below minimum $MIN_CONFIDENCE"
        }

        return if (errors.isEmpty()) plan to emptyList() else null to errors
    }
}
