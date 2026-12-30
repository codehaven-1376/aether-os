package com.aetheros.common

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SecureVault encryption (owner order: final login system, own secure
 * way). AES-256-GCM with keys that never leave the Android Keystore.
 *
 * Two key flavours:
 * - standard: usable by the app process only; ciphertext at rest is
 *   useless off this device / to other apps.
 * - biometric-bound (user opt-in at vault-add time):
 *   setUserAuthenticationRequired(true) with a short validity window,
 *   so the key can only be used within [AUTH_VALIDITY_SECONDS] after
 *   the user authenticates with fingerprint or device credential
 *   (BiometricPrompt BIOMETRIC_STRONG | DEVICE_CREDENTIAL). The app
 *   shows that prompt; Android returns only success/failure — no
 *   fingerprint data ever reaches this code.
 *
 * Failures return null, never a partial plaintext. Callers must never
 * log plaintext or ciphertext.
 */
class VaultCrypto(private val biometricBound: Boolean) {

    private val alias: String =
        if (biometricBound) ALIAS_BIOMETRIC else ALIAS_STANDARD

    /** Encrypt; null on any failure (incl. auth window expired). */
    fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val cipherText = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv + cipherText, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    /** Decrypt; null on any failure (incl. auth window expired). */
    fun decrypt(encoded: String): String? = try {
        if (encoded.isBlank()) {
            null
        } else {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) {
                null
            } else {
                val iv = combined.copyOfRange(0, GCM_IV_BYTES)
                val cipherText = combined.copyOfRange(GCM_IV_BYTES, combined.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    secretKey(),
                    GCMParameterSpec(GCM_TAG_BITS, iv),
                )
                String(cipher.doFinal(cipherText), Charsets.UTF_8)
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (biometricBound) {
            // Key usable only shortly after fingerprint / device
            // credential authentication. New fingerprint enrollment
            // invalidates the key (entries then need re-adding —
            // honest failure, never a silent downgrade).
            builder.setUserAuthenticationRequired(true)
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(
                AUTH_VALIDITY_SECONDS,
            )
            builder.setInvalidatedByBiometricEnrollment(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    companion object {
        private const val ALIAS_STANDARD = "aether_vault"
        private const val ALIAS_BIOMETRIC = "aether_vault_biometric"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128

        /** Seconds a biometric-bound key stays usable after auth. */
        const val AUTH_VALIDITY_SECONDS = 30
    }
}
