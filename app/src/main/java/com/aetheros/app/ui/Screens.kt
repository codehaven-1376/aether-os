package com.aetheros.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.aetheros.app.AuditLog
import com.aetheros.app.MediaProjectionActivity
import com.aetheros.app.MediaProjectionService
import com.aetheros.app.WebViewActivity
import com.aetheros.app.hud.HudOverlayService
import com.aetheros.common.HalalPolicy
import com.aetheros.graph.UiGraphRepository
import com.aetheros.jnillm.ModelPoolManager
import com.aetheros.jnillm.NativeBridge
import com.aetheros.lab.CapabilityProbe
import com.aetheros.lab.Fft
import com.aetheros.lab.SensorLab
import com.aetheros.lab.UltrasonicChirp
import com.aetheros.reflex.AetherAccessibilityService
import com.aetheros.reflex.KillSwitch
import com.aetheros.swarm.RateLimitQueue
import com.aetheros.swarm.SwarmClient
import com.aetheros.swarm.SwarmProvider
import com.aetheros.swarm.SwarmRequest
import com.aetheros.vision.ImageQuality
import com.aetheros.voice.AsrController
import com.aetheros.voice.KeywordIntentPrefetch
import com.aetheros.voice.UnavailableSpeakerVerifier
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------------------
// Shared building blocks: one column, rows, 56dp targets, no card mazes.
// ---------------------------------------------------------------------------

@Composable
private fun ScreenColumn(
    modifier: Modifier,
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

/** The one filled primary action on a screen. */
@Composable
private fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    ) { Text(text, style = MaterialTheme.typography.titleMedium) }
}

@Composable
private fun SecondaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    ) { Text(text, style = MaterialTheme.typography.titleMedium) }
}

