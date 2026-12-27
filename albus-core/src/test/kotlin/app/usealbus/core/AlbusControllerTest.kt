package app.usealbus.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalCoroutinesApi::class)
class AlbusControllerTest {
    private val origin = "https://support.acme.test"

    private data class RecordedCall(
        val method: String,
        val url: String,
        val auth: String?,
        val body: Map<String, Any?>?,
    )

    private class MockTransport(
        var workspaceSlug: String = "acme",
        var pushConfigured: Boolean = true,
        var anonymousStatus: Int = 200,
        var anonymousRetryAfter: String? = null,
        var unreadValue: Int = 2,
        var unreadStatus: Int = 200,
        var pushStatus: Int = 200,
        var failFirstUnreadWith401: Boolean = false,
        var failFirstPushWith401: Boolean = false,
        var configGate: CompletableDeferred<Unit>? = null,
        var anonymousGate: CompletableDeferred<Unit>? = null,
        var anonymousStarted: CompletableDeferred<Unit>? = null,
    ) : AlbusHttpTransport {
        val calls = ArrayList<RecordedCall>()
        private var anonCounter = 0
        private var unreadAttempts = 0
        private var pushAttempts = 0

        override suspend fun execute(request: AlbusHttpRequest): AlbusHttpResponse {
            val parsedBody = AlbusJson.parseObjectOrNull(request.body)
            val auth = request.headers.entries.firstOrNull { it.key.equals("authorization", ignoreCase = true) }?.value
            calls.add(RecordedCall(request.method, request.url, auth, parsedBody))

            return when {
                request.method == "GET" && request.url.endsWith("/config.json") -> {
                    configGate?.await()
                    AlbusHttpResponse(
                        status = 200,
                        body = """{"enabled":true,"config":{"workspaceSlug":"$workspaceSlug"}}""",
                    )
                }
                request.method == "POST" && request.url.endsWith("/anonymous-session") -> {
                    anonymousStarted?.complete(Unit)
                    anonymousGate?.await()
                    if (anonymousStatus != 200) {
                        val hdrs = if (anonymousRetryAfter != null) mapOf("Retry-After" to anonymousRetryAfter!!) else emptyMap()
                        AlbusHttpResponse(anonymousStatus, hdrs, """{"message":"Rate limited"}""")
                    } else {
                        anonCounter += 1
                        AlbusHttpResponse(200, body = """{"sessionToken":"wgs_anon_$anonCounter"}""")
                    }
                }
                request.method == "POST" && request.url.endsWith("/identify") -> {
                    AlbusHttpResponse(
                        status = 200,
                        body = """{"sessionToken":"wgs_identified_1","user":{"id":"cust_1","name":"Ada Lovelace","email":"ada@acme.test","avatarUrl":null}}""",
                    )
                }
                request.method == "DELETE" && request.url.endsWith("/session") -> {
                    AlbusHttpResponse(200, body = """{"revoked":true}""")
                }
                request.method == "GET" && request.url.endsWith("/unread") -> {
                    unreadAttempts += 1
                    if (failFirstUnreadWith401 && unreadAttempts == 1) {
                        AlbusHttpResponse(401, body = """{"message":"Expired"}""")
                    } else if (unreadStatus != 200) {
                        AlbusHttpResponse(unreadStatus, body = """{"message":"Unauthorized"}""")
                    } else {
                        AlbusHttpResponse(200, body = """{"unreadCount":$unreadValue}""")
                    }
                }
                request.method == "POST" && request.url.endsWith("/push-devices") -> {
                    pushAttempts += 1
                    if (failFirstPushWith401 && pushAttempts == 1) {
                        AlbusHttpResponse(401, body = """{"message":"Expired"}""")
                    } else if (pushStatus != 200) {
                        AlbusHttpResponse(pushStatus, body = """{"message":"Unauthorized"}""")
                    } else {
                        AlbusHttpResponse(
                            status = 200,
                            body = """{"registered":true,"pushConfigured":$pushConfigured}""",
                        )
                    }
                }
                request.method == "DELETE" && request.url.endsWith("/push-devices") -> {
                    AlbusHttpResponse(200, body = """{"changed":true}""")
                }
                else -> AlbusHttpResponse(404, body = """{"message":"Not found"}""")
            }
        }
    }

