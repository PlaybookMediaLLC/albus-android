package app.usealbus.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToLong

/** HTTP error returned by the Albus/Quills widget public API. */
class AlbusApiException(
    val status: Int,
    override val message: String,
    val retryAfterMs: Long? = null,
) : RuntimeException(message)

/** Low-level HTTP request passed to [AlbusHttpTransport]. */
data class AlbusHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

/** Low-level HTTP response returned by [AlbusHttpTransport]. */
data class AlbusHttpResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** Pluggable HTTP transport (defaults to [HttpUrlConnectionTransport]). */
fun interface AlbusHttpTransport {
    suspend fun execute(request: AlbusHttpRequest): AlbusHttpResponse
}

/**
 * Default zero-dependency HTTP transport backed by [HttpURLConnection] with 10s connect/read
 * timeouts and strict platform TLS verification enabled.
 */
class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
) : AlbusHttpTransport {
    override suspend fun execute(request: AlbusHttpRequest): AlbusHttpResponse =
        withContext(Dispatchers.IO) {
            val connection = (URL(request.url).openConnection() as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                useCaches = false
                for ((name, value) in request.headers) {
                    setRequestProperty(name, value)
                }
            }
            try {
                if (request.body != null) {
                    val bytes = request.body.toByteArray(StandardCharsets.UTF_8)
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                }
                val status = connection.responseCode
                val stream = if (status in 200..399) connection.inputStream else connection.errorStream
                val responseBody = stream?.use(::readStreamUtf8)
                val responseHeaders = LinkedHashMap<String, String>()
                for ((key, values) in connection.headerFields) {
                    if (key != null && !values.isNullOrEmpty()) {
                        responseHeaders[key] = values.joinToString(", ")
                    }
                }
                AlbusHttpResponse(
                    status = status,
                    headers = responseHeaders,
                    body = responseBody,
                )
            } finally {
                connection.disconnect()
            }
        }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Int = 10_000
        const val MAX_RESPONSE_BYTES: Int = 1_048_576

        internal fun readStreamUtf8(stream: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            var total = 0
            while (true) {
                val read = stream.read(chunk)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Albus: HTTP response body exceeded maximum size of $maxBytes bytes")
                }
                buffer.write(chunk, 0, read)
            }
            return buffer.toString(StandardCharsets.UTF_8.name())
        }
    }
}

/** Response from `POST /api/quills-public/{workspace}/widget/identify`. */
data class AlbusIdentifyApiResponse(
    val token: String,
    val user: AlbusUser,
)

