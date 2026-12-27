package app.usealbus.core

/** Widget views supported by the `/widget/native` protocol. */
enum class AlbusView(val wireValue: String) {
    HOME("home"),
    NEW_POST("new-post"),
    CHANGELOG("changelog"),
    HELP("help"),
    CHAT("chat"),
    MESSAGES("messages"),
    TICKETS("tickets"),
    NOTIFICATIONS("notifications");

    companion object {
        fun fromWireValue(value: String?): AlbusView? =
            value?.let { raw -> entries.firstOrNull { it.wireValue == raw } }
    }
}

/** Theme override passed to the native messenger host. */
enum class AlbusTheme(val wireValue: String) {
    AUTO("auto"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromWireValue(value: String?): AlbusTheme? =
            value?.let { raw -> entries.firstOrNull { it.wireValue == raw } }
    }
}

/** Widget mode preset. */
enum class AlbusMode(val wireValue: String) {
    FULL("full"),
    SUPPORT("support");

    companion object {
        fun fromWireValue(value: String?): AlbusMode? =
            value?.let { raw -> entries.firstOrNull { it.wireValue == raw } }
    }
}

/** Push notification delivery provider. */
enum class AlbusPushProvider(val wireValue: String) {
    FCM("fcm"),
    APNS("apns");

    companion object {
        fun fromWireValue(value: String?): AlbusPushProvider? =
            value?.let { raw -> entries.firstOrNull { it.wireValue == raw } }
    }
}

/** Push notification delivery environment. */
enum class AlbusPushEnvironment(val wireValue: String) {
    PRODUCTION("production"),
    SANDBOX("sandbox");

    companion object {
        fun fromWireValue(value: String?): AlbusPushEnvironment? =
            value?.let { raw -> entries.firstOrNull { it.wireValue == raw } }
    }
}

/** Configuration passed to [AlbusController.configure]. */
data class AlbusConfiguration(
    val instanceUrl: String,
    val workspace: String,
    val baseUrl: String? = null,
    val locale: String? = null,
    val theme: AlbusTheme? = null,
    val product: String? = null,
    val mode: AlbusMode? = null,
    val debug: Boolean = false,
)

/** Deep-link and initial view options when presenting the messenger. */
data class AlbusPresentOptions(
    val view: AlbusView? = null,
    val conversationId: String? = null,
    val articleId: String? = null,
    val postId: String? = null,
    val entryId: String? = null,
    val query: String? = null,
    val board: String? = null,
    val category: String? = null,
    val title: String? = null,
    val body: String? = null,
)

/** Verified customer profile returned by `/widget/identify`. */
data class AlbusUser(
    val id: String,
    val name: String,
    val email: String,
    val avatarUrl: String? = null,
)

/** Result of [AlbusController.identify]. */
data class AlbusIdentifyResult(
    val success: Boolean,
    val user: AlbusUser? = null,
    val error: String? = null,
)

/** Result of [AlbusController.setPushToken]. */
data class AlbusPushRegistrationResult(
    val registered: Boolean,
    val pushConfigured: Boolean,
)

/** Validated Albus/Quills v1 push notification payload. */
data class AlbusPushPayload(
    val version: Int = 1,
    val workspace: String,
    val conversationId: String,
    val messageId: String,
)

/** Structured SDK error emitted via [AlbusEvent.Error]. */
data class AlbusError(
    val code: String,
    val message: String,
)

/** Events emitted by the Albus SDK. */
sealed class AlbusEvent {
    data object Ready : AlbusEvent()
    data class Open(val options: AlbusPresentOptions) : AlbusEvent()
    data object Close : AlbusEvent()
    data class Unread(val count: Int) : AlbusEvent()
    data class Identify(
        val success: Boolean,
        val user: AlbusUser? = null,
        val anonymous: Boolean = false,
        val error: String? = null,
    ) : AlbusEvent()
    data class Error(val error: AlbusError) : AlbusEvent()
    data class Navigate(val url: String) : AlbusEvent()
}

/** Persisted widget session record. */
data class AlbusStoredSession(
    val token: String,
    val identified: Boolean,
    val user: AlbusUser? = null,
    val savedAt: Long,
) {
    override fun toString(): String =
        "AlbusStoredSession(token=[REDACTED], identified=$identified, user=$user, savedAt=$savedAt)"
}

/** Persisted push device registration metadata. */
data class AlbusStoredPushRecord(
    val token: String,
    val provider: AlbusPushProvider = AlbusPushProvider.FCM,
    val appId: String,
    val environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
) {
    override fun toString(): String =
        "AlbusStoredPushRecord(token=[REDACTED], provider=$provider, appId=$appId, environment=$environment)"
}

/** Handle returned when subscribing to SDK events or snapshots. */
fun interface AlbusSubscription {
    fun unsubscribe()
}

/** Callback adapter for Java or non-coroutine Kotlin callers. */
fun interface AlbusResultCallback<T> {
    fun onComplete(value: T?, error: Throwable?)
}

/** Minimal host interface implemented by an attached WebView. */
fun interface AlbusWebViewHost {
    fun evaluateJavaScript(script: String)
}

/** Immutable snapshot of messenger state for UI hosts. */
data class AlbusMessengerSnapshot(
    val configured: Boolean,
    val visible: Boolean,
    val presentOptions: AlbusPresentOptions?,
    val unreadCount: Int,
    val url: String?,
    val instanceOrigin: String?,
    val session: AlbusStoredSession?,
)

enum class AlbusLogLevel {
    DEBUG,
    WARN,
}

/** Diagnostic logger sink (receives only scrubbed, secret-free metadata). */
fun interface AlbusLogger {
    fun log(level: AlbusLogLevel, message: String, details: Map<String, Any?>)
}

internal object DefaultAlbusLogger : AlbusLogger {
    override fun log(level: AlbusLogLevel, message: String, details: Map<String, Any?>) {
        val suffix = if (details.isEmpty()) "" else " $details"
        when (level) {
            AlbusLogLevel.DEBUG -> println("[Albus][DEBUG] $message$suffix")
            AlbusLogLevel.WARN -> System.err.println("[Albus][WARN] $message$suffix")
        }
    }
}
