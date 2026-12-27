package app.usealbus.core

import java.util.concurrent.ConcurrentHashMap

/** Pluggable key-value storage adapter used to persist widget sessions and push registrations. */
interface AlbusStorage {
    fun getItem(key: String): String?
    fun setItem(key: String, value: String)
    fun removeItem(key: String)
}

/** Default thread-safe in-memory storage fallback when no persistent storage is provided. */
class InMemoryAlbusStorage : AlbusStorage {
    private val map = ConcurrentHashMap<String, String>()

    override fun getItem(key: String): String? = map[key]

    override fun setItem(key: String, value: String) {
        map[key] = value
    }

    override fun removeItem(key: String) {
        map.remove(key)
    }
}

/**
 * Scoped persistent store for the active widget session and registered push device.
 *
 * Anonymous sessions are automatically evicted once older than [ANON_SESSION_TTL_MS] (7 days).
 */
class AlbusSessionStore(
    private val storage: AlbusStorage,
    origin: String,
    workspace: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    val sessionKey: String = sessionStorageKey(origin, workspace)
    val pushKey: String = pushStorageKey(origin, workspace)

    fun loadSession(): AlbusStoredSession? {
        val raw = AlbusJson.parseObjectOrNull(storage.getItem(sessionKey)) ?: return null
        val token = (raw["token"] as? String)?.trim()
        if (token.isNullOrEmpty()) return null
        val identified = raw["identified"] as? Boolean ?: false
        val savedAt = (raw["savedAt"] as? Number)?.toLong() ?: 0L
        if (!identified && savedAt > 0L && clock() - savedAt > ANON_SESSION_TTL_MS) {
            storage.removeItem(sessionKey)
            return null
        }
        val user = parseUser(raw["user"])
        return AlbusStoredSession(
            token = token,
            identified = identified,
            user = user,
            savedAt = savedAt,
        )
    }

    fun saveSession(record: AlbusStoredSession) {
        val payload = LinkedHashMap<String, Any?>()
        payload["token"] = record.token
        payload["identified"] = record.identified
        payload["user"] = record.user?.let(::userToMap)
        payload["savedAt"] = record.savedAt
        storage.setItem(sessionKey, AlbusJson.encode(payload))
    }

    fun clearSession() {
        storage.removeItem(sessionKey)
    }

    fun loadPush(): AlbusStoredPushRecord? {
        val raw = AlbusJson.parseObjectOrNull(storage.getItem(pushKey)) ?: return null
        val token = (raw["token"] as? String)?.trim()
        val provider = AlbusPushProvider.fromWireValue(raw["provider"] as? String)
        val appId = (raw["appId"] as? String)?.trim()
        if (token.isNullOrEmpty() || provider == null || appId.isNullOrEmpty()) {
            return null
        }
        val environment = AlbusPushEnvironment.fromWireValue(raw["environment"] as? String)
            ?: AlbusPushEnvironment.PRODUCTION
        return AlbusStoredPushRecord(
            token = token,
            provider = provider,
            appId = appId,
            environment = environment,
        )
    }

    fun savePush(record: AlbusStoredPushRecord) {
        val payload = LinkedHashMap<String, Any?>()
        payload["token"] = record.token
        payload["provider"] = record.provider.wireValue
        payload["appId"] = record.appId
        payload["environment"] = record.environment.wireValue
        storage.setItem(pushKey, AlbusJson.encode(payload))
    }

    fun clearPush() {
        storage.removeItem(pushKey)
    }

    companion object {
        const val ANON_SESSION_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** Versioned storage key prefix scoped by origin and workspace. */
        fun scopePrefix(origin: String, workspace: String): String =
            "albus:android:v1:$origin:$workspace"

        fun sessionStorageKey(origin: String, workspace: String): String =
            "${scopePrefix(origin, workspace)}:session"

        fun pushStorageKey(origin: String, workspace: String): String =
            "${scopePrefix(origin, workspace)}:push"

        internal fun userToMap(user: AlbusUser): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            map["id"] = user.id
            map["name"] = user.name
            map["email"] = user.email
            map["avatarUrl"] = user.avatarUrl
            return map
        }

        internal fun parseUser(raw: Any?): AlbusUser? {
            val map = raw as? Map<*, *> ?: return null
            val id = map["id"] as? String
            val name = map["name"] as? String
            val email = map["email"] as? String
            if (id.isNullOrEmpty() || name == null || email == null) return null
            val avatarRaw = map["avatarUrl"]
            if (avatarRaw != null && avatarRaw !is String) return null
            return AlbusUser(id = id, name = name, email = email, avatarUrl = avatarRaw as? String)
        }
    }
}