/** HTTP client implementing the public Albus/Quills mobile widget API contract. */
class AlbusApiClient(
    config: AlbusConfiguration,
    private val transport: AlbusHttpTransport = HttpUrlConnectionTransport(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    val workspace: String
    val widgetBaseUrl: String
    val instanceOrigin: String

    private val product: String? = config.product
    private val backoffLock = Any()
    private var anonymousBackoffUntilMs: Long = 0L

    init {
        require(SAFE_WORKSPACE.matches(config.workspace)) {
            "Albus: invalid workspace identifier"
        }
        val normalized = normalizeInstanceUrl(config.instanceUrl)
        workspace = config.workspace
        widgetBaseUrl = if (config.baseUrl != null) {
            resolveCustomBaseUrl(config.baseUrl, normalized.cleanUrl)
        } else {
            "${normalized.cleanUrl}/api/quills-public/${encodePathSegment(config.workspace)}/widget"
        }
        instanceOrigin = extractNormalizedOrigin(widgetBaseUrl) ?: normalized.origin
    }

    /** Builds `{widgetBaseUrl}/native?...` with validated query parameters. */
    fun nativeHostUrl(
        locale: String? = null,
        theme: AlbusTheme? = null,
        product: String? = this.product,
        mode: AlbusMode? = null,
        initial: AlbusPresentOptions? = null,
    ): String {
        val pairs = listOf(
            "locale" to locale,
            "theme" to theme?.wireValue,
            "product" to product,
            "mode" to mode?.wireValue,
            "view" to initial?.view?.wireValue,
            "conversationId" to initial?.conversationId,
            "articleId" to initial?.articleId,
            "query" to initial?.query,
        ).filter { (_, value) -> !value.isNullOrEmpty() }

        if (pairs.isEmpty()) return "$widgetBaseUrl/native"
        val query = pairs.joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value!!)}"
        }
        return "$widgetBaseUrl/native?$query"
    }

    /** `GET /api/quills-public/{workspace}/widget/config.json` -> canonical `config.workspaceSlug`. */
    suspend fun fetchWorkspaceSlug(): String? =
        try {
            val data = requestJson("GET", "/config.json")
            extractSlugFromConfig(data)
        } catch (_: Throwable) {
            null
        }

    /**
     * `POST /api/quills-public/{workspace}/widget/anonymous-session`.
     * Enforces 429 `Retry-After` backoff (seconds or HTTP-date, clamped 1s..300s, default 5s).
     */
    suspend fun mintAnonymousSession(): String {
        val now = clock()
        synchronized(backoffLock) {
            if (now < anonymousBackoffUntilMs) {
                throw AlbusApiException(
                    status = 429,
                    message = "Anonymous session creation is rate limited; retry shortly.",
                    retryAfterMs = anonymousBackoffUntilMs - now,
                )
            }
        }
        val body = LinkedHashMap<String, Any?>()
        if (!product.isNullOrEmpty()) body["product"] = product
        try {
            val data = requestJson("POST", "/anonymous-session", body = body)
            val sessionToken = (data?.get("sessionToken") as? String)?.trim()
            if (sessionToken.isNullOrEmpty()) {
                throw AlbusApiException(500, "Missing sessionToken in anonymous-session response")
            }
            synchronized(backoffLock) {
                anonymousBackoffUntilMs = 0L
            }
            return sessionToken
        } catch (error: AlbusApiException) {
            if (error.status == 429) {
                val delayMs = error.retryAfterMs ?: DEFAULT_RETRY_AFTER_MS
                synchronized(backoffLock) {
                    anonymousBackoffUntilMs = clock() + delayMs
                }
            }
            throw error
        }
    }

    /**
     * `POST /api/quills-public/{workspace}/widget/identify`.
     * Sends [previousToken] in BOTH `Authorization: Bearer <previousToken>` AND JSON body
     * `{ "ssoToken": ..., "previousToken": ... }` when merging an anonymous session.
     */
    suspend fun identify(
        ssoToken: String,
        previousToken: String? = null,
    ): AlbusIdentifyApiResponse {
        val body = LinkedHashMap<String, Any?>()
        body["ssoToken"] = ssoToken
        if (!previousToken.isNullOrEmpty()) {
            body["previousToken"] = previousToken
        }
        val data = requestJson(
            method = "POST",
            subpath = "/identify",
            bearerToken = previousToken,
            body = body,
        )
        val sessionToken = (data?.get("sessionToken") as? String)?.trim()
        val user = AlbusSessionStore.parseUser(data?.get("user"))
        if (sessionToken.isNullOrEmpty() || user == null) {
            throw AlbusApiException(500, "Invalid identify response payload")
        }
        return AlbusIdentifyApiResponse(token = sessionToken, user = user)
    }

    /** `DELETE /api/quills-public/{workspace}/widget/session` (best-effort revocation). */
    suspend fun revokeSession(token: String) {
        try {
            requestJson("DELETE", "/session", bearerToken = token)
        } catch (_: Throwable) {
            // Best-effort revocation during logout
        }
    }

    /** `GET /api/quills-public/{workspace}/widget/unread`. */
    suspend fun getUnreadCount(token: String): Int {
        val data = requestJson("GET", "/unread", bearerToken = token)
        val raw = data?.get("unreadCount") as? Number
        return raw?.toInt() ?: 0
    }

    /** `POST /api/quills-public/{workspace}/widget/push-devices`. */
    suspend fun registerPushDevice(
        token: String,
        deviceToken: String,
        appId: String,
        provider: AlbusPushProvider = AlbusPushProvider.FCM,
        environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
        platform: String = if (provider == AlbusPushProvider.APNS) "ios" else "android",
    ): AlbusPushRegistrationResult {
        val body = LinkedHashMap<String, Any?>()
        body["token"] = deviceToken
        body["provider"] = provider.wireValue
        body["appId"] = appId
        body["environment"] = environment.wireValue
        body["platform"] = platform
        val data = requestJson(
            method = "POST",
            subpath = "/push-devices",
            bearerToken = token,
            body = body,
        )
        return AlbusPushRegistrationResult(
            registered = data?.get("registered") as? Boolean ?: false,
            pushConfigured = data?.get("pushConfigured") as? Boolean ?: false,
        )
    }

    /** `DELETE /api/quills-public/{workspace}/widget/push-devices`. */
    suspend fun unregisterPushDevice(token: String, deviceToken: String): Boolean {
        val body = LinkedHashMap<String, Any?>()
        body["token"] = deviceToken
        val data = requestJson(
            method = "DELETE",
            subpath = "/push-devices",
            bearerToken = token,
            body = body,
        )
        return data?.get("changed") as? Boolean ?: false
    }

    private suspend fun requestJson(
        method: String,
        subpath: String,
        bearerToken: String? = null,
        body: Map<String, Any?>? = null,
    ): Map<String, Any?>? {
        val headers = LinkedHashMap<String, String>()
        val encodedBody = if (body != null) {
            headers["Content-Type"] = "application/json"
            AlbusJson.encode(body)
        } else {
            null
        }
        if (!bearerToken.isNullOrEmpty()) {
            headers["Authorization"] = "Bearer $bearerToken"
        }
        val response = transport.execute(
            AlbusHttpRequest(
                method = method,
                url = "$widgetBaseUrl$subpath",
                headers = headers,
                body = encodedBody,
            ),
        )
        val parsed = AlbusJson.parseObjectOrNull(response.body)
        if (response.status !in 200..299) {
            val serverMessage = parsed?.get("message") as? String
            val message = if (!serverMessage.isNullOrEmpty()) {
                serverMessage
            } else {
                "Request failed (${response.status})"
            }
            val retryAfterMs = if (response.status == 429) {
                parseRetryAfterMs(response.header("retry-after"), clock()) ?: DEFAULT_RETRY_AFTER_MS
            } else {
                null
            }
            throw AlbusApiException(response.status, message, retryAfterMs)
        }
        return parsed
    }

    companion object {
        val SAFE_WORKSPACE: Regex = Regex("^[A-Za-z0-9_-]{1,200}$")
        const val MIN_RETRY_AFTER_MS: Long = 1_000L
        const val DEFAULT_RETRY_AFTER_MS: Long = 5_000L
        const val MAX_RETRY_AFTER_MS: Long = 300_000L

        internal data class NormalizedUrl(val origin: String, val cleanUrl: String)

        internal fun normalizeInstanceUrl(raw: String): NormalizedUrl {
            val uri = try {
                URI(raw.trim())
            } catch (e: Exception) {
                throw IllegalArgumentException("Albus: invalid instanceUrl", e)
            }
            val origin = extractNormalizedOrigin(uri)
                ?: throw IllegalArgumentException("Albus: instanceUrl must use http:// or https://")
            val rawPath = uri.rawPath ?: ""
            val cleanUrl = "$origin$rawPath".trimEnd('/')
            return NormalizedUrl(origin = origin, cleanUrl = cleanUrl)
        }

        internal fun resolveCustomBaseUrl(baseUrl: String, cleanInstanceUrl: String): String {
            val resolved = try {
                URI("$cleanInstanceUrl/").resolve(baseUrl.trim())
            } catch (e: Exception) {
                throw IllegalArgumentException("Albus: invalid baseUrl", e)
            }
            val origin = extractNormalizedOrigin(resolved)
                ?: throw IllegalArgumentException("Albus: baseUrl must resolve to http:// or https://")
            val rawPath = resolved.rawPath ?: ""
            return "$origin$rawPath".trimEnd('/')
        }

        /** Extracts canonical `scheme://host[:port]` origin (omitting default ports 80/443), or null. */
        fun extractNormalizedOrigin(rawUrl: String): String? {
            if (rawUrl.isBlank()) return null
            val uri = try {
                URI(rawUrl.trim())
            } catch (_: Exception) {
                return null
            }
            return extractNormalizedOrigin(uri)
        }

        internal fun extractNormalizedOrigin(uri: URI): String? {
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            val rawAuthority = uri.rawAuthority ?: return null
            if (rawAuthority.contains('\\')) return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (host.isBlank()) return null
            val port = uri.port
            val includePort = port != -1 &&
                !(scheme == "http" && port == 80) &&
                !(scheme == "https" && port == 443)
            return if (includePort) "$scheme://$host:$port" else "$scheme://$host"
        }

        /** Parses HTTP `Retry-After` header (delta seconds or HTTP-date), clamped to 1s..300s. */
        fun parseRetryAfterMs(header: String?, nowMs: Long = System.currentTimeMillis()): Long? {
            val trimmed = header?.trim()
            if (trimmed.isNullOrEmpty()) return null
            val seconds = trimmed.toDoubleOrNull()
            if (seconds != null && seconds.isFinite() && seconds >= 0.0) {
                return (seconds * 1_000.0).roundToLong().coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
            }
            val dateMs = parseHttpDateMillis(trimmed) ?: return null
            return (dateMs - nowMs).coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
        }

        private val HTTP_DATE_PATTERNS = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy",
        )

        private fun parseHttpDateMillis(value: String): Long? {
            val gmt = TimeZone.getTimeZone("GMT")
            for (pattern in HTTP_DATE_PATTERNS) {
                val format = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = gmt
                    isLenient = false
                }
                val pos = ParsePosition(0)
                val parsed = format.parse(value, pos)
                if (parsed != null && pos.index == value.length) {
                    return parsed.time
                }
            }
            return null
        }

        private fun extractSlugFromConfig(data: Map<String, Any?>?): String? {
            if (data == null) return null
            val configObj = data["config"] as? Map<*, *>
            val workspaceObj = data["workspace"] as? Map<*, *>
            val candidate = when {
                configObj?.get("workspaceSlug") is String -> configObj["workspaceSlug"] as String
                data["workspaceSlug"] is String -> data["workspaceSlug"] as String
                workspaceObj?.get("slug") is String -> workspaceObj["slug"] as String
                else -> null
            }
            return candidate?.takeIf { SAFE_WORKSPACE.matches(it) }
        }

        private fun encodePathSegment(segment: String): String =
            URLEncoder.encode(segment, StandardCharsets.UTF_8.name()).replace("+", "%20")

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    }
}
