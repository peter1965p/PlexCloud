package com.paeffgen.plexcloud.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Der Tresorschlüssel liegt eingepackt in den App-Einstellungen, eingepackt mit einem nicht auslesbaren Schlüssel im
 * Android-Keystore. Davor fragt die App die Handy-Entsperrung ab: Gesicht, Fingerabdruck oder PIN/Muster, damit es
 * auf jedem gesicherten Handy geht. Wer das Handy entsperren kann, kommt also auch in den Tresor.
 */
object FingerKey {
    private const val ALIAS = "plexcloud-tresor-2"
    private const val PREFS = "tresor2"

    /** Ohne Bildschirmsperre wird nichts gespeichert */
    fun possible(c: Context) = Build.VERSION.SDK_INT >= 28 && c.getSystemService(KeyguardManager::class.java).isDeviceSecure

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun exists(c: Context) = Build.VERSION.SDK_INT >= 28 && prefs(c).contains("wrapped")

    fun stored(c: Context): Pair<String, ByteArray>? {
        val id = prefs(c).getString("id", null) ?: return null
        val wrapped = prefs(c).getString("wrapped", null) ?: return null
        return id to Base64.decode(wrapped, Base64.NO_WRAP)
    }

    fun forget(c: Context) {
        prefs(c).edit().clear().apply()
        runCatching { store().deleteEntry(ALIAS) }
    }

    fun encryptCipher(): Cipher {
        check(Build.VERSION.SDK_INT >= 28) { "erst ab Android 9" }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUnlockedDeviceRequired(true)
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    /** null = nichts gespeichert oder Schlüssel verfallen (dann wird aufgeräumt) */
    fun decryptCipher(c: Context): Cipher? {
        val iv = prefs(c).getString("iv", null) ?: return null
        return runCatching {
            val key = store().getKey(ALIAS, null) as SecretKey
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))) }
        }.getOrElse { forget(c); null }
    }

    fun store(c: Context, id: String, wrapped: ByteArray, iv: ByteArray) {
        prefs(c).edit().putString("id", id).putString("wrapped", Base64.encodeToString(wrapped, Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP)).apply()
    }

    fun prompt(activity: Activity, title: String, cipher: Cipher, done: (Cipher) -> Unit, failed: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 28) return failed("Erst ab Android 9")
        val builder = BiometricPrompt.Builder(activity).setTitle(title)
        when {
            Build.VERSION.SDK_INT >= 30 -> builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            Build.VERSION.SDK_INT >= 29 -> @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
            else -> builder.setNegativeButton("Abbrechen", activity.mainExecutor) { _, _ -> }
        }
        builder.build().authenticate(
            CancellationSignal(), activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done(cipher)

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // selbst abgebrochen ist kein Fehler
                    if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED && errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED) failed(errString.toString())
                }
            },
        )
    }
}