@Composable
private fun AuditList(entries: List<String>) {
    if (entries.isEmpty()) {
        Text("No events yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            entries.forEach { entry ->
                Text(entry, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Home — primary action: PANIC STOP
// ---------------------------------------------------------------------------

@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val killEngaged by KillSwitch.engaged.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    val accessibilityOn = remember(refresh) { AetherAccessibilityService.instance != null }
    val overlayAllowed = remember(refresh) { Settings.canDrawOverlays(context) }
    val hudRunning = remember(refresh) { HudOverlayService.isRunning }
    val notificationsOn = remember(refresh) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val audit = remember(refresh, killEngaged) { AuditLog.recent(context, 5) }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AuditLog.record(context, "Notifications ${if (granted) "allowed" else "denied"}")
        refresh++
    }

    ScreenColumn(modifier, "Home") {
        StatusRow("Reflex", if (accessibilityOn) "On" else "Off")
        StatusRow("Kill switch", if (killEngaged) "Engaged" else "Ready")
        StatusRow("Overlay", if (overlayAllowed) "Allowed" else "Not allowed")
        StatusRow("HUD", if (hudRunning) "Running" else "Stopped")
        StatusRow("Notifications", if (notificationsOn) "Allowed" else "Not allowed")

        Button(
            onClick = {
                KillSwitch.engage()
                HudOverlayService.updateStatus("KILLED - automation locked")
                AuditLog.record(context, "Kill switch engaged (Home)")
                context.getSystemService(Vibrator::class.java)?.vibrate(
                    VibrationEffect.createOneShot(200L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
                refresh++
            },
            enabled = !killEngaged,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
        ) { Text("PANIC STOP", style = MaterialTheme.typography.titleLarge) }
        if (killEngaged) {
            SecondaryButton("Reset kill switch") {
                KillSwitch.reset()
                HudOverlayService.updateStatus("AETHER-OS ready")
                AuditLog.record(context, "Kill switch reset")
                refresh++
            }
        }

        SectionTitle("Setup")
        if (!accessibilityOn) {
            SecondaryButton("Enable reflex") {
                try {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) {
                    Toast.makeText(context, "Settings unavailable", Toast.LENGTH_LONG).show()
                }
            }
        }
        if (!overlayAllowed) {
            SecondaryButton("Allow overlay") {
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + context.packageName)
                        )
                    )
                } catch (e: Exception) {
                    Toast.makeText(context, "Settings unavailable", Toast.LENGTH_LONG).show()
                }
            }
        }
        if (!notificationsOn) {
            SecondaryButton("Allow notifications") {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (hudRunning) {
            SecondaryButton("Stop HUD") {
                HudOverlayService.stop(context)
                refresh++
            }
        } else {
            SecondaryButton("Start HUD", enabled = overlayAllowed) {
                HudOverlayService.start(context)
                HudOverlayService.updateStatus("AETHER-OS ready")
                refresh++
            }
        }
        SecondaryButton("Refresh") { refresh++ }

        SectionTitle("Recent activity")
        AuditList(audit)
    }
}

// ---------------------------------------------------------------------------
// Reflex — primary action: Refresh snapshot
// ---------------------------------------------------------------------------

@Composable
fun ReflexScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val killEngaged by KillSwitch.engaged.collectAsState()
    var snapshotText by remember { mutableStateOf("Not read yet") }
    var actionText by remember { mutableStateOf("") }

    ScreenColumn(modifier, "Reflex") {
        StatusRow("Service", if (AetherAccessibilityService.instance != null) "On" else "Off")
        StatusRow("Kill switch", if (killEngaged) "Engaged" else "Ready")
        StatusRow("Protected apps", "Blocked")
        Text(snapshotText, style = MaterialTheme.typography.bodyLarge)

        PrimaryButton("Refresh snapshot") {
            val service = AetherAccessibilityService.instance
            val snapshot = if (service == null) null
            else AetherAccessibilityService.currentSnapshot()
            snapshotText = when {
                service == null -> "Reflex is off. Enable it on Home."
                snapshot == null -> "No snapshot yet. Open another app first."
                else -> {
                    HudOverlayService.showTarget(snapshot.root?.bounds)
                    AuditLog.record(context, "Snapshot read: ${snapshot.packageName}")
                    "Package: ${snapshot.packageName}\n" +
                        "Hash: %016x\n".format(snapshot.zobristHash) +
                        "Nodes: ${snapshot.nodeCount}\n" +
                        snapshot.allText().take(300)
                }
            }
        }
        SecondaryButton("Back", enabled = !killEngaged) {
            val ok = if (AetherAccessibilityService.instance == null) null
            else AetherAccessibilityService.performBack()
            actionText = "Back: ${ok ?: "service off"}"
            AuditLog.record(context, "Back action: ${ok ?: "service off"}")
        }
        SecondaryButton("Home", enabled = !killEngaged) {
            val ok = if (AetherAccessibilityService.instance == null) null
            else AetherAccessibilityService.performHome()
            actionText = "Home: ${ok ?: "service off"}"
            AuditLog.record(context, "Home action: ${ok ?: "service off"}")
        }
        if (actionText.isNotEmpty()) Text(actionText)
    }
}

// ---------------------------------------------------------------------------
// Graph — primary action: Refresh
// ---------------------------------------------------------------------------

@Composable
fun GraphScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember(context) { UiGraphRepository(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var screens by remember { mutableStateOf("-") }
    var edges by remember { mutableStateOf("-") }
    var recent by remember { mutableStateOf<List<String>>(emptyList()) }
    var errorText by remember { mutableStateOf("") }

    val load: () -> Unit = {
        scope.launch {
            try {
                screens = repository.screenCount().toString()
                edges = repository.edgeCount().toString()
                recent = repository.recentScreens(20).map { entity ->
                    "${entity.packageName} · ${entity.visitCount} visits"
                }
                errorText = ""
            } catch (e: Exception) {
                errorText = "Graph read failed"
            }
        }
    }
    LaunchedEffect(Unit) { load() }

    ScreenColumn(modifier, "Graph") {
        StatusRow("Screens", screens)
        StatusRow("Edges", edges)
        PrimaryButton("Refresh") { load() }
        if (errorText.isNotEmpty()) {
            Text(errorText, color = MaterialTheme.colorScheme.error)
        }
        SectionTitle("Recent screens")
        if (recent.isEmpty()) {
            Text("None recorded yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                recent.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Voice — primary action: Start listening (real ASR)
// ---------------------------------------------------------------------------

@Composable
fun VoiceScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val asr = remember(context) { AsrController(context.applicationContext) }
    val prefetch = remember { KeywordIntentPrefetch() }
    var listening by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var transcript by remember { mutableStateOf("") }
    var intentText by remember { mutableStateOf("-") }
    var errorText by remember { mutableStateOf("") }
    var speakerStatus by remember { mutableStateOf("Model not installed") }

    DisposableEffect(asr) {
        onDispose { asr.stop() }
    }

    fun showIntent(text: String) {
        val guess = prefetch.prefetch(text)
        intentText = "${guess.intent} · ${"%.2f".format(guess.confidence)}"
    }

    fun startListening() {
        errorText = ""
        partial = ""
        listening = true
        AuditLog.record(context, "Voice listening started")
        asr.start(
            "ur-PK",
            { text ->
                partial = text
                showIntent(text)
            },
            { text ->
                transcript = text
                partial = ""
                listening = false
                showIntent(text)
                AuditLog.record(context, "Voice transcript received")
            },
            { error ->
                errorText = error
                listening = false
                AuditLog.record(context, "Voice recognition error")
            }
        )
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startListening()
        } else {
            errorText = "Microphone permission denied"
            AuditLog.record(context, "Microphone permission denied")
        }
    }

    ScreenColumn(modifier, "Voice") {
        StatusRow("Recognizer", if (asr.isAvailable()) "Available" else "Unavailable")
        StatusRow("Language", "ur-PK")
        StatusRow("Intent", intentText)
        StatusRow("Speaker check", speakerStatus)

        PrimaryButton(if (listening) "Listening..." else "Start listening", enabled = !listening) {
            val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) startListening()
            else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        if (listening) {
            SecondaryButton("Stop") {
                asr.stop()
                listening = false
                AuditLog.record(context, "Voice listening stopped")
            }
        }
        if (partial.isNotEmpty()) Text(partial, style = MaterialTheme.typography.bodyLarge)
        if (transcript.isNotEmpty()) {
            SectionTitle("Transcript")
            Text(transcript, style = MaterialTheme.typography.bodyLarge)
        }
        if (errorText.isNotEmpty()) {
            Text(errorText, color = MaterialTheme.colorScheme.error)
        }
        SecondaryButton("Check speaker model") {
            scope.launch {
                val result = UnavailableSpeakerVerifier().verify(ShortArray(0), 16_000)
                speakerStatus = if (result.isOwner) "Verified" else "Model not installed"
                AuditLog.record(context, "Speaker model checked: not installed")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Vision — primary action: Pick image (real metrics on the picked image)
// ---------------------------------------------------------------------------

private fun analyzePickedImage(context: Context, uri: Uri): String {
    val stream = context.contentResolver.openInputStream(uri)
        ?: return "Could not open image"
    val decoded = stream.use { BitmapFactory.decodeStream(it) }
        ?: return "Could not decode image"
    val maxSide = 512
    val scale = maxOf(decoded.width, decoded.height).toFloat() / maxSide
    val bitmap = if (scale > 1f) {
        Bitmap.createScaledBitmap(
            decoded,
            (decoded.width / scale).toInt().coerceAtLeast(1),
            (decoded.height / scale).toInt().coerceAtLeast(1),
            true
        )
    } else {
        decoded
    }
    val width = bitmap.width
    val height = bitmap.height
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    if (bitmap !== decoded) bitmap.recycle()
    decoded.recycle()
    val metrics = ImageQuality.analyze(pixels, width, height)
    val score = ImageQuality.aestheticScore(metrics)
    return "Size: ${metrics.width} x ${metrics.height}\n" +
        "Sharpness: ${"%.1f".format(metrics.sharpness)}\n" +
        "Brightness: ${"%.1f".format(metrics.brightness)}\n" +
        "Contrast: ${"%.1f".format(metrics.contrast)}\n" +
        "Colorfulness: ${"%.1f".format(metrics.colorfulness)}\n" +
        "Score: ${"%.3f".format(score)}"
}

@Composable
fun VisionScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf("No image picked yet") }
    var analyzing by remember { mutableStateOf(false) }
    val projectionResult by MediaProjectionService.lastResult.collectAsState()

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            result = "No image picked"
        } else {
            analyzing = true
            result = "Analyzing..."
            scope.launch {
                result = try {
                    withContext(Dispatchers.Default) { analyzePickedImage(context, uri) }
                } catch (e: Exception) {
                    "Analysis failed"
                }
                analyzing = false
                AuditLog.record(context, "Picked image analyzed")
            }
        }
    }

    ScreenColumn(modifier, "Vision") {
        Text(result, style = MaterialTheme.typography.bodyLarge)
        PrimaryButton(if (analyzing) "Analyzing..." else "Pick image", enabled = !analyzing) {
            picker.launch("image/*")
        }
        SectionTitle("Screen frame")
        Text(projectionResult, style = MaterialTheme.typography.bodyMedium)
        SecondaryButton("Capture one frame") {
            AuditLog.record(context, "Screen frame capture requested")
            context.startActivity(Intent(context, MediaProjectionActivity::class.java))
        }
    }
}

// ---------------------------------------------------------------------------
// Lab — primary action: Start live accelerometer
// ---------------------------------------------------------------------------

@Composable
fun LabScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val sensorLab = remember(context) { SensorLab(context.applicationContext) }
    var running by remember { mutableStateOf(false) }
    var liveText by remember { mutableStateOf("Stopped") }
    var sampleCount by remember { mutableIntStateOf(0) }
    var chirpText by remember { mutableStateOf("-") }
    var fftText by remember { mutableStateOf("-") }
    var probe by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var sensorCount by remember { mutableStateOf("-") }

    // Live magnitude buffer for a real FFT over actual samples.
    val magnitudes = remember { mutableListOf<Double>() }
    val timestamps = remember { mutableListOf<Long>() }
    val lastUiMs = remember { longArrayOf(0L) }

    DisposableEffect(sensorLab) {
        onDispose { sensorLab.stop() }
    }
    LaunchedEffect(Unit) {
        probe = try {
            CapabilityProbe.probe(context.applicationContext).entries
                .map { it.key to it.value }
        } catch (e: Exception) {
            emptyList()
        }
        sensorCount = try {
            sensorLab.availableSensors().size.toString()
        } catch (e: Exception) {
            "-"
        }
    }

    ScreenColumn(modifier, "Lab") {
        StatusRow("Sensors", sensorCount)
        StatusRow("Accelerometer", liveText)
        StatusRow("Samples", sampleCount.toString())

        PrimaryButton(if (running) "Stop live readings" else "Start live readings") {
            if (running) {
                sensorLab.stop()
                running = false
                liveText = "Stopped"
                AuditLog.record(context, "Live sensor readings stopped")
            } else {
                magnitudes.clear()
                timestamps.clear()
                sampleCount = 0
                val started = sensorLab.start(Sensor.TYPE_ACCELEROMETER) { reading ->
                    val v = reading.values
                    if (v.size >= 3) {
                        val magnitude = sqrt(
                            (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble()
                        )
                        synchronized(magnitudes) {
                            magnitudes.add(magnitude)
                            timestamps.add(reading.timestampMs)
                            if (magnitudes.size > 512) {
                                magnitudes.removeAt(0)
                                timestamps.removeAt(0)
                            }
                        }
                        // Throttle UI updates to ~10/s; buffer keeps every sample.
                        if (reading.timestampMs - lastUiMs[0] >= 100L) {
                            lastUiMs[0] = reading.timestampMs
                            liveText = "x ${"%.2f".format(v[0])}  " +
                                "y ${"%.2f".format(v[1])}  z ${"%.2f".format(v[2])}"
                            sampleCount = synchronized(magnitudes) { magnitudes.size }
                        }
                    }
                }
                running = started
                liveText = if (started) "Starting..." else "Accelerometer unavailable"
                AuditLog.record(
                    context,
                    if (started) "Live sensor readings started"
                    else "Accelerometer unavailable"
                )
            }
        }
        SecondaryButton("FFT of live samples") {
            fftText = synchronized(magnitudes) {
                val n = magnitudes.size
                if (n < 64) {
                    "Need 64+ samples (have $n)"
                } else {
                    val spanMs = timestamps.last() - timestamps.first()
                    if (spanMs <= 0L) {
                        "Sample timing unavailable"
                    } else {
                        val sampleRate = (n - 1) * 1000.0 / spanMs
                        val mean = magnitudes.average()
                        val centered = DoubleArray(n) { magnitudes[it] - mean }
                        val peak = Fft.peakFrequency(centered, sampleRate)
                        "Peak ${"%.2f".format(peak)} Hz · $n samples"
                    }
                }
            }
            AuditLog.record(context, "FFT computed on live samples")
        }
        StatusRow("FFT", fftText)

        SectionTitle("Chirp")
        StatusRow("18-22 kHz", chirpText)
        SecondaryButton("Play chirp") {
            chirpText = try {
                UltrasonicChirp().play()
            } catch (e: Exception) {
                "Playback failed"
            }
            AuditLog.record(context, "Ultrasonic chirp played")
        }

        if (probe.isNotEmpty()) {
            SectionTitle("Device")
            probe.forEach { (key, value) -> StatusRow(key, value) }
        }
    }
}

// ---------------------------------------------------------------------------
// Swarm — primary action: Send (real API call, Keystore-saved key)
// ---------------------------------------------------------------------------

private fun providerWebUrl(provider: SwarmProvider): String = when (provider) {
    SwarmProvider.GEMINI -> "https://gemini.google.com"
    SwarmProvider.DEEPSEEK -> "https://chat.deepseek.com"
    SwarmProvider.QWEN -> "https://chat.qwen.ai"
    SwarmProvider.GROQ -> "https://groq.com"
    SwarmProvider.OPENROUTER -> "https://openrouter.ai"
}

@Composable
fun SwarmScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val client = remember(context) { SwarmClient(context.applicationContext) }
    val queue = remember { RateLimitQueue() }
    val scope = rememberCoroutineScope()

    var provider by remember { mutableStateOf(SwarmProvider.entries.first()) }
    var model by remember { mutableStateOf(provider.defaultModel) }
    var apiKey by remember { mutableStateOf("") }
    var keyStatus by remember { mutableStateOf("-") }
    var prompt by remember { mutableStateOf("") }
    var response by remember { mutableStateOf("No response yet") }
    var sending by remember { mutableStateOf(false) }

    fun refreshKeyStatus() {
        keyStatus = if (client.hasKey(provider)) "Saved" else "Not saved"
    }
    LaunchedEffect(provider) { refreshKeyStatus() }

    ScreenColumn(modifier, "Swarm") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SwarmProvider.entries.forEach { entry ->
                if (entry == provider) {
                    Button(
                        onClick = { },
                        modifier = Modifier.heightIn(min = 56.dp)
                    ) { Text(entry.displayName) }
                } else {
                    OutlinedButton(
                        onClick = {
                            provider = entry
                            model = entry.defaultModel
                        },
                        modifier = Modifier.heightIn(min = 56.dp)
                    ) { Text(entry.displayName) }
                }
            }
        }
        StatusRow("API key", keyStatus)
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    client.saveKey(provider, apiKey)
                    apiKey = ""
                    refreshKeyStatus()
                    AuditLog.record(context, "API key saved: ${provider.displayName}")
                },
                enabled = apiKey.isNotBlank(),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 56.dp)
            ) { Text("Save key") }
            OutlinedButton(
                onClick = {
                    client.clearKey(provider)
                    apiKey = ""
                    refreshKeyStatus()
                    AuditLog.record(context, "API key cleared: ${provider.displayName}")
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 56.dp)
            ) { Text("Clear key") }
        }
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("Model") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = { Text("Prompt") },
            modifier = Modifier.fillMaxWidth()
        )
        PrimaryButton(
            if (sending) "Sending..." else "Send",
            enabled = !sending && prompt.isNotBlank()
        ) {
            val request = SwarmRequest(
                provider = provider,
                model = model.ifBlank { provider.defaultModel },
                prompt = prompt
            )
            sending = true
            response = "Waiting..."
            AuditLog.record(context, "Swarm request sent: ${provider.displayName}")
            scope.launch {
                response = try {
                    val result = queue.submit { client.chat(request) }
                    val error = result.error
                    if (error != null) {
                        AuditLog.record(context, "Swarm request failed: ${provider.displayName}")
                        "Error: $error"
                    } else {
                        AuditLog.record(
                            context,
                            "Swarm response received: ${provider.displayName} ${result.latencyMs}ms"
                        )
                        result.text + "\n\n${result.latencyMs} ms"
                    }
                } catch (e: Exception) {
                    AuditLog.record(context, "Swarm request failed: ${provider.displayName}")
                    "Send failed"
                }
                sending = false
            }
        }
        Text(response, style = MaterialTheme.typography.bodyLarge)
        SecondaryButton("Open web (manual)") {
            AuditLog.record(context, "Manual web opened: ${provider.displayName}")
            val intent = Intent(context, WebViewActivity::class.java).apply {
                putExtra(WebViewActivity.EXTRA_URL, providerWebUrl(provider))
            }
            context.startActivity(intent)
        }
    }
}

// ---------------------------------------------------------------------------
// Settings — primary action: Check models
// ---------------------------------------------------------------------------

@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val pool = remember { ModelPoolManager() }
    var refresh by remember { mutableIntStateOf(0) }
    val budget = remember(refresh) { pool.budgetReport() }
    val slotCount = remember(refresh) { pool.slots().size }
    val audit = remember(refresh) { AuditLog.recent(context, 20) }

    ScreenColumn(modifier, "Settings") {
        StatusRow("Version", "0.1.0")
        StatusRow(
            "Local model",
            if (slotCount == 0) "Not installed" else "$slotCount registered"
        )
        StatusRow("Native library", if (NativeBridge.isNativeAvailable) "Loaded" else "Not loaded")
        Text(budget, style = MaterialTheme.typography.bodyMedium)
        PrimaryButton("Check models") {
            AuditLog.record(context, "Model status checked")
            refresh++
        }
        SectionTitle("Halal policy")
        Text("${HalalPolicy.describe()}", style = MaterialTheme.typography.bodyMedium)
        SectionTitle("Activity")
        AuditList(audit)
    }
}