    @Test
    fun `persists 7 day session merges previousToken in header and body on identify re registers push unregisters on logout and never logs secrets`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var now = 1_700_000_000_000L
        val storage = InMemoryAlbusStorage()
        val transport = MockTransport()
        val logs = ArrayList<Triple<AlbusLogLevel, String, Map<String, Any?>>>()
        val logger = AlbusLogger { level, msg, details -> logs.add(Triple(level, msg, details)) }

        // First launch: mints anonymous session and registers FCM push device
        val sdk1 = AlbusController(transport = transport, logger = logger, clock = { now }, coroutineScope = scope)
        sdk1.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme", debug = true),
            storage = storage,
        )
        val pushRes = sdk1.setPushToken(
            token = "raw-fcm-secret-token",
            appId = "com.acme.android",
        )
        assertEquals(AlbusPushRegistrationResult(registered = true, pushConfigured = true), pushRes)
        assertEquals(1, transport.calls.count { it.url.endsWith("/anonymous-session") })

        val pushCall = transport.calls.first { it.method == "POST" && it.url.endsWith("/push-devices") }
        assertEquals("Bearer wgs_anon_1", pushCall.auth)
        assertEquals("raw-fcm-secret-token", pushCall.body?.get("token"))
        assertEquals("fcm", pushCall.body?.get("provider"))
        assertEquals("com.acme.android", pushCall.body?.get("appId"))
        assertEquals("production", pushCall.body?.get("environment"))
        assertEquals("android", pushCall.body?.get("platform"))

        // Second launch with same storage reuses persisted anonymous session without re-minting
        val sdk2 = AlbusController(transport = transport, logger = logger, clock = { now }, coroutineScope = scope)
        sdk2.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme", debug = true),
            storage = storage,
        )
        assertEquals(2, sdk2.getUnreadCount())
        assertEquals(1, transport.calls.count { it.url.endsWith("/anonymous-session") })

        // Identify passes previousToken BOTH as Authorization Bearer header AND body.previousToken
        val identified = sdk2.identify("signed-jwt-secret")
        assertTrue(identified.success)
        assertEquals("ada@acme.test", identified.user?.email)

        val identifyCall = transport.calls.first { it.url.endsWith("/identify") }
        assertEquals("Bearer wgs_anon_1", identifyCall.auth)
        assertEquals("signed-jwt-secret", identifyCall.body?.get("ssoToken"))
        assertEquals("wgs_anon_1", identifyCall.body?.get("previousToken"))

        // Push device is automatically re-registered under the new identified token
        val pushCalls = transport.calls.filter { it.method == "POST" && it.url.endsWith("/push-devices") }
        assertEquals(2, pushCalls.size)
        assertEquals("Bearer wgs_identified_1", pushCalls[1].auth)

        // Logout unregisters push, revokes session, clears versioned storage key, resets unread to 0
        val unreadUpdates = ArrayList<Int>()
        sdk2.onUnreadCountChange { unreadUpdates.add(it) }
        sdk2.logout()
        val unregCall = transport.calls.first { it.method == "DELETE" && it.url.endsWith("/push-devices") }
        assertEquals("Bearer wgs_identified_1", unregCall.auth)
        assertEquals("raw-fcm-secret-token", unregCall.body?.get("token"))
        assertTrue(transport.calls.any { it.method == "DELETE" && it.url.endsWith("/session") })
        assertNull(sdk2.getSnapshot().session)
        assertEquals(listOf(0), unreadUpdates)

        val realKey = AlbusSessionStore.sessionStorageKey(origin, "acme")
        assertNull(storage.getItem(realKey))

        // 8-day expired anonymous session is evicted and re-minted on next launch
        val eightDaysAgo = now - 8L * 24 * 60 * 60 * 1000
        storage.setItem(
            realKey,
            AlbusJson.encode(
                mapOf(
                    "token" to "wgs_stale_8d",
                    "identified" to false,
                    "user" to null,
                    "savedAt" to eightDaysAgo,
                ),
            ),
        )
        val sdk3 = AlbusController(transport = transport, logger = logger, clock = { now }, coroutineScope = scope)
        sdk3.configure(AlbusConfiguration(instanceUrl = origin, workspace = "acme"), storage = storage)
        sdk3.setPushToken("tok-fresh", appId = "com.acme.android")
        assertEquals(2, transport.calls.count { it.url.endsWith("/anonymous-session") })
        assertFalse(transport.calls.any { it.auth == "Bearer wgs_stale_8d" })
        val persistedAfter = AlbusJson.parseObjectOrNull(storage.getItem(realKey))
        assertEquals("wgs_anon_2", persistedAfter?.get("token"))

        // Debug logs never leak tokens or secrets
        val allLogText = logs.joinToString("\n") { "${it.second} ${it.third}" }
        assertFalse(allLogText.contains("wgs_anon_1"))
        assertFalse(allLogText.contains("wgs_identified_1"))
        assertFalse(allLogText.contains("signed-jwt-secret"))
        assertFalse(allLogText.contains("raw-fcm-secret-token"))
        assertEquals(
            mapOf("workspace" to "acme"),
            AlbusController.scrubLogDetails(
                mapOf(
                    "workspace" to "acme",
                    "ssoToken" to "secret",
                    "apiKey" to "secret",
                    "authHeader" to "Bearer x",
                    "clientSecret" to "s",
                ),
            ),
        )
        scope.advanceUntilIdle()
    }

    @Test
    fun `warns on in memory storage handles pushConfigured false recovers anonymous 401 emits SESSION_EXPIRED on identified 401 and enforces 429 backoff`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var now = 1_700_000_000_000L
        val warnings = ArrayList<String>()
        val logger = AlbusLogger { level, msg, _ ->
            if (level == AlbusLogLevel.WARN) warnings.add(msg)
        }

        // In-memory warning + pushConfigured = false
        val unconfiguredNet = MockTransport(pushConfigured = false)
        val sdk = AlbusController(transport = unconfiguredNet, logger = logger, clock = { now }, coroutineScope = scope)
        sdk.configure(AlbusConfiguration(instanceUrl = origin, workspace = "acme"))
        assertTrue(warnings.any { it.contains("in-memory storage", ignoreCase = true) })

        val pushRes = sdk.setPushToken("tok-1", appId = "com.acme.android")
        assertEquals(AlbusPushRegistrationResult(registered = true, pushConfigured = false), pushRes)

        // Anonymous 401 recovery on getUnreadCount AND setPushToken
        val recoverNet = MockTransport(
            unreadValue = 5,
            failFirstUnreadWith401 = true,
            failFirstPushWith401 = true,
        )
        val recoverSdk = AlbusController(transport = recoverNet, clock = { now }, coroutineScope = scope)
        recoverSdk.configure(AlbusConfiguration(instanceUrl = origin, workspace = "acme"), storage = InMemoryAlbusStorage())
        val recoveredPush = recoverSdk.setPushToken("tok-anon-recover", appId = "com.acme.android")
        assertTrue(recoveredPush.registered)
        assertEquals(5, recoverSdk.getUnreadCount())
        assertEquals(3, recoverNet.calls.count { it.url.endsWith("/anonymous-session") })

        // Identified 401 emits SESSION_EXPIRED without silent downgrade to anonymous
        val errors = ArrayList<AlbusError>()
        recoverSdk.on { if (it is AlbusEvent.Error) errors.add(it.error) }
        recoverSdk.identify("valid-jwt")
        recoverNet.pushStatus = 401
        recoverNet.unreadStatus = 401

        val ex = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking {
                recoverSdk.setPushToken("tok-id-expired", appId = "com.acme.android")
            }
        }
        assertTrue(ex.message!!.contains("Identified session expired"))
        assertTrue(errors.any { it.code == "SESSION_EXPIRED" })
        assertNull(recoverSdk.getSnapshot().session)

        // Identified 401 on getUnreadCount also emits SESSION_EXPIRED
        errors.clear()
        recoverSdk.identify("valid-jwt-2")
        recoverSdk.getUnreadCount()
        assertTrue(errors.any { it.code == "SESSION_EXPIRED" })
        assertNull(recoverSdk.getSnapshot().session)

        // 429 Retry-After (seconds) enforces backoff without hammering server
        val rlNet = MockTransport(anonymousStatus = 429, anonymousRetryAfter = "30")
        val rlSdk = AlbusController(transport = rlNet, clock = { now }, coroutineScope = scope)
        rlSdk.configure(AlbusConfiguration(instanceUrl = origin, workspace = "acme"), storage = InMemoryAlbusStorage())
        assertThrows(AlbusApiException::class.java) {
            kotlinx.coroutines.runBlocking { rlSdk.setPushToken("tok-rl-1", appId = "com.acme.android") }
        }
        val secondErr = assertThrows(AlbusApiException::class.java) {
            kotlinx.coroutines.runBlocking { rlSdk.setPushToken("tok-rl-2", appId = "com.acme.android") }
        }
        assertEquals(429, secondErr.status)
        assertTrue(secondErr.message.contains("rate limited", ignoreCase = true))
        assertEquals(1, rlNet.calls.count { it.url.endsWith("/anonymous-session") })

        // Advance past 30s backoff + test HTTP-date Retry-After
        now += 31_000L
        val rfc1123 = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        rlNet.anonymousRetryAfter = rfc1123.format(Date(now + 10_000L))
        assertThrows(AlbusApiException::class.java) {
            kotlinx.coroutines.runBlocking { rlSdk.setPushToken("tok-rl-3", appId = "com.acme.android") }
        }
        assertEquals(2, rlNet.calls.count { it.url.endsWith("/anonymous-session") })
        now += 11_000L
        rlNet.anonymousStatus = 200
        assertTrue(rlSdk.setPushToken("tok-rl-4", appId = "com.acme.android").registered)
        assertEquals(3, rlNet.calls.count { it.url.endsWith("/anonymous-session") })
        scope.advanceUntilIdle()
    }

    @Test
    fun `handlePush awaits canonical workspaceSlug from config json and respects shouldShowForeground`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val gate = CompletableDeferred<Unit>()
        val transport = MockTransport(workspaceSlug = "acme-slug", configGate = gate)
        val sdk = AlbusController(transport = transport, coroutineScope = scope)
        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "ws_id_12345"),
            storage = InMemoryAlbusStorage(),
        )

        val fcmPayload = mapOf(
            "quills_v" to "1",
            "workspace" to "acme-slug",
            "conversation_id" to "conv_123",
            "message_id" to "msg_456",
        )
        val otherConvPayload = mapOf(
            "quills_v" to "1",
            "workspace" to "acme-slug",
            "conversation_id" to "conv_789",
            "message_id" to "msg_012",
        )

        assertTrue(sdk.isAlbusPush(fcmPayload))
        assertTrue(sdk.shouldShowForeground(fcmPayload))

        val opened = ArrayList<AlbusPresentOptions>()
        sdk.on { if (it is AlbusEvent.Open) opened.add(it.options) }

        // Release config.json resolution so handlePush can await the canonical slug
        gate.complete(Unit)
        scope.advanceUntilIdle()

        assertTrue(sdk.handlePush(fcmPayload))
        assertEquals(
            listOf(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_123")),
            opened,
        )
        // Messenger is open on conv_123 -> suppress conv_123, show conv_789
        assertFalse(sdk.shouldShowForeground(fcmPayload))
        assertTrue(sdk.shouldShowForeground(otherConvPayload))

        // Unrelated workspace is ignored
        assertFalse(
            sdk.handlePush(
                mapOf(
                    "quills_v" to "1",
                    "workspace" to "different-ws",
                    "conversation_id" to "conv_1",
                    "message_id" to "msg_1",
                ),
            ),
        )
        scope.advanceUntilIdle()
    }

    @Test
    fun `does not clobber fresh anonymous session with stale queued commands after closed identify and logout`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val transport = MockTransport()
        val sdk = AlbusController(transport = transport, coroutineScope = scope)
        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme"),
            storage = InMemoryAlbusStorage(),
        )

        // Mutate auth while WebView is closed
        val identified = sdk.identify("signed-jwt-closed")
        assertTrue(identified.success)
        sdk.logout()

        // Present, attach WebView, emit ready
        val injected = ArrayList<String>()
        sdk.present(AlbusPresentOptions(view = AlbusView.MESSAGES))
        sdk.attachWebView { injected.add(it) }
        sdk.handleWebViewMessage(
            """{"type":"ready","data":{}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        scope.advanceUntilIdle()

        val freshSessionScript = AlbusBridge.buildNativeCommandScript(
            AlbusNativeCommand.Session(token = "wgs_anon_1"),
        )
        val clearSessionScript = AlbusBridge.buildNativeCommandScript(
            AlbusNativeCommand.Session(token = null),
        )
        assertTrue(injected.contains(freshSessionScript))
        assertFalse(injected.contains(clearSessionScript))
        assertFalse(injected.any { it.contains("wgs_identified_1") })
    }

    @Test
    fun `keeps url stable while open injects live commands enforces fail closed bridge and refreshes on foreground`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val transport = MockTransport(unreadValue = 7)
        val externalUrls = ArrayList<String>()
        val sdk = AlbusController(transport = transport, coroutineScope = scope)
        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme"),
            storage = InMemoryAlbusStorage(),
            onOpenExternalUrl = { externalUrls.add(it) },
        )

        val injected = ArrayList<String>()
        sdk.present(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_1"))
        val initialUrl = sdk.getSnapshot().url
        assertNotNull(initialUrl)

        sdk.attachWebView { injected.add(it) }
        sdk.handleWebViewMessage("""{"type":"ready","data":{}}""", "$origin/api/quills-public/acme/widget/native")
        scope.advanceUntilIdle()

        // Updating conversationId, locale, theme, metadata while open must NOT alter snapshot.url
        sdk.present(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_2"))
        sdk.setLocale("fr")
        sdk.setTheme(AlbusTheme.DARK)
        sdk.setMetadata(mapOf("plan" to "pro"))
        assertEquals(initialUrl, sdk.getSnapshot().url)
        assertTrue(
            injected.contains(
                AlbusBridge.buildNativeCommandScript(
                    AlbusNativeCommand.Open(AlbusPresentOptions(view = AlbusView.MESSAGES, conversationId = "conv_2")),
                ),
            ),
        )
        assertTrue(injected.contains(AlbusBridge.buildNativeCommandScript(AlbusNativeCommand.Locale("fr"))))
        assertTrue(injected.contains(AlbusBridge.buildNativeCommandScript(AlbusNativeCommand.Theme(AlbusTheme.DARK))))
        assertTrue(
            injected.contains(
                AlbusBridge.buildNativeCommandScript(AlbusNativeCommand.Metadata(mapOf("plan" to "pro"))),
            ),
        )

        // Fail-closed origin check + trusted unread/navigate/close events + throwing listener isolation
        val unreadUpdates = ArrayList<Int>()
        sdk.on { throw RuntimeException("consumer bug") }
        sdk.onUnreadCountChange { unreadUpdates.add(it) }

        sdk.handleWebViewMessage("""{"type":"unread","data":{"count":99}}""", null)
        sdk.handleWebViewMessage("""{"type":"unread","data":{"count":98}}""", "https://evil.test/native")
        sdk.handleWebViewMessage("""{"type":"unread","data":{"count":4}}""", "$origin/api/quills-public/acme/widget/native")
        assertEquals(listOf(4), unreadUpdates)

        sdk.handleWebViewMessage(
            """{"type":"navigate","data":{"url":"javascript:alert(1)"}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        sdk.handleWebViewMessage(
            """{"type":"navigate","data":{"url":"file:///etc/passwd"}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        sdk.handleWebViewMessage(
            """{"type":"navigate","data":{"url":"https://docs.acme.test/guide"}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        assertEquals(listOf("https://docs.acme.test/guide"), externalUrls)

        // Foreground refresh updates unread without polling
        assertEquals(7, sdk.handleAppForeground())
        assertEquals(listOf(4, 7), unreadUpdates)

        // WebView close event updates visibility
        sdk.handleWebViewMessage("""{"type":"close","data":{}}""", "$origin/api/quills-public/acme/widget/native")
        assertFalse(sdk.getSnapshot().visible)
        scope.advanceUntilIdle()
    }

    @Test
    fun `bridge SESSION_EXPIRED re mints for anonymous sessions and emits SESSION_EXPIRED without downgrade for identified sessions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val transport = MockTransport()
        val sdk = AlbusController(transport = transport, coroutineScope = scope)
        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme"),
            storage = InMemoryAlbusStorage(),
        )

        val injected = ArrayList<String>()
        val errors = ArrayList<AlbusError>()
        sdk.on { if (it is AlbusEvent.Error) errors.add(it.error) }
        sdk.present(AlbusPresentOptions(view = AlbusView.MESSAGES))
        sdk.attachWebView { injected.add(it) }
        sdk.handleWebViewMessage("""{"type":"ready","data":{}}""", "$origin/api/quills-public/acme/widget/native")
        scope.advanceUntilIdle()
        assertEquals("wgs_anon_1", sdk.getSnapshot().session?.token)

        // Anonymous SESSION_EXPIRED from WebView clears and re-mints fresh anonymous session
        sdk.handleWebViewMessage(
            """{"type":"identify","data":{"success":false,"error":"SESSION_EXPIRED"}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        scope.advanceUntilIdle()
        assertEquals("wgs_anon_2", sdk.getSnapshot().session?.token)
        assertTrue(errors.none { it.code == "SESSION_EXPIRED" })
        assertTrue(
            injected.contains(
                AlbusBridge.buildNativeCommandScript(AlbusNativeCommand.Session(token = "wgs_anon_2")),
            ),
        )

        // Identified SESSION_EXPIRED from WebView emits SESSION_EXPIRED without minting anonymous
        sdk.identify("valid-jwt")
        assertEquals("wgs_identified_1", sdk.getSnapshot().session?.token)
        sdk.handleWebViewMessage(
            """{"type":"identify","data":{"success":false,"error":"SESSION_EXPIRED"}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        scope.advanceUntilIdle()
        assertNull(sdk.getSnapshot().session)
        assertTrue(errors.any { it.code == "SESSION_EXPIRED" })
        assertEquals(2, transport.calls.count { it.url.endsWith("/anonymous-session") })
    }

    @Test
    fun `validates blank tokens and supports callback overloads`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val transport = MockTransport(unreadValue = 3)
        val sdk = AlbusController(transport = transport, coroutineScope = scope)

        assertThrows(IllegalStateException::class.java) {
            sdk.present()
        }

        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme"),
            storage = InMemoryAlbusStorage(),
        )

        // Blank ssoToken returns failure without emitting IDENTIFY_FAILED error
        val errors = ArrayList<AlbusError>()
        sdk.on { if (it is AlbusEvent.Error) errors.add(it.error) }
        val blankIdentify = sdk.identify("   ")
        assertFalse(blankIdentify.success)
        assertEquals("ssoToken is required", blankIdentify.error)
        assertTrue(errors.isEmpty())

        // Callback overloads deliver results cleanly
        var cbIdentify: AlbusIdentifyResult? = null
        sdk.identify("jwt-cb") { value, _ -> cbIdentify = value }
        scope.advanceUntilIdle()
        assertEquals(true, cbIdentify?.success)

        var cbUnread: Int? = null
        sdk.getUnreadCount { value, _ -> cbUnread = value }
        scope.advanceUntilIdle()
        assertEquals(3, cbUnread)

        var cbPush: AlbusPushRegistrationResult? = null
        sdk.setPushToken("fcm-cb", appId = "com.acme.android") { value, _ -> cbPush = value }
        scope.advanceUntilIdle()
        assertEquals(true, cbPush?.registered)

        var cbLogoutCalled = false
        sdk.logout { value, error ->
            if (value != null && error == null) cbLogoutCalled = true
        }
        scope.advanceUntilIdle()
        assertTrue(cbLogoutCalled)
    }

    @Test
    fun `logout racing with in flight syncSessionToWebView never persists or re injects stale token`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val storage = InMemoryAlbusStorage()
        val transport = MockTransport(anonymousStarted = started, anonymousGate = gate)
        val sdk = AlbusController(transport = transport, coroutineScope = scope)
        sdk.configure(
            AlbusConfiguration(instanceUrl = origin, workspace = "acme"),
            storage = storage,
        )

        val injected = ArrayList<String>()
        sdk.present(AlbusPresentOptions(view = AlbusView.MESSAGES))
        sdk.attachWebView { injected.add(it) }
        // Triggers syncSessionToWebView() -> suspends in mintAnonymousSession()
        sdk.handleWebViewMessage(
            """{"type":"ready","data":{}}""",
            "$origin/api/quills-public/acme/widget/native",
        )
        scope.advanceUntilIdle()
        assertTrue(started.isCompleted)

        // User logs out while anonymous session mint is still in flight
        val logoutJob = scope.launch { sdk.logout() }
        scope.advanceUntilIdle()

        // Now complete the in-flight mintAnonymousSession response
        gate.complete(Unit)
        scope.advanceUntilIdle()
        logoutJob.join()

        assertNull(sdk.getSnapshot().session)
        assertNull(storage.getItem(AlbusSessionStore.sessionStorageKey(origin, "acme")))
        assertFalse(injected.any { it.contains("wgs_anon_1") })
    }
}
