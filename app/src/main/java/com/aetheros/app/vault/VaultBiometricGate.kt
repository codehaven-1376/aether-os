package com.aetheros.app.vault

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Fingerprint / device-credential gate for biometric-bound vault
 * entries, using the framework BiometricPrompt (no extra
 * dependency, forever-free). Android performs the match inside
 * the system; this app receives only success/failure. No
 * fingerprint data is captured, seen or stored — ever.
 *
 * Authenticator choice: BIOMETRIC_STRONG, falling back to
 * DEVICE_CREDENTIAL (PIN/pattern/password) when no strong
 * biometric is enrolled, so the opt-in lock still works.
 */
object VaultBiometricGate {

    enum class Availability { READY, NO_HARDWARE, NONE_ENROLLED, UNAVAILABLE }

    fun availability(context: Context): Availability {
        val manager = context.getSystemService(BiometricManager::class.java)
            ?: return Availability.UNAVAILABLE
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            manager.canAuthenticate()
        }
        return when (result) {
            BiometricManager.BIOMETRIC_SUCCESS -> Availability.READY
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                Availability.NO_HARDWARE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                Availability.NONE_ENROLLED
            else -> Availability.UNAVAILABLE
        }
    }

    /**
     * Show the system prompt. Suspends until success/failure.
     * [context] should be an Activity context so the system dialog
     * attaches correctly. Returns true only on authentication
     * success; the vault key's validity window starts then.
     */
    suspend fun authenticate(
        context: Context,
        title: String,
        subtitle: String,
    ): Boolean {
        if (availability(context) != Availability.READY) return false
        return suspendCancellableCoroutine { cont ->
            val executor = Executors.newSingleThreadExecutor()
            val prompt = BiometricPrompt.Builder(context)
                .setTitle(title)
                .setSubtitle(subtitle)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setAllowedAuthenticators(
                            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                                BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        setDeviceCredentialAllowed(true)
                    }
                }
                .build()
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            prompt.authenticate(
                signal,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: BiometricPrompt.AuthenticationResult?,
                    ) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence?,
                    ) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
        }
    }
}
