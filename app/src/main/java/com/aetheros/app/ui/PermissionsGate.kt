package com.aetheros.app.ui

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aetheros.reflex.AetherAccessibilityService

/** The four permissions the backend actually needs. Nothing more. */
enum class NeededPermission(val label: String) {
    ACCESSIBILITY("Accessibility"),
    OVERLAY("Overlay"),
    NOTIFICATIONS("Notifications"),
    MICROPHONE("Microphone"),
}

object PermissionChecks {

    fun missing(context: Context): List<NeededPermission> {
        val missing = mutableListOf<NeededPermission>()
        if (!accessibilityEnabled(context)) missing += NeededPermission.ACCESSIBILITY
        if (!Settings.canDrawOverlays(context)) missing += NeededPermission.OVERLAY
        if (!notificationsEnabled(context)) missing += NeededPermission.NOTIFICATIONS
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += NeededPermission.MICROPHONE
        }
        return missing
    }

    fun accessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(
            context.packageName,
            AetherAccessibilityService::class.java.name,
        ).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager?.areNotificationsEnabled() ?: true
    }

    fun runtimePermissionsFor(permission: NeededPermission): Array<String> =
        when (permission) {
            NeededPermission.MICROPHONE ->
                arrayOf(Manifest.permission.RECORD_AUDIO)
            NeededPermission.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    emptyArray()
                }
            else -> emptyArray()
        }

    fun settingsIntent(context: Context, permission: NeededPermission): Intent? =
        when (permission) {
            NeededPermission.ACCESSIBILITY ->
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            NeededPermission.OVERLAY -> Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
            NeededPermission.NOTIFICATIONS -> Intent(
                Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            ).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            NeededPermission.MICROPHONE -> null
        }
}

/**
 * First start: every needed permission, one Allow each. Later, if one was
 * turned off, only that one line comes back. Auto-advances the moment all
 * are granted; re-checked on every resume.
 */
@Composable
fun PermissionsGate(onAllGranted: () -> Unit) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }
    val activity = remember(context) { context.findActivity() }

    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshTick++ }

    val missing = remember(refreshTick) { PermissionChecks.missing(context) }
    if (missing.isEmpty()) {
        androidx.compose.runtime.LaunchedEffect(Unit) { onAllGranted() }
        return
    }

    val firstRun = remember {
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DONE, false)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        if (firstRun) {
            Text(
                "Permissions",
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
        missing.forEach { permission ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (firstRun) permission.label
                    else "${permission.label} band hai",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = {
                    val runtime = PermissionChecks.runtimePermissionsFor(permission)
                    val intent = PermissionChecks.settingsIntent(context, permission)
                    when {
                        runtime.isNotEmpty() -> runtimeLauncher.launch(runtime)
                        intent != null -> try {
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            // Settings screen unavailable; row stays, retryable.
                        }
                    }
                }) {
                    Text("Allow")
                }
            }
        }
    }
}

private const val PREFS = "aether_ui"
private const val KEY_DONE = "permissions_done"

fun markPermissionsDone(context: Context) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putBoolean(KEY_DONE, true).apply()
}
