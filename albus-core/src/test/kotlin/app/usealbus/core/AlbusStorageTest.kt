package app.usealbus.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AlbusStorageTest {
    @Test
    fun `uses versioned android storage keys scoped by origin and workspace`() {
        assertEquals(
            "albus:android:v1:https://support.acme.test:acme",
            AlbusSessionStore.scopePrefix("https://support.acme.test", "acme"),
        )
        assertEquals(
            "albus:android:v1:https://support.acme.test:acme:session",
            AlbusSessionStore.sessionStorageKey("https://support.acme.test", "acme"),
        )
        assertEquals(
            "albus:android:v1:https://support.acme.test:acme:push",
            AlbusSessionStore.pushStorageKey("https://support.acme.test", "acme"),
        )
    }

    @Test
    fun `persists anonymous session within 7 days and evicts after 7 days`() {
        var now = 1_700_000_000_000L
        val storage = InMemoryAlbusStorage()
        val store = AlbusSessionStore(storage, "https://support.acme.test", "acme") { now }

        store.saveSession(
            AlbusStoredSession(
                token = "wgs_anon_1",
                identified = false,
                user = null,
                savedAt = now,
            ),
        )
        assertNotNull(storage.getItem(store.sessionKey))

        // Exactly at 7 days: still valid
        now += AlbusSessionStore.ANON_SESSION_TTL_MS
        assertEquals("wgs_anon_1", store.loadSession()?.token)

        // Past 7 days (8 days): evicted and deleted from storage
        now += 24L * 60 * 60 * 1000
        assertNull(store.loadSession())
        assertNull(storage.getItem(store.sessionKey))
    }

    @Test
    fun `does not locally evict identified sessions past 7 days`() {
        var now = 1_700_000_000_000L
        val storage = InMemoryAlbusStorage()
        val store = AlbusSessionStore(storage, "https://support.acme.test", "acme") { now }
        val user = AlbusUser(id = "u_1", name = "Ada", email = "ada@acme.test", avatarUrl = null)

        store.saveSession(
            AlbusStoredSession(
                token = "wgs_id_1",
                identified = true,
                user = user,
                savedAt = now,
            ),
        )
        now += 10L * 24 * 60 * 60 * 1000
        val loaded = store.loadSession()
        assertNotNull(loaded)
        assertEquals("wgs_id_1", loaded?.token)
        assertEquals(user, loaded?.user)
    }

    @Test
    fun `persists push record and ignores corrupted json`() {
        val storage = InMemoryAlbusStorage()
        val store = AlbusSessionStore(storage, "https://support.acme.test", "acme")
        val push = AlbusStoredPushRecord(
            token = "fcm-token-1",
            provider = AlbusPushProvider.FCM,
            appId = "com.acme.android",
            environment = AlbusPushEnvironment.PRODUCTION,
        )
        store.savePush(push)
        assertEquals(push, store.loadPush())

        storage.setItem(store.pushKey, "{corrupted")
        assertNull(store.loadPush())
    }

    @Test
    fun `redacts tokens in stored session and push record toString`() {
        val session = AlbusStoredSession(
            token = "wgs_super_secret_token",
            identified = true,
            user = AlbusUser("u1", "Ada", "ada@acme.test"),
            savedAt = 1234L,
        )
        val push = AlbusStoredPushRecord(
            token = "fcm_super_secret_token",
            provider = AlbusPushProvider.FCM,
            appId = "com.acme.android",
            environment = AlbusPushEnvironment.PRODUCTION,
        )
        assertEquals(false, session.toString().contains("wgs_super_secret_token"))
        assertEquals(true, session.toString().contains("[REDACTED]"))
        assertEquals(false, push.toString().contains("fcm_super_secret_token"))
        assertEquals(true, push.toString().contains("[REDACTED]"))
    }
}
