package com.aetheros.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

private val TABS = listOf(
    "Home", "Reflex", "Graph", "Voice", "Vision", "Lab", "Swarm", "Settings"
)

// Dark elegant theme, one accent.
private val AetherColors = darkColorScheme(
    primary = Color(0xFF00C2A8),
    onPrimary = Color(0xFF04211C),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE8EEF2),
    surface = Color(0xFF12181F),
    onSurface = Color(0xFFE8EEF2),
    surfaceVariant = Color(0xFF1A222B),
    onSurfaceVariant = Color(0xFF9FB0BC),
    outline = Color(0xFF2A3540),
    error = Color(0xFFFF5252),
    onError = Color(0xFF2B0000)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AetherApp() {
    MaterialTheme(colorScheme = AetherColors) {
        var selectedTab by remember { mutableStateOf("Home") }
        Scaffold(
            topBar = { TopAppBar(title = { Text("AETHER-OS") }) },
            bottomBar = {
                NavigationBar {
                    TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            icon = { Text(tab.take(1)) },
                            label = { Text(tab) }
                        )
                    }
                }
            }
        ) { padding ->
            val modifier = Modifier.padding(padding)
            when (selectedTab) {
                "Home" -> HomeScreen(modifier)
                "Reflex" -> ReflexScreen(modifier)
                "Graph" -> GraphScreen(modifier)
                "Voice" -> VoiceScreen(modifier)
                "Vision" -> VisionScreen(modifier)
                "Lab" -> LabScreen(modifier)
                "Swarm" -> SwarmScreen(modifier)
                else -> SettingsScreen(modifier)
            }
        }
    }
}
