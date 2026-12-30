package com.aetheros.app.vault

import android.content.Context
import com.aetheros.common.VaultCrypto
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * SecureVault store: per-app credentials, encrypted at rest with
 * Android Keystore AES-GCM ([VaultCrypto]), in app-private
 * filesDir/vault.json (excluded from backup rules). Only metadata
 * + ciphertext touch disk; plaintext exists briefly in memory
 * during one login attempt. Values are never logged or audited.
 *
 * Biometric-bound entries encrypt/decrypt only inside the auth
 * validity window after fingerprint/device-credential success;
 * the caller shows the prompt first (see VaultBiometricGate).
 */
class SecureVaultStore(context: Context) {

    private val file: File =
        File(context.applicationContext.filesDir, "vault.json")

    private data class StoredEntry(
        val meta: VaultEntryMeta,
        val ciphertext: String,
    )

    @Synchronized
    fun listMeta(): List<VaultEntryMeta> = load().map { it.meta }

    @Synchronized
    fun metaFor(
        appLabel: String,
        kind: VaultLockKind? = null,
    ): VaultEntryMeta? {
        val key = VaultCommands.entryKey(appLabel, kind)
        return load().firstOrNull { it.meta.appKey == key }?.meta
    }

    /**
     * Save (or replace) an entry. Returns false when encryption
     * fails — e.g. biometric auth window expired — so the caller
     * can ask for the finger again instead of storing anything
     * weaker. Never downgrades silently.
     */
    @Synchronized
    fun save(
        appLabel: String,
        packageName: String?,
        secret: VaultSecret,
        domain: String? = null,
        biometricBound: Boolean,
        kind: VaultLockKind? = null,
        unlockMethod: VaultUnlockMethod? = null,
    ): Boolean {
        val plain = JSONObject()
            .put("u", secret.username)
            .put("p", secret.password)
            .put("n", secret.note)
            .put("pin", secret.pin)
            .put("pat", secret.pattern)
            .toString()
        val ciphertext = VaultCrypto(biometricBound).encrypt(plain)
            ?: return false
        val now = System.currentTimeMillis()
        val entryKind = VaultCommands.kindFor(appLabel, kind)
        val key = VaultCommands.entryKey(appLabel, entryKind)
        val entries = load().toMutableList()
        val existing = entries.firstOrNull { it.meta.appKey == key }
        val meta = VaultEntryMeta(
            appKey = key,
            label = appLabel.trim(),
            packageName = packageName ?: existing?.meta?.packageName,
            domain = domain ?: existing?.meta?.domain,
            biometricBound = biometricBound,
            hasPattern = secret.pattern.isNotEmpty(),
            kind = entryKind,
            unlockMethod = unlockMethod
                ?: existing?.meta?.unlockMethod,
            createdAtMs = existing?.meta?.createdAtMs ?: now,
            updatedAtMs = now,
        )
        entries.removeAll { it.meta.appKey == key }
        entries += StoredEntry(meta, ciphertext)
        persist(entries)
        return true
    }

    /** Bind an entry to a package once resolved (login guard). */
    @Synchronized
    fun bindPackage(appLabel: String, packageName: String) {
        val key = VaultCommands.entryKey(appLabel)
        val entries = load().map { entry ->
            if (entry.meta.appKey == key &&
                entry.meta.packageName == null &&
                entry.meta.domain == null
            ) {
                entry.copy(meta = entry.meta.copy(packageName = packageName))
            } else {
                entry
            }
        }
        persist(entries)
    }

    /**
     * Decrypt one entry. Null when missing or decryption fails
     * (auth window expired, key invalidated by new fingerprint
     * enrollment, tampered file). Caller decides the honest reply.
     */
    @Synchronized
    fun secretFor(
        appLabel: String,
        kind: VaultLockKind? = null,
    ): VaultSecret? {
        val key = VaultCommands.entryKey(appLabel, kind)
        val entry = load().firstOrNull { it.meta.appKey == key }
            ?: return null
        val plain = VaultCrypto(entry.meta.biometricBound)
            .decrypt(entry.ciphertext) ?: return null
        return try {
            val json = JSONObject(plain)
            VaultSecret(
                username = json.optString("u"),
                password = json.optString("p"),
                note = json.optString("n"),
                pin = json.optString("pin"),
                pattern = json.optString("pat"),
            )
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun delete(
        appLabel: String,
        kind: VaultLockKind? = null,
    ): Boolean {
        val key = VaultCommands.entryKey(appLabel, kind)
        val entries = load()
        val kept = entries.filter { it.meta.appKey != key }
        if (kept.size == entries.size) return false
        persist(kept)
        return true
    }

    private fun load(): List<StoredEntry> = try {
        if (!file.exists()) {
            emptyList()
        } else {
            val array = JSONArray(file.readText())
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                StoredEntry(
                    meta = VaultEntryMeta(
                        appKey = obj.getString("k"),
                        label = obj.getString("l"),
                        packageName = obj.optString("pkg")
                            .takeIf { it.isNotEmpty() },
                        domain = obj.optString("dom")
                            .takeIf { it.isNotEmpty() },
                        biometricBound = obj.optBoolean("bio"),
                        // Migration: pre-2-lock entries have no
                        // kind; lockKind derives WEB from domain,
                        // else APP. Nothing is dropped.
                        kind = obj.optString("kind")
                            .takeIf { it.isNotEmpty() }
                            ?.let {
                                runCatching {
                                    VaultLockKind.valueOf(it)
                                }.getOrNull()
                            },
                        unlockMethod = obj.optString("unlock")
                            .takeIf { it.isNotEmpty() }
                            ?.let {
                                runCatching {
                                    VaultUnlockMethod.valueOf(it)
                                }.getOrNull()
                            },
                        hasPattern = obj.optBoolean("pat"),
                        createdAtMs = obj.optLong("c"),
                        updatedAtMs = obj.optLong("u"),
                    ),
                    ciphertext = obj.getString("ct"),
                )
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun persist(entries: List<StoredEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("k", entry.meta.appKey)
                    .put("l", entry.meta.label)
                    .put("pkg", entry.meta.packageName ?: "")
                    .put("dom", entry.meta.domain ?: "")
                    .put("bio", entry.meta.biometricBound)
                    .put("pat", entry.meta.hasPattern)
                    .put("kind", entry.meta.lockKind.name)
                    .put("unlock", entry.meta.unlockMethod?.name ?: "")
                    .put("c", entry.meta.createdAtMs)
                    .put("u", entry.meta.updatedAtMs)
                    .put("ct", entry.ciphertext),
            )
        }
        // Write-then-rename so a crash cannot half-write the vault.
        val tmp = File(file.parentFile, "vault.json.tmp")
        tmp.writeText(array.toString())
        tmp.renameTo(file)
    }
}
