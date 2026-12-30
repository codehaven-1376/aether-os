package com.aetheros.common

/**
 * Owner's halal guardrails, locked in code. No runtime toggle can widen
 * these; a scoped exception for a single project is granted by the owner
 * in writing and recorded outside this object, never assumed.
 */
object HalalPolicy {

    const val MALE_VOICE_ONLY = true
    const val MUSIC_GENERATION_ALLOWED = false
    const val MUSIC_USE_ALLOWED = false
    const val LIVING_BEING_IMAGE_GENERATION_ALLOWED = false
    const val INVESTMENT_SCHEMES_ALLOWED = false

    fun describe(): String =
        "Male voice only. No music. No living-being image generation."
}
