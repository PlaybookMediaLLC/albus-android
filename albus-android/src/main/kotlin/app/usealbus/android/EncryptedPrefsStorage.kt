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
 * to [InMemoryAlbusStorage] rather than crashing or writing session tokens in plaintext.
 */
class EncryptedPrefsStorage(
    context: Context,
    fileName: String = DEFAULT_PREFS_NAME,
    onFallbackWarning: ((String) -> Unit)? = null,
) : AlbusStorage {
    private val appContext = context.applicationContext
    private val encryptedPrefs: SharedPreferences?
    private val fallback = InMemoryAlbusStorage()

    val isUsingEncryptedStorage: Boolean
        get() = encryptedPrefs != null

    init {
        encryptedPrefs = try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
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

    override fun getItem(key: String): String? {
        val prefs = encryptedPrefs ?: return fallback.getItem(key)
        return try {
            prefs.getString(key, null)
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
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Failed writing encrypted storage key (${t.javaClass.simpleName})") }
            fallback.setItem(key, value)
        }
    }

    override fun removeItem(key: String) {
        val prefs = encryptedPrefs
        if (prefs == null) {
            fallback.removeItem(key)
            return
        }
        try {
            prefs.edit().remove(key).apply()
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Failed removing encrypted storage key (${t.javaClass.simpleName})") }
            fallback.removeItem(key)
        }
    }

    companion object {
        private const val TAG = "AlbusStorage"
        const val DEFAULT_PREFS_NAME = "albus_sdk_secure_prefs"
    }
}
