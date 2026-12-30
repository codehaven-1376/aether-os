package com.aetheros.app.ui

import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.aetheros.app.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aetheros.app.chat.ChatMessage
import com.aetheros.app.chat.ChatStore
import com.aetheros.app.chat.CommandRouter
import com.aetheros.voice.AsrController
import com.aetheros.voice.MicAudioBus
import com.aetheros.voice.OnnxSpeakerVerifier
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val ENROLL_PHRASE = "Ye meri awaz hai, mein bol raha hoon."

/**
 * Voice call: speak naturally, the phone follows. First call enrolls the
 * owner voice (real CAM++ embedding); later calls verify it. Stopping is
 * by voice like everything else — the router understands the meaning,
 * there is no fixed stop word. The End button is only a fallback.
 */
@Composable
fun VoiceCallScreen(
    store: ChatStore,
    router: CommandRouter,
    chatId: String,
    onEnd: () -> Unit,
) {
    val context = LocalContext.current
    val asr = remember { AsrController(context) }
    val verifier = remember { OnnxSpeakerVerifier(context) }
    val micBus = remember { MicAudioBus() }
    var status by remember { mutableStateOf("Tayyar ho raha hai") }
    var transcript by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    val ttsHolder = remember { arrayOfNulls<TextToSpeech>(1) }

    DisposableEffect(Unit) {
        onDispose {
            asr.stop()
            micBus.stop()
            ttsHolder[0]?.stop()
            ttsHolder[0]?.shutdown()
        }
    }

    LaunchedEffect(Unit) {
        val tts = initTts(context)
        ttsHolder[0] = tts

        // Speaker model: download once, honest note if it cannot.
        var speakerVerified: Boolean? = null
        val modelError = verifier.ensureModel()
        if (modelError != null) {
            status = "Voice model nahi mila, phir koshish hogi"
            delay(1_200)
        } else if (!verifier.isEnrolled()) {
            status = "Ye jumla bolen:\n$ENROLL_PHRASE"
            speak(tts, "Ye jumla bolen. $ENROLL_PHRASE")
            val audio = recordUtterance(micBus)
            val result = verifier.enroll(audio)
            speakerVerified = result.isOwner
            status = if (result.isOwner) {
                "Awaz save ho gayi"
            } else {
                "Awaz save nahi hui, dobara call par koshish hogi"
            }
            delay(1_000)
        } else {
            status = "Ye jumla bolen:\n$ENROLL_PHRASE"
            speak(tts, "Ye jumla bolen. $ENROLL_PHRASE")
            val audio = recordUtterance(micBus)
            val result = verifier.verify(audio, 16_000)
            speakerVerified = result.isOwner
            if (!result.isOwner) {
                status = "Awaz verify nahi hui"
                delay(1_200)
            }
        }

        // Continuous conversation loop.
        while (!ended) {
            status = "Sun raha hoon"
            transcript = ""
            listening = true
            val heard = listenOnce(asr) { partial -> transcript = partial }
            listening = false
            if (ended) break
            if (heard.isNullOrBlank()) {
                delay(400)
                continue
            }
            transcript = heard
            store.appendMessage(
                chatId,
                ChatMessage(true, router.redactForStorage(heard), System.currentTimeMillis()),
            )
            val reply = router.handle(
                heard,
                fromVoice = true,
                speakerVerified = speakerVerified,
            )
            store.appendMessage(
                chatId,
                ChatMessage(false, reply.text, System.currentTimeMillis()),
            )
            status = reply.text
            speak(tts, reply.text)
            if (reply.endCall) {
                ended = true
                onEnd()
                break
            }
        }
    }

    val pulse = rememberInfiniteTransition(label = "pulse")
    val scale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = if (listening) 1.18f else 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "scale",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_aether_logo),
            contentDescription = null,
            modifier = Modifier
                .size(72.dp)
                .scale(scale)
                .alpha(if (listening) 1f else 0.55f),
        )
        FloatingActionButton(
            onClick = {
                ended = true
                asr.stop()
                micBus.stop()
                onEnd()
            },
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
            modifier = Modifier.padding(top = 48.dp),
        ) {
            Icon(Icons.Filled.CallEnd, contentDescription = "Call band karen")
        }
    }
}

private suspend fun initTts(context: android.content.Context): TextToSpeech? {
    val ready = CompletableDeferred<Boolean>()
    var tts: TextToSpeech? = null
    tts = TextToSpeech(context.applicationContext) { status ->
        ready.complete(status == TextToSpeech.SUCCESS)
    }
    val ok = withTimeoutOrNull(5_000) { ready.await() } ?: false
    if (!ok) return null
    val engine = tts ?: return null
    val urdu = Locale("ur", "PK")
    if (engine.isLanguageAvailable(urdu) >= TextToSpeech.LANG_AVAILABLE) {
        engine.language = urdu
    }
    // Male-leaning voice (halal policy: male voice only). Prefer a voice
    // that identifies as male; otherwise lower the pitch.
    val maleVoice = engine.voices?.firstOrNull { voice ->
        voice.name.contains("male", ignoreCase = true) &&
            !voice.name.contains("female", ignoreCase = true)
    }
    if (maleVoice != null) engine.voice = maleVoice
    engine.setPitch(0.85f)
    engine.setSpeechRate(0.95f)
    return engine
}

private suspend fun speak(tts: TextToSpeech?, text: String) {
    if (tts == null || text.isBlank()) return
    val done = CompletableDeferred<Unit>()
    val utteranceId = UUID.randomUUID().toString()
    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
        override fun onStart(id: String?) = Unit
        override fun onDone(id: String?) {
            if (id == utteranceId) done.complete(Unit)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(id: String?) {
            if (id == utteranceId) done.complete(Unit)
        }
    })
    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    withTimeoutOrNull(20_000) { done.await() }
}

/** Records ~3.5 s of 16 kHz PCM16 for enrollment / verification. */
private suspend fun recordUtterance(micBus: MicAudioBus): ShortArray {
    val chunks = mutableListOf<ShortArray>()
    val status = micBus.start { frame ->
        synchronized(chunks) { chunks.add(frame.samples.copyOf()) }
    }
    if (!status.startsWith("OK")) return ShortArray(0)
    delay(3_500)
    micBus.stop()
    val total = synchronized(chunks) { chunks.sumOf { it.size } }
    val audio = ShortArray(total)
    var offset = 0
    synchronized(chunks) {
        chunks.forEach { chunk ->
            chunk.copyInto(audio, offset)
            offset += chunk.size
        }
    }
    return audio
}

private suspend fun listenOnce(
    asr: AsrController,
    onPartial: (String) -> Unit,
): String? {
    val result = CompletableDeferred<String?>()
    asr.start(
        languageTag = "ur-PK",
        onPartial = onPartial,
        onResult = { text -> if (!result.isCompleted) result.complete(text) },
        onError = { if (!result.isCompleted) result.complete(null) },
    )
    return withTimeoutOrNull(30_000) { result.await() }
}
