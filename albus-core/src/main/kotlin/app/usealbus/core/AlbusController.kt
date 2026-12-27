package app.usealbus.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Core stateful Albus SDK controller.
 *
 * Pure Kotlin/JVM and fully instantiable for isolated unit tests; wrapped on Android by the
 * `Albus` singleton and `AlbusMessengerView` / `AlbusMessengerActivity`.
 */
class AlbusController(
    private val transport: AlbusHttpTransport = HttpUrlConnectionTransport(),
    private val logger: AlbusLogger = DefaultAlbusLogger,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val stateLock = Any()
    private val sessionMutex = Mutex()
    private val commands = WebViewCommandQueue()
    private val eventListeners = CopyOnWriteArraySet<(AlbusEvent) -> Unit>()
    private val snapshotListeners = CopyOnWriteArraySet<() -> Unit>()

    private var config: AlbusConfiguration? = null
    private var api: AlbusApiClient? = null
    private var store: AlbusSessionStore? = null
    private var onOpenExternalUrl: ((String) -> Unit)? = null

    private var visible: Boolean = false
    private var mountedUrl: String? = null
    private var presentOptions: AlbusPresentOptions? = null
    private var activeConversationId: String? = null
    private var unreadCount: Int = 0
    private var locale: String? = null
    private var theme: AlbusTheme? = null
    private var metadata: LinkedHashMap<String, String?>? = null
    private var session: AlbusStoredSession? = null
    private var pushRecord: AlbusStoredPushRecord? = null
    private var workspaceSlug: String? = null
    private var slugDeferred: Deferred<String?>? = null
    private var sessionGeneration: Long = 0L

    fun configure(
        configuration: AlbusConfiguration,
        storage: AlbusStorage? = null,
        onOpenExternalUrl: ((String) -> Unit)? = null,
    ) {
        val nextApi = AlbusApiClient(configuration, transport, clock)
        val effectiveStorage = if (storage == null) {
            logger.log(
                AlbusLogLevel.WARN,
                "No persistent storage adapter configured; using in-memory storage. Sessions will not persist across app restarts.",
                emptyMap(),
            )
            InMemoryAlbusStorage()
        } else {
            storage
        }
        val nextStore = AlbusSessionStore(
            storage = effectiveStorage,
            origin = nextApi.instanceOrigin,
            workspace = nextApi.workspace,
            clock = clock,
        )

        synchronized(stateLock) {
            config = configuration
            api = nextApi
            store = nextStore
            this.onOpenExternalUrl = onOpenExternalUrl
            visible = false
            mountedUrl = null
            presentOptions = null
            activeConversationId = null
            unreadCount = 0
            locale = configuration.locale
            theme = configuration.theme
            metadata = null
            session = null
            pushRecord = null
            workspaceSlug = null
            sessionGeneration += 1L
            commands.reset()
            slugDeferred = coroutineScope.async {
                val slug = nextApi.fetchWorkspaceSlug()
                synchronized(stateLock) {
                    if (api === nextApi && slug != null) {
                        workspaceSlug = slug
                    }
                }
                slug
            }
        }

        debugLog(
            "configured",
            mapOf("workspace" to nextApi.workspace, "origin" to nextApi.instanceOrigin),
        )
        notifySnapshot()
    }

    /**
     * Identifies the customer with a server-signed `ssoToken` JWT.
     * Never sign `ssoToken` on-device; always mint it on your backend using your widget secret.
     */
    suspend fun identify(ssoToken: String): AlbusIdentifyResult {
        val (currentApi, currentStore, capturedGen) = synchronized(stateLock) {
            val a = api
            val s = store
            check(a != null && s != null) {
                "Albus: call configure(AlbusConfiguration(instanceUrl, workspace)) first"
            }
            Triple(a, s, sessionGeneration)
        }
        val trimmed = ssoToken.trim()
        if (trimmed.isEmpty()) {
            val error = "ssoToken is required"
            emitEvent(AlbusEvent.Identify(success = false, user = null, anonymous = false, error = error))
            return AlbusIdentifyResult(success = false, user = null, error = error)
        }

        var mergedAnonymous = false
        var newSession: AlbusStoredSession? = null
        var failureMessage: String? = null
        var invalidated = false

        sessionMutex.withLock {
            if (!isCurrentGeneration(currentApi, capturedGen)) {
                invalidated = true
                return@withLock
            }
            val existing = synchronized(stateLock) { session } ?: currentStore.loadSession()
            val previousToken = if (existing != null && !existing.identified) existing.token else null
            mergedAnonymous = previousToken != null
            try {
                val res = currentApi.identify(trimmed, previousToken)
                if (!isCurrentGeneration(currentApi, capturedGen)) {
                    invalidated = true
                    return@withLock
                }
                val identified = AlbusStoredSession(
                    token = res.token,
                    identified = true,
                    user = res.user,
                    savedAt = clock(),
                )
                currentStore.saveSession(identified)
                val cachedPush = synchronized(stateLock) { pushRecord } ?: currentStore.loadPush()
                if (cachedPush != null) {
                    runCatching {
                        currentApi.registerPushDevice(
                            token = res.token,
                            deviceToken = cachedPush.token,
                            appId = cachedPush.appId,
                            provider = cachedPush.provider,
                            environment = cachedPush.environment,
                        )
                    }
                }
                val committed = synchronized(stateLock) {
                    if (api === currentApi && sessionGeneration == capturedGen) {
                        session = identified
                        if (cachedPush != null) pushRecord = cachedPush
                        true
                    } else {
                        false
                    }
                }
                if (committed) {
                    newSession = identified
                } else {
                    currentStore.clearSession()
                    invalidated = true
                }
            } catch (e: Throwable) {
                failureMessage = e.message ?: "Identify failed"
            }
        }

        if (invalidated) {
            val msg = "Session changed during identify"
            return AlbusIdentifyResult(success = false, user = null, error = msg)
        }

        val identifiedSession = newSession
        if (identifiedSession == null) {
            val msg = failureMessage ?: "Identify failed"
            val result = AlbusIdentifyResult(success = false, user = null, error = msg)
            emitEvent(AlbusEvent.Identify(success = false, user = null, anonymous = false, error = msg))
            emitEvent(AlbusEvent.Error(AlbusError(code = "IDENTIFY_FAILED", message = msg)))
            return result
        }

        val shouldInject = synchronized(stateLock) {
            api === currentApi && session === identifiedSession && sessionGeneration == capturedGen
        }
        if (shouldInject) {
            commands.sendIfReady(
                AlbusNativeCommand.Session(
                    token = identifiedSession.token,
                    user = identifiedSession.user,
                    includeUser = identifiedSession.user != null,
                ),
            )
        }
        debugLog("identified customer", mapOf("mergedAnonymous" to mergedAnonymous))
        emitEvent(
            AlbusEvent.Identify(
                success = true,
                user = identifiedSession.user,
                anonymous = false,
            ),
        )
        notifySnapshot()
        coroutineScope.launch { runCatching { getUnreadCount() } }
        return AlbusIdentifyResult(success = true, user = identifiedSession.user)
    }

    fun identify(ssoToken: String, callback: AlbusResultCallback<AlbusIdentifyResult>) {
        coroutineScope.launch {
            try {
                callback.onComplete(identify(ssoToken), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    /** Unregisters push device, revokes session, clears storage and pending queue, and resets unread. */
    suspend fun logout() {
        val (currentApi, currentStore) = requireConfigured()
        // Advance generation immediately so any in-flight syncSessionToWebView()/identify()
        // cannot persist or re-inject a stale session token once it finishes network I/O.
        synchronized(stateLock) {
            sessionGeneration += 1L
        }
        val wasVisible: Boolean

        sessionMutex.withLock {
            val active = synchronized(stateLock) { session } ?: currentStore.loadSession()
            val storedPush = synchronized(stateLock) { pushRecord } ?: currentStore.loadPush()
            if (active != null && storedPush != null) {
                runCatching { currentApi.unregisterPushDevice(active.token, storedPush.token) }
            }
            if (active != null) {
                currentApi.revokeSession(active.token)
            }
            currentStore.clearSession()
            wasVisible = synchronized(stateLock) {
                val prevVisible = visible
                session = null
                presentOptions = null
                visible = false
                mountedUrl = null
                activeConversationId = null
                sessionGeneration += 1L
                prevVisible
            }
        }

        commands.sendIfReady(AlbusNativeCommand.Session(token = null))
        commands.clearPending()
        setUnread(0)
        if (wasVisible) emitEvent(AlbusEvent.Close)
        debugLog("logged out")
        notifySnapshot()
    }

    fun logout(callback: AlbusResultCallback<Unit>) {
        coroutineScope.launch {
            try {
                logout()
                callback.onComplete(Unit, null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    /** Presents the messenger or updates the open view/conversation when already visible. */
    fun present(options: AlbusPresentOptions = AlbusPresentOptions()) {
        requireConfigured()
        val shouldSendOpen = synchronized(stateLock) {
            val wasVisible = visible
            presentOptions = options
            activeConversationId = options.conversationId
            visible = true
            if (!wasVisible || mountedUrl == null) {
                mountedUrl = computeMountedUrlLocked()
                false
            } else {
                true
            }
        }
        if (shouldSendOpen) {
            commands.sendIfReady(AlbusNativeCommand.Open(options))
        }
        emitEvent(AlbusEvent.Open(options))
        notifySnapshot()
    }

    /** Dismisses the currently visible messenger. */
    fun dismiss() {
        val wasVisible = synchronized(stateLock) {
            if (!visible) return
            visible = false
            mountedUrl = null
            activeConversationId = null
            true
        }
        if (!wasVisible) return
        commands.sendIfReady(AlbusNativeCommand.Close)
        emitEvent(AlbusEvent.Close)
        notifySnapshot()
    }

    /** Fetches the latest unread count, automatically recovering expired anonymous sessions on 401. */
    suspend fun getUnreadCount(): Int {
        val (currentApi, currentStore, capturedGen) = synchronized(stateLock) {
            val a = api
            val s = store
            if (a == null || s == null) return unreadCount
            Triple(a, s, sessionGeneration)
        }

        var expiredIdentified = false
        var fetchedCount: Int? = null

        sessionMutex.withLock {
            if (!isCurrentGeneration(currentApi, capturedGen)) return@withLock
            val active = synchronized(stateLock) { session } ?: currentStore.loadSession()
            if (active == null) {
                synchronized(stateLock) {
                    if (api === currentApi && sessionGeneration == capturedGen) session = null
                }
                return@withLock
            }
            try {
                val count = currentApi.getUnreadCount(active.token)
                if (!isCurrentGeneration(currentApi, capturedGen)) return@withLock
                synchronized(stateLock) { session = active }
                fetchedCount = count
            } catch (error: Throwable) {
                if (!isCurrentGeneration(currentApi, capturedGen)) return@withLock
                if (!isUnauthorized(error)) {
                    synchronized(stateLock) { session = active }
                    return@withLock
                }
                currentStore.clearSession()
                if (active.identified) {
                    synchronized(stateLock) { session = null }
                    expiredIdentified = true
                    return@withLock
                }
                try {
                    val fresh = ensureActiveSessionLocked(
                        currentApi = currentApi,
                        currentStore = currentStore,
                        current = null,
                        canCommit = { isCurrentGeneration(currentApi, capturedGen) },
                    )?.first ?: return@withLock
                    val count = currentApi.getUnreadCount(fresh.token)
                    if (!isCurrentGeneration(currentApi, capturedGen)) return@withLock
                    synchronized(stateLock) { session = fresh }
                    fetchedCount = count
                } catch (_: Throwable) {
                    if (isCurrentGeneration(currentApi, capturedGen)) {
                        synchronized(stateLock) { session = null }
                    }
                }
            }
        }

        if (expiredIdentified && isCurrentGeneration(currentApi, capturedGen)) {
            emitSessionExpired()
            notifySnapshot()
            return synchronized(stateLock) { unreadCount }
        }
        if (fetchedCount != null && isCurrentGeneration(currentApi, capturedGen)) {
            setUnread(fetchedCount!!)
            return fetchedCount!!
        }
        return synchronized(stateLock) { unreadCount }
    }

    fun getUnreadCount(callback: AlbusResultCallback<Int>) {
        coroutineScope.launch {
            try {
                callback.onComplete(getUnreadCount(), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    fun onUnreadCountChange(handler: (Int) -> Unit): AlbusSubscription =
        on { event ->
            if (event is AlbusEvent.Unread) handler(event.count)
        }

    /** Refreshes unread count when the host app returns to the foreground. */
    suspend fun handleAppForeground(): Int = getUnreadCount()

    fun handleAppForeground(callback: AlbusResultCallback<Int>) {
        coroutineScope.launch {
            try {
                callback.onComplete(handleAppForeground(), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    /**
     * Registers a native device push token (`fcm` by default on Android) with the Albus backend,
     * minting an anonymous session if needed and recovering 401 anonymous sessions automatically.
     */
    suspend fun setPushToken(
        token: String,
        appId: String,
        provider: AlbusPushProvider = AlbusPushProvider.FCM,
        environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
    ): AlbusPushRegistrationResult {
        val (currentApi, currentStore, capturedGen) = synchronized(stateLock) {
            val a = api
            val s = store
            check(a != null && s != null) {
                "Albus: call configure(AlbusConfiguration(instanceUrl, workspace)) first"
            }
            Triple(a, s, sessionGeneration)
        }
        val trimmedToken = token.trim()
        require(trimmedToken.isNotEmpty()) { "Albus: push token must be a non-empty string" }
        val trimmedAppId = appId.trim()
        require(trimmedAppId.isNotEmpty()) { "Albus: appId must be a non-empty string" }

        val record = AlbusStoredPushRecord(
            token = trimmedToken,
            provider = provider,
            appId = trimmedAppId,
            environment = environment,
        )
        currentStore.savePush(record)

        var expiredIdentified = false
        var result: AlbusPushRegistrationResult? = null

        sessionMutex.withLock {
            if (!isCurrentGeneration(currentApi, capturedGen)) {
                throw IllegalStateException("Session changed during push registration")
            }
            val existing = synchronized(stateLock) { session }
            val (activeSession, _) = ensureActiveSessionLocked(
                currentApi = currentApi,
                currentStore = currentStore,
                current = existing,
                canCommit = { isCurrentGeneration(currentApi, capturedGen) },
            ) ?: throw IllegalStateException("Session changed during push registration")
            try {
                val res = currentApi.registerPushDevice(
                    token = activeSession.token,
                    deviceToken = trimmedToken,
                    appId = trimmedAppId,
                    provider = provider,
                    environment = environment,
                )
                if (!isCurrentGeneration(currentApi, capturedGen)) {
                    throw IllegalStateException("Session changed during push registration")
                }
                synchronized(stateLock) {
                    session = activeSession
                    pushRecord = record
                }
                result = res
            } catch (error: Throwable) {
                if (!isUnauthorized(error)) {
                    if (isCurrentGeneration(currentApi, capturedGen)) {
                        synchronized(stateLock) {
                            session = activeSession
                            pushRecord = record
                        }
                    }
                    throw error
                }
                if (!isCurrentGeneration(currentApi, capturedGen)) {
                    throw IllegalStateException("Session changed during push registration")
                }
                currentStore.clearSession()
                if (activeSession.identified) {
                    synchronized(stateLock) {
                        session = null
                        pushRecord = record
                    }
                    expiredIdentified = true
                    return@withLock
                }
                val (freshSession, _) = ensureActiveSessionLocked(
                    currentApi = currentApi,
                    currentStore = currentStore,
                    current = null,
                    canCommit = { isCurrentGeneration(currentApi, capturedGen) },
                ) ?: throw IllegalStateException("Session changed during push registration")
                val res = currentApi.registerPushDevice(
                    token = freshSession.token,
                    deviceToken = trimmedToken,
                    appId = trimmedAppId,
                    provider = provider,
                    environment = environment,
                )
                if (!isCurrentGeneration(currentApi, capturedGen)) {
                    throw IllegalStateException("Session changed during push registration")
                }
                synchronized(stateLock) {
                    session = freshSession
                    pushRecord = record
                }
                result = res
            }
        }

        if (expiredIdentified) {
            emitSessionExpired()
            notifySnapshot()
            throw IllegalStateException("Identified session expired; call identify() with a fresh ssoToken")
        }

        val registration = result!!
        notifySnapshot()
        debugLog(
            "registered push device",
            mapOf(
                "provider" to provider.wireValue,
                "pushConfigured" to registration.pushConfigured,
            ),
        )
        return registration
    }

    fun setPushToken(
        token: String,
        appId: String,
        provider: AlbusPushProvider = AlbusPushProvider.FCM,
        environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
        callback: AlbusResultCallback<AlbusPushRegistrationResult>,
    ) {
        coroutineScope.launch {
            try {
                callback.onComplete(setPushToken(token, appId, provider, environment), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    fun isAlbusPush(data: Map<String, Any?>?): Boolean = AlbusPush.isAlbusPush(data)

    /**
     * Handles a push notification tap. Awaits canonical `workspaceSlug` resolution from
     * `/config.json` when needed, refreshes unread count, and opens the target conversation.
     */
    suspend fun handlePush(data: Map<String, Any?>?): Boolean {
        val parsed = AlbusPush.parse(data) ?: return false
        if (!matchesWorkspace(parsed.workspace)) {
            val pendingSlug = synchronized(stateLock) { slugDeferred }
            pendingSlug?.await()
        }
        if (!matchesWorkspace(parsed.workspace)) return false
        coroutineScope.launch { runCatching { getUnreadCount() } }
        present(
            AlbusPresentOptions(
                view = AlbusView.MESSAGES,
                conversationId = parsed.conversationId,
            ),
        )
        return true
    }

    fun handlePush(
        data: Map<String, Any?>?,
        callback: AlbusResultCallback<Boolean>,
    ) {
        coroutineScope.launch {
            try {
                callback.onComplete(handlePush(data), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    fun shouldShowForeground(data: Map<String, Any?>?): Boolean {
        val (isOpen, activeConv, ws, slug) = synchronized(stateLock) {
            ForegroundState(visible, activeConversationId, api?.workspace, workspaceSlug)
        }
        return AlbusPush.shouldShowForeground(
            data = data,
            isOpen = isOpen,
            activeConversationId = activeConv,
            workspace = ws,
            workspaceSlug = slug,
        )
    }

    fun setLocale(locale: String) {
        synchronized(stateLock) {
            this.locale = locale
        }
        commands.sendIfReady(AlbusNativeCommand.Locale(locale))
    }

    fun setTheme(theme: AlbusTheme) {
        synchronized(stateLock) {
            this.theme = theme
        }
        commands.sendIfReady(AlbusNativeCommand.Theme(theme))
    }

    fun setMetadata(patch: Map<String, String?>) {
        val merged = synchronized(stateLock) {
            val next = LinkedHashMap<String, String?>()
            metadata?.let { next.putAll(it) }
            next.putAll(patch)
            metadata = next
            LinkedHashMap(next)
        }
        commands.sendIfReady(AlbusNativeCommand.Metadata(merged))
    }

    fun on(handler: (AlbusEvent) -> Unit): AlbusSubscription {
        eventListeners.add(handler)
        return AlbusSubscription { eventListeners.remove(handler) }
    }

    fun off(handler: ((AlbusEvent) -> Unit)? = null) {
        if (handler == null) {
            eventListeners.clear()
        } else {
            eventListeners.remove(handler)
        }
    }

    fun getSnapshot(): AlbusMessengerSnapshot = synchronized(stateLock) {
        AlbusMessengerSnapshot(
            configured = api != null,
            visible = visible,
            presentOptions = presentOptions,
            unreadCount = unreadCount,
            url = mountedUrl ?: computeMountedUrlLocked(),
            instanceOrigin = api?.instanceOrigin,
            session = session,
        )
    }

    fun subscribeSnapshot(listener: () -> Unit): AlbusSubscription {
        snapshotListeners.add(listener)
        return AlbusSubscription { snapshotListeners.remove(listener) }
    }

    fun attachWebView(host: AlbusWebViewHost?) {
        commands.attach(host)
    }

    /** Processes an inbound WebView bridge message after fail-closed origin verification. */
    fun handleWebViewMessage(rawData: String, sourceUrl: String?) {
        val currentApi = synchronized(stateLock) { api } ?: return
        val event = AlbusBridge.parseWebViewBridgeMessage(
            rawData = rawData,
            sourceUrl = sourceUrl,
            instanceOrigin = currentApi.instanceOrigin,
        )
        if (event == null) {
            debugLog("rejected bridge message from untrusted origin or malformed JSON")
            return
        }

        when (event.type) {
            "ready" -> {
                commands.markReady()
                emitEvent(AlbusEvent.Ready)
                coroutineScope.launch { syncSessionToWebView() }
            }
            "open" -> {
                val convId = event.data["conversationId"] as? String
                if (!convId.isNullOrEmpty()) {
                    synchronized(stateLock) { activeConversationId = convId }
                }
            }
            "close" -> {
                val wasVisible = synchronized(stateLock) {
                    if (!visible) return
                    visible = false
                    mountedUrl = null
                    activeConversationId = null
                    true
                }
                if (wasVisible) {
                    emitEvent(AlbusEvent.Close)
                    notifySnapshot()
                }
            }
            "unread" -> {
                val count = (event.data["count"] as? Number)?.toInt()
                if (count != null) setUnread(count)
            }
            "identify" -> {
                val error = event.data["error"] as? String
                if (error == "SESSION_EXPIRED") {
                    coroutineScope.launch { handleSessionExpired() }
                } else {
                    val success = event.data["success"] as? Boolean ?: return
                    val user = AlbusSessionStore.parseUser(event.data["user"])
                    val anonymous = event.data["anonymous"] as? Boolean ?: false
                    emitEvent(AlbusEvent.Identify(success = success, user = user, anonymous = anonymous, error = error))
                }
            }
            "error" -> {
                val code = (event.data["code"] as? String)?.takeIf { it.isNotEmpty() } ?: "WIDGET_ERROR"
                val message = (event.data["message"] as? String)?.takeIf { it.isNotEmpty() } ?: "Widget error"
                emitEvent(AlbusEvent.Error(AlbusError(code = code, message = message)))
            }
            "navigate" -> {
                val url = event.data["url"] as? String
                if (!url.isNullOrEmpty() && AlbusApiClient.extractNormalizedOrigin(url) != null) {
                    emitEvent(AlbusEvent.Navigate(url))
                    val handler = synchronized(stateLock) { onOpenExternalUrl }
                    handler?.invoke(url)
                }
            }
        }
    }

    internal suspend fun syncSessionToWebView() {
        val (currentApi, currentStore, capturedGen) = synchronized(stateLock) {
            val a = api
            val s = store
            if (a == null || s == null) return
            Triple(a, s, sessionGeneration)
        }
        if (!commands.isReady()) return
        try {
            val ensured = sessionMutex.withLock {
                if (!isCurrentGeneration(currentApi, capturedGen) || !commands.isReady()) {
                    return@withLock null
                }
                val existing = synchronized(stateLock) { session }
                val res = ensureActiveSessionLocked(
                    currentApi = currentApi,
                    currentStore = currentStore,
                    current = existing,
                    canCommit = { isCurrentGeneration(currentApi, capturedGen) },
                ) ?: return@withLock null
                val committed = synchronized(stateLock) {
                    if (api === currentApi && sessionGeneration == capturedGen) {
                        session = res.first
                        true
                    } else {
                        false
                    }
                }
                if (!committed) return@withLock null
                res
            } ?: return

            val (activeSession, minted) = ensured
            if (minted) debugLog("minted anonymous session")
            notifySnapshot()

            val syncParams = synchronized(stateLock) {
                if (api !== currentApi || session !== activeSession || sessionGeneration != capturedGen) {
                    return
                }
                SyncParams(
                    locale = locale,
                    theme = theme,
                    metadata = metadata?.let { LinkedHashMap(it) },
                    presentOptions = presentOptions,
                )
            }
            if (!commands.isReady()) return

            val batch = ArrayList<AlbusNativeCommand>(5)
            batch.add(
                AlbusNativeCommand.Session(
                    token = activeSession.token,
                    user = activeSession.user,
                    includeUser = activeSession.identified && activeSession.user != null,
                ),
            )
            syncParams.locale?.let { batch.add(AlbusNativeCommand.Locale(it)) }
            syncParams.theme?.let { batch.add(AlbusNativeCommand.Theme(it)) }
            syncParams.metadata?.let { batch.add(AlbusNativeCommand.Metadata(it)) }
            syncParams.presentOptions?.let { batch.add(AlbusNativeCommand.Open(it)) }

            val stillValid = synchronized(stateLock) {
                api === currentApi && session === activeSession && sessionGeneration == capturedGen
            }
            if (!stillValid) return
            commands.replaceAndSendIfReady(batch)
        } catch (error: Throwable) {
            if (!isCurrentGeneration(currentApi, capturedGen)) return
            emitEvent(
                AlbusEvent.Error(
                    AlbusError(
                        code = "SESSION_INIT_FAILED",
                        message = error.message ?: "Failed to start session",
                    ),
                ),
            )
        }
    }

    private suspend fun handleSessionExpired() {
        val (currentApi, currentStore, capturedGen) = synchronized(stateLock) {
            val a = api
            val s = store
            if (a == null || s == null) return
            Triple(a, s, sessionGeneration)
        }
        val wasIdentified = sessionMutex.withLock {
            if (!isCurrentGeneration(currentApi, capturedGen)) return
            val identified = synchronized(stateLock) {
                val prev = session?.identified == true
                session = null
                prev
            }
            currentStore.clearSession()
            identified
        }
        if (wasIdentified) {
            emitSessionExpired()
            notifySnapshot()
            return
        }
        syncSessionToWebView()
    }

    private suspend fun ensureActiveSessionLocked(
        currentApi: AlbusApiClient,
        currentStore: AlbusSessionStore,
        current: AlbusStoredSession?,
        canCommit: () -> Boolean = { true },
    ): Pair<AlbusStoredSession, Boolean>? {
        if (current != null) return current to false
        val loaded = currentStore.loadSession()
        if (loaded != null) return loaded to false
        val token = currentApi.mintAnonymousSession()
        if (!canCommit()) return null
        val minted = AlbusStoredSession(
            token = token,
            identified = false,
            user = null,
            savedAt = clock(),
        )
        currentStore.saveSession(minted)
        return minted to true
    }

    private fun isCurrentGeneration(expectedApi: AlbusApiClient, expectedGen: Long): Boolean =
        synchronized(stateLock) { api === expectedApi && sessionGeneration == expectedGen }

    private fun requireConfigured(): Pair<AlbusApiClient, AlbusSessionStore> =
        synchronized(stateLock) {
            val a = api
            val s = store
            check(a != null && s != null) {
                "Albus: call configure(AlbusConfiguration(instanceUrl, workspace)) first"
            }
            a to s
        }

    private fun computeMountedUrlLocked(): String? {
        val currentApi = api ?: return null
        return currentApi.nativeHostUrl(
            locale = locale,
            theme = theme,
            product = config?.product,
            mode = config?.mode,
            initial = presentOptions,
        )
    }

    private fun matchesWorkspace(payloadWorkspace: String): Boolean {
        val (configured, slug) = synchronized(stateLock) { api?.workspace to workspaceSlug }
        return AlbusPush.matchesWorkspace(payloadWorkspace, configured, slug)
    }

    private fun setUnread(next: Int) {
        val normalized = next.coerceAtLeast(0)
        val changed = synchronized(stateLock) {
            if (normalized == unreadCount) false
            else {
                unreadCount = normalized
                true
            }
        }
        if (!changed) return
        emitEvent(AlbusEvent.Unread(normalized))
        notifySnapshot()
    }

    private fun emitSessionExpired() {
        emitEvent(
            AlbusEvent.Error(
                AlbusError(
                    code = "SESSION_EXPIRED",
                    message = "Identified session expired; call identify() with a fresh ssoToken",
                ),
            ),
        )
    }

    private fun emitEvent(event: AlbusEvent) {
        for (listener in eventListeners) {
            try {
                listener(event)
            } catch (_: Throwable) {
                // Isolate listener exceptions from SDK state transitions
            }
        }
    }

    private fun notifySnapshot() {
        for (listener in snapshotListeners) {
            try {
                listener()
            } catch (_: Throwable) {
                // Isolate snapshot listener exceptions
            }
        }
    }

    private fun debugLog(message: String, details: Map<String, Any?> = emptyMap()) {
        val enabled = synchronized(stateLock) { config?.debug == true }
        if (!enabled) return
        val scrubbed = scrubLogDetails(details)
        logger.log(AlbusLogLevel.DEBUG, message, scrubbed)
    }

    private data class ForegroundState(
        val isOpen: Boolean,
        val activeConversationId: String?,
        val workspace: String?,
        val workspaceSlug: String?,
    )

    private data class SyncParams(
        val locale: String?,
        val theme: AlbusTheme?,
        val metadata: Map<String, String?>?,
        val presentOptions: AlbusPresentOptions?,
    )

    companion object {
        private val SENSITIVE_KEY_PATTERN = Regex("token|secret|key|auth", RegexOption.IGNORE_CASE)

        internal fun isUnauthorized(error: Throwable): Boolean =
            error is AlbusApiException && error.status == 401

        /** Strips any diagnostic key containing sensitive words (`token`, `secret`, `key`, `auth`). */
        fun scrubLogDetails(details: Map<String, Any?>): Map<String, Any?> {
            if (details.isEmpty()) return emptyMap()
            val safe = LinkedHashMap<String, Any?>()
            for ((k, v) in details) {
                if (!SENSITIVE_KEY_PATTERN.containsMatchIn(k)) {
                    safe[k] = v
                }
            }
            return safe
        }
    }
}
