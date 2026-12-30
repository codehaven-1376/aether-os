package com.aetheros.app.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.aetheros.app.chat.ChatStore
import com.aetheros.app.chat.CommandRouter
import com.aetheros.app.hud.HudOverlayService

/**
 * The whole visible app, per the owner's final cut: permissions gate
 * (until granted), chats list, chat, voice call. Everything else —
 * reflex, graph, vision, lab, swarm, logs — is backend only.
 */
sealed interface Destination {
    data object Gate : Destination
    data object Chats : Destination
    data class Chat(val chatId: String) : Destination
    data class VoiceCall(val chatId: String) : Destination
}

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
    onError = Color(0xFF2B0000),
)

@Composable
fun AetherApp() {
    MaterialTheme(colorScheme = AetherColors) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            val context = LocalContext.current
            val store = remember { ChatStore(context) }
            val router = remember { CommandRouter(context) }
            var destination by remember {
                mutableStateOf<Destination>(
                    if (PermissionChecks.missing(context).isEmpty()) {
                        Destination.Chats
                    } else {
                        Destination.Gate
                    },
                )
            }

            // Backend HUD (extremely small app logo in corner only, acting human-like, notification STOP)
            // starts once overlay is allowed; it is not a screen.
            LaunchedEffect(destination) {
                if (destination != Destination.Gate) {
                    HudOverlayService.start(context)
                }
            }

            when (val current = destination) {
                Destination.Gate -> PermissionsGate(
                    onAllGranted = {
                        markPermissionsDone(context)
                        destination = Destination.Chats
                    },
                )
                Destination.Chats -> ChatsScreen(
                    store = store,
                    onOpenChat = { destination = Destination.Chat(it) },
                    onVoiceCall = { chatId ->
                        destination = Destination.VoiceCall(chatId)
                    },
                )
                is Destination.Chat -> ChatScreen(
                    store = store,
                    router = router,
                    chatId = current.chatId,
                    onBack = { destination = Destination.Chats },
                    onVoiceCall = {
                        destination = Destination.VoiceCall(current.chatId)
                    },
                )
                is Destination.VoiceCall -> VoiceCallScreen(
                    store = store,
                    router = router,
                    chatId = current.chatId,
                    onEnd = { destination = Destination.Chat(current.chatId) },
                )
            }
        }
    }
}

fun Context.findActivity(): ComponentActivity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return current as? ComponentActivity
}
