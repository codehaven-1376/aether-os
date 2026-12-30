package com.aetheros.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Thin controller over the platform [SpeechRecognizer].
 *
 * SpeechRecognizer must be created, started, stopped and destroyed on the
 * main thread; every operation here is posted to the main looper, so callers
 * may invoke [start]/[stop] from any thread. Callbacks are likewise delivered
 * on the main thread (that is where RecognitionListener fires).
 *
 * The app layer is responsible for holding the RECORD_AUDIO permission before
 * calling [start]; a missing permission surfaces through onError.
 */
class AsrController(context: Context) {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    // Only ever touched on the main thread.
    private var recognizer: SpeechRecognizer? = null

    /** True when a speech recognition service exists on this device. */
    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    /**
     * Starts one recognition session. [onPartial] receives interim
     * transcripts (feed these to [VoiceGate.prefetchIntent] for stage 1),
     * [onResult] the final transcript, [onError] a human-readable error.
     * Starting while a session is active replaces the previous session.
     */
    fun start(
        languageTag: String = "ur-PK",
        onPartial: (String) -> Unit = {},
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        mainHandler.post {
            destroyRecognizer()

            if (!isAvailable()) {
                onError("Speech recognition not available on this device")
                return@post
            }

            val speechRecognizer = try {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } catch (e: Exception) {
                onError("Could not create speech recognizer: ${e.message}")
                return@post
            }
            recognizer = speechRecognizer

            speechRecognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    onError(describeError(error))
                }

                override fun onResults(results: Bundle?) {
                    val text = firstResult(results)
                    if (text != null) {
                        onResult(text)
                    } else {
                        onError("Speech recognition returned no result")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    firstResult(partialResults)?.let(onPartial)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            try {
                speechRecognizer.startListening(intent)
            } catch (e: SecurityException) {
                onError("RECORD_AUDIO permission not granted: ${e.message}")
                destroyRecognizer()
            } catch (e: Exception) {
                onError("Could not start speech recognition: ${e.message}")
                destroyRecognizer()
            }
        }
    }

    /** Stops the current session (if any) and destroys the recognizer. */
    fun stop() {
        mainHandler.post {
            try {
                recognizer?.stopListening()
            } catch (e: Exception) {
                // Nothing useful to do: destroy below releases the service.
            }
            destroyRecognizer()
        }
    }

    /** Main-thread only. */
    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
        } catch (e: Exception) {
            // Ignored: destroy() below is the release that matters.
        }
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
            // Ignored: recognizer is being discarded either way.
        }
        recognizer = null
    }

    private fun firstResult(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull { it.isNotBlank() }

    private fun describeError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognition client error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Insufficient permissions for speech recognition (RECORD_AUDIO)"
        SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech matched"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer busy"
        SpeechRecognizer.ERROR_SERVER -> "Speech recognition server error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected (timeout)"
        else -> "Speech recognition error (code $error)"
    }
}
