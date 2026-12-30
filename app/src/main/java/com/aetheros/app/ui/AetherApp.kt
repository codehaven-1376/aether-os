package com.aetheros.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

private data class Tab(val label: String, val icon: ImageVector)

// Five tabs. Eight was crowded; related screens share a tab behind one
// segmented switch, so nothing is buried and nothing shouts.
private val TABS = listOf(
    Tab("Home", Icons.Filled.Home),
    Tab("Control", Icons.Filled.Tune),
    Tab("Voice", Icons.Filled.Mic),
    Tab("Sense", Icons.Filled.Sensors),
    Tab("AI", Icons.Filled.Hub),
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
                            selected = selectedTab == tab.label,
                            onClick = { selectedTab = tab.label },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        ) { padding ->
            val modifier = Modifier.padding(padding)
            when (selectedTab) {
                "Home" -> HomeScreen(modifier)
                "Control" -> Segmented(modifier, listOf("Reflex", "Graph")) { sub ->
                    if (sub == "Reflex") ReflexScreen() else GraphScreen()
                }
                "Voice" -> VoiceScreen(modifier)
                "Sense" -> Segmented(modifier, listOf("Vision", "Lab")) { sub ->
                    if (sub == "Vision") VisionScreen() else LabScreen()
                }
                else -> Segmented(modifier, listOf("Swarm", "Settings")) { sub ->
                    if (sub == "Swarm") SwarmScreen() else SettingsScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Segmented(
    modifier: Modifier,
    options: List<String>,
    content: @Composable (String) -> Unit,
) {
    var selected by remember(options) { mutableStateOf(options.first()) }
    Column(modifier) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            options.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = selected == option,
                    onClick = { selected = option },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = options.size,
                    ),
                ) { Text(option) }
            }
        }
        content(selected)
    }
}
