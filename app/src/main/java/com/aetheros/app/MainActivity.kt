package com.aetheros.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.aetheros.app.ui.AetherApp

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Thermal/battery governor for the worker mesh + byte budgets.
        ThermalGuard.start(this)
        // Permissions are asked by the in-app gate on first start.
        setContent {
            AetherApp()
        }
    }
}
