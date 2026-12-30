package com.aetheros.reflex

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The automation kill switch: one of the three stop layers (floating panic button,
 * notification action, volume key — see AetherAccessibilityService.onKeyEvent).
 *
 * While engaged, [PreActionGate] rejects every plan and [GestureEngine] refuses to
 * dispatch, so no pending or newly planned gesture can execute. Engaging is
 * immediate and synchronous; resetting is an explicit user action in the HUD.
 */
object KillSwitch {

    private val _engaged = MutableStateFlow(false)

    /** Observable engaged state for the HUD status pill / panic button. */
    val engaged: StateFlow<Boolean> = _engaged.asStateFlow()

    fun engage() {
        if (!_engaged.value) {
            _engaged.value = true
            ReflexAudit.event("kill_switch.engaged", "automation blocked until explicit reset")
        }
    }

    fun reset() {
        if (_engaged.value) {
            _engaged.value = false
            ReflexAudit.event("kill_switch.reset", "automation re-enabled by explicit reset")
        }
    }

    fun isEngaged(): Boolean = _engaged.value
}
