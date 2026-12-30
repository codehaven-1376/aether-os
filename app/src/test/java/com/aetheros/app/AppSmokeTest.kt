package com.aetheros.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AppSmokeTest {

    @Test
    fun killSwitchActionIsStable() {
        // The notification STOP action and the manifest receiver must agree.
        assertEquals(
            "com.aetheros.app.ACTION_KILL_SWITCH",
            KillSwitchReceiver.ACTION_KILL_SWITCH
        )
    }
}
