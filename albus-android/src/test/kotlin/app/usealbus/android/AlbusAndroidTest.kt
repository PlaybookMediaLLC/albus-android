package app.usealbus.android

import android.content.SharedPreferences
import app.usealbus.core.AlbusBridge
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusController
import app.usealbus.core.AlbusEvent
import app.usealbus.core.AlbusHttpResponse
import app.usealbus.core.AlbusHttpTransport
import app.usealbus.core.AlbusPresentOptions
import app.usealbus.core.AlbusTheme
import app.usealbus.core.AlbusView
import app.usealbus.core.InMemoryAlbusStorage
import app.usealbus.core.NavigationDecision
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AlbusAndroidTest {
    private val origin = "https://support.acme.test"

    @Test
    fun `exposes exact QuillsAndroid javascript interface name matching host protocol`() {
        assertEquals("QuillsAndroid", AlbusWebView.JAVASCRIPT_INTERFACE_NAME)
    }

    @Test
    fun `AlbusWebViewClient handleNavigation allows instance origin routes external and blocks unsafe schemes`() {
        val openedExternal = ArrayList<String>()
        val client = AlbusWebViewClient(origin) { openedExternal.add(it) }

        assertFalse(client.handleNavigation("about:blank"))
        assertFalse(client.handleNavigation("$origin/api/quills-public/acme/widget/native"))
        assertTrue(client.handleNavigation("https://docs.acme.test/guide"))
        assertTrue(client.handleNavigation("file:///etc/passwd"))
        assertTrue(client.handleNavigation("javascript:alert(1)"))
        assertTrue(client.handleNavigation("content://com.app/secret"))
        assertTrue(client.handleNavigation("data:text/html,<h1>x</h1>"))
        assertTrue(client.handleNavigation(null))
        assertTrue(client.handleNavigation("  "))

        assertEquals(listOf("https://docs.acme.test/guide"), openedExternal)
    }

    @Test
    fun `shouldAllowPopupUrl permits same-origin and external http(s) while blocking about blank and unsafe schemes`() {
        assertTrue(AlbusWebView.shouldAllowPopupUrl("$origin/portal/acme", origin))
        assertTrue(AlbusWebView.shouldAllowPopupUrl("https://docs.acme.test/guide", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("about:blank", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl(null, origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("javascript:alert(1)", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("file:///etc/passwd", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("content://com.app/file", origin))
        assertFalse(AlbusWebView.shouldAllowPopupUrl("data:text/html,<h1>x</h1>", origin))
    }

    @Test
    fun `EncryptedPrefsStorage removeItem clears fallback unconditionally and never resurrects logged out tokens`() {
        val prefs = FlakySharedPreferences()
        val fallback = InMemoryAlbusStorage()
        val storage = EncryptedPrefsStorage(encryptedPrefs = prefs, fallback = fallback)
        val key = "albus:android:v1:https://support.acme.test:acme:session"

        // Simulate transient keystore write failure -> token falls back to memory
        prefs.failWrites = true
        storage.setItem(key, "wgs_logged_in_token")
        assertEquals("wgs_logged_in_token", fallback.getItem(key))
        assertEquals("wgs_logged_in_token", storage.getItem(key))

        // Keystore recovers and user logs out -> removeItem MUST clear fallback too
        prefs.failWrites = false
        storage.removeItem(key)
        assertNull(fallback.getItem(key))
        assertNull(storage.getItem(key))

        // Even if a subsequent read throws on encrypted prefs, logged-out token is NOT resurrected
        prefs.failReads = true
        assertNull(storage.getItem(key))

        // Successful write to encryptedPrefs also clears stale fallback copy
        prefs.failReads = false
        prefs.failWrites = true
        storage.setItem(key, "wgs_old_fallback")
        assertEquals("wgs_old_fallback", fallback.getItem(key))

        prefs.failWrites = false
        storage.setItem(key, "wgs_new_encrypted")
        assertNull(fallback.getItem(key))
        assertEquals("wgs_new_encrypted", storage.getItem(key))
    }

    @Test
    fun `Albus singleton push classification delegates accurately`() {
        val fcmData = mapOf(
            "quills_v" to "1",
            "workspace" to "acme",
            "conversation_id" to "conv_42",
            "message_id" to "msg_99",
        )
        assertTrue(Albus.isAlbusPush(fcmData))
        assertFalse(Albus.isAlbusPush(mapOf("other" to "value")))
        assertFalse(Albus.isAlbusPush(null as Map<String, Any?>?))
    }

    @Test
    fun `navigation classification and controller lifecycle work cleanly inside android module`() = runTest {
        val transport = AlbusHttpTransport { request ->
            when {
                request.url.endsWith("/config.json") ->
                    AlbusHttpResponse(200, body = """{"config":{"workspaceSlug":"acme"}}""")
                request.url.endsWith("/anonymous-session") ->
                    AlbusHttpResponse(200, body = """{"sessionToken":"wgs_android_1"}""")
                else -> AlbusHttpResponse(404, body = """{"message":"Not found"}""")
            }
        }
        val controller = AlbusController(transport = transport)
        controller.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme", theme = AlbusTheme.AUTO),
            storage = InMemoryAlbusStorage(),
        )
        val events = ArrayList<AlbusEvent>()
        val sub = controller.on { events.add(it) }

        controller.present(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_1"))
        assertTrue(controller.getSnapshot().visible)
        assertEquals(
            NavigationDecision.ALLOW,
            AlbusBridge.classifyWebViewNavigation(controller.getSnapshot().url!!, origin),
        )
        assertFalse(
            controller.shouldShowForeground(
                mapOf(
                    "quills_v" to "1",
                    "workspace" to "acme",
                    "conversation_id" to "conv_1",
                    "message_id" to "msg_1",
                ),
            ),
        )

        controller.dismiss()
        assertFalse(controller.getSnapshot().visible)
        assertTrue(events.any { it is AlbusEvent.Open })
        assertTrue(events.any { it is AlbusEvent.Close })
        sub.unsubscribe()
    }

    private class FlakySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var failReads: Boolean = false
        var failWrites: Boolean = false

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? {
            if (failReads) throw SecurityException("KeyStore read failed")
            return (data[key] as? String) ?: defValue
        }

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removals.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (failWrites) throw SecurityException("KeyStore write failed")
                if (clearAll) data.clear()
                for (k in removals) data.remove(k)
                for ((k, v) in updates) data[k] = v
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
