package app.usealbus.core

/** Native -> WebView command sent via `window.QuillsNative.receive(jsonString)`. */
sealed class AlbusNativeCommand {
    data class Session(
        val token: String?,
        val user: AlbusUser? = null,
        val includeUser: Boolean = false,
    ) : AlbusNativeCommand()

    data class Open(val options: AlbusPresentOptions) : AlbusNativeCommand()

    data object Close : AlbusNativeCommand()

    data class Locale(val locale: String) : AlbusNativeCommand()

    data class Theme(val theme: AlbusTheme) : AlbusNativeCommand()

    data class Metadata(val metadata: Map<String, String?>) : AlbusNativeCommand()

    internal fun toJsonMap(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        when (this) {
            is Session -> {
                map["type"] = "session"
                map["token"] = token
                if (token != null && includeUser) {
                    map["user"] = user?.let(AlbusSessionStore::userToMap)
                }
            }
            is Open -> {
                map["type"] = "open"
                options.view?.let { map["view"] = it.wireValue }
                options.conversationId?.let { map["conversationId"] = it }
                options.articleId?.let { map["articleId"] = it }
                options.postId?.let { map["postId"] = it }
                options.entryId?.let { map["entryId"] = it }
                options.query?.let { map["query"] = it }
                options.board?.let { map["board"] = it }
                options.category?.let { map["category"] = it }
                options.title?.let { map["title"] = it }
                options.body?.let { map["body"] = it }
            }
            Close -> {
                map["type"] = "close"
            }
            is Locale -> {
                map["type"] = "locale"
                map["locale"] = locale
            }
            is Theme -> {
                map["type"] = "theme"
                map["theme"] = theme.wireValue
            }
            is Metadata -> {
                map["type"] = "metadata"
                map["metadata"] = LinkedHashMap(metadata)
            }
        }
        return map
    }
}

/** Classification of a WebView navigation target. */
enum class NavigationDecision {
    ALLOW,
    EXTERNAL,
    BLOCK,
}

/** Validated inbound event received from `window.QuillsAndroid.postMessage(jsonString)`. */
data class ParsedWebViewBridgeEvent(
    val type: String,
    val data: Map<String, Any?>,
)

/** Wire-protocol serialization, navigation gate, and fail-closed inbound bridge parser. */
object AlbusBridge {
    private val ALLOWED_EVENTS = setOf(
        "ready",
        "open",
        "close",
        "unread",
        "identify",
        "error",
        "navigate",
    )

    /**
     * Builds an injection script calling `window.QuillsNative.receive(...)` using double JSON
     * serialization so arbitrary strings can never break out into executable JavaScript.
     */
    fun buildNativeCommandScript(command: AlbusNativeCommand): String {
        val innerJson = AlbusJson.encode(command.toJsonMap())
        val doubleEncoded = AlbusJson.encodeString(innerJson)
        return "window.QuillsNative&&window.QuillsNative.receive($doubleEncoded);true;"
    }

    /**
     * Hardened WebView navigation gate:
     * - `about:blank` and exact [instanceOrigin] -> [NavigationDecision.ALLOW]
     * - Other `http:` / `https:` URLs -> [NavigationDecision.EXTERNAL]
     * - All other schemes (`file:`, `content:`, `javascript:`, `data:`, malformed) -> [NavigationDecision.BLOCK]
     */
    fun classifyWebViewNavigation(url: String, instanceOrigin: String): NavigationDecision {
        if (url == "about:blank") return NavigationDecision.ALLOW
        val origin = AlbusApiClient.extractNormalizedOrigin(url) ?: return NavigationDecision.BLOCK
        return if (origin == instanceOrigin) {
            NavigationDecision.ALLOW
        } else {
            NavigationDecision.EXTERNAL
        }
    }

    /**
     * Fail-closed inbound bridge message parser. Rejects null/blank [sourceUrl], origin mismatches,
     * malformed JSON, and event types outside the allowlist.
     */
    fun parseWebViewBridgeMessage(
        rawData: String,
        sourceUrl: String?,
        instanceOrigin: String,
    ): ParsedWebViewBridgeEvent? {
        if (sourceUrl.isNullOrBlank()) return null
        val origin = AlbusApiClient.extractNormalizedOrigin(sourceUrl) ?: return null
        if (origin != instanceOrigin) return null

        val parsed = AlbusJson.parseObjectOrNull(rawData) ?: return null
        val type = parsed["type"] as? String ?: return null
        if (type !in ALLOWED_EVENTS) return null

        val rawEventData = parsed["data"] as? Map<*, *>
        val data = LinkedHashMap<String, Any?>()
        if (rawEventData != null) {
            for ((k, v) in rawEventData) {
                if (k is String) data[k] = v
            }
        }
        return ParsedWebViewBridgeEvent(type = type, data = data)
    }
}

/**
 * Thread-safe outbound WebView command queue.
 *
 * Keeps [sendIfReady] strictly gated on an attached, ready WebView so closed-WebView state
 * mutations (e.g. `identify` -> `logout` -> `present`) cannot leave stale commands behind to
 * clobber fresh sessions.
 */
class WebViewCommandQueue {
    private val lock = Any()
    private var webView: AlbusWebViewHost? = null
    private var ready: Boolean = false
    private val pending = ArrayList<AlbusNativeCommand>()

    fun isReady(): Boolean = synchronized(lock) { ready }

    fun attach(handle: AlbusWebViewHost?) {
        synchronized(lock) {
            webView = handle
            if (handle == null) {
                ready = false
                pending.clear()
            }
        }
    }

    fun markReady() {
        synchronized(lock) {
            if (webView != null) {
                ready = true
            }
        }
    }

    fun clearPending() {
        synchronized(lock) {
            pending.clear()
        }
    }

    fun reset() {
        synchronized(lock) {
            ready = false
            pending.clear()
        }
    }

    /** Sends [command] immediately only if a WebView is attached and has emitted `ready`. */
    fun sendIfReady(command: AlbusNativeCommand) {
        val host = synchronized(lock) {
            if (webView != null && ready) webView else null
        } ?: return
        host.evaluateJavaScript(AlbusBridge.buildNativeCommandScript(command))
    }

    /** Sends [command] immediately if ready, or buffers it until [flush]. */
    fun send(command: AlbusNativeCommand) {
        val host = synchronized(lock) {
            if (webView != null && ready) {
                webView
            } else {
                pending.add(command)
                null
            }
        }
        host?.evaluateJavaScript(AlbusBridge.buildNativeCommandScript(command))
    }

    /**
     * Atomically clears any pending commands and dispatches [commandsToSend] only if a WebView is
     * currently attached and ready. Never buffers commands when detached or not ready.
     */
    fun replaceAndSendIfReady(commandsToSend: List<AlbusNativeCommand>): Boolean {
        val host = synchronized(lock) {
            pending.clear()
            val currentHost = webView
            if (currentHost != null && ready) currentHost else null
        } ?: return false
        for (command in commandsToSend) {
            host.evaluateJavaScript(AlbusBridge.buildNativeCommandScript(command))
        }
        return true
    }

    /** Flushes all buffered commands if a WebView is attached and ready. */
    fun flush() {
        val (host, drained) = synchronized(lock) {
            val currentHost = webView
            if (currentHost == null || !ready || pending.isEmpty()) {
                return
            }
            val copy = ArrayList(pending)
            pending.clear()
            currentHost to copy
        }
        for (command in drained) {
            host.evaluateJavaScript(AlbusBridge.buildNativeCommandScript(command))
        }
    }
}
