package app.usealbus.android

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.usealbus.core.AlbusStorage
import app.usealbus.core.InMemoryAlbusStorage

/**
 * [AlbusStorage] backed by AndroidX [EncryptedSharedPreferences] (`AES256_GCM` [MasterKey]).
 *
 * If the Android KeyStore is unavailable or corrupted on a device, logs a warning and falls back
 * to [InMemoryAlbusStorage] rather than crashing or writing session tokens in plaintext. All
 * removals clear both encrypted and fallback storage unconditionally so a logged-out token can
 * never be resurrected.
 */
class EncryptedPrefsStorage internal constructor(
    private val encryptedPrefs: SharedPreferences?,
    private val fallback: AlbusStorage = InMemoryAlbusStorage(),
) : AlbusStorage {

    constructor(
        context: Context,
        fileName: String = DEFAULT_PREFS_NAME,
        onFallbackWarning: ((String) -> Unit)? = null,
    ) : this(
        encryptedPrefs = createEncryptedPrefs(
            context = context.applicationContext ?: context,
            fileName = fileName,
            onFallbackWarning = onFallbackWarning,
        ),
        fallback = InMemoryAlbusStorage(),
    )

    val isUsingEncryptedStorage: Boolean
        get() = encryptedPrefs != null

    override fun getItem(key: String): String? {
        val prefs = encryptedPrefs ?: return fallback.getItem(key)
        return try {
            prefs.getString(key, null) ?: fallback.getItem(key)
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Failed reading encrypted storage key (${t.javaClass.simpleName})") }
            fallback.getItem(key)
        }
    }

    override fun setItem(key: String, value: String) {
        val prefs = encryptedPrefs
        if (prefs == null) {
            fallback.setItem(key, value)
            return
        }
        try {
            prefs.edit().putString(key, value).apply()
            // Clear any stale fallback copy so subsequent read errors cannot resurrect older tokens.
            fallback.removeItem(key)
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Failed writing encrypted storage key (${t.javaClass.simpleName})") }
            fallback.setItem(key, value)
        }
    }

    override fun removeItem(key: String) {
        // Always clear fallback unconditionally so logout cannot resurrect a previously fallen-back token.
        fallback.removeItem(key)
        val prefs = encryptedPrefs ?: return
        try {
            prefs.edit().remove(key).apply()
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Failed removing encrypted storage key (${t.javaClass.simpleName})") }
        }
    }

    companion object {
        private const val TAG = "AlbusStorage"
        const val DEFAULT_PREFS_NAME = "albus_sdk_secure_prefs"

        private fun createEncryptedPrefs(
            context: Context,
            fileName: String,
            onFallbackWarning: ((String) -> Unit)?,
        ): SharedPreferences? =
            try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    fileName,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (t: Throwable) {
                val warning = "Android KeyStore / EncryptedSharedPreferences unavailable (${t.javaClass.simpleName}); " +
                    "falling back to in-memory storage. Sessions will not persist across app restarts."
                runCatching { Log.w(TAG, warning) }
                onFallbackWarning?.invoke(warning)
                null
            }
    }
}
