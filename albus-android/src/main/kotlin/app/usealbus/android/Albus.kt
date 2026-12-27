package app.usealbus.android

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusController
import app.usealbus.core.AlbusEvent
import app.usealbus.core.AlbusIdentifyResult
import app.usealbus.core.AlbusLogLevel
import app.usealbus.core.AlbusLogger
import app.usealbus.core.AlbusPresentOptions
import app.usealbus.core.AlbusPushEnvironment
import app.usealbus.core.AlbusPushProvider
import app.usealbus.core.AlbusPushRegistrationResult
import app.usealbus.core.AlbusResultCallback
import app.usealbus.core.AlbusStorage
import app.usealbus.core.AlbusSubscription
import app.usealbus.core.AlbusTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Official Albus Android SDK entrypoint.
 *
 * Call [configure] once in your `Application.onCreate()` (or launcher `Activity`), then use
 * [present], [identify], [logout], [setPushToken], and [handlePush].
 */
object Albus {
    private const val TAG = "AlbusSDK"

    private val sdkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val androidLogger = AlbusLogger { level, message, details ->
        val suffix = if (details.isEmpty()) "" else " $details"
        runCatching {
            when (level) {
                AlbusLogLevel.DEBUG -> Log.d(TAG, "$message$suffix")
                AlbusLogLevel.WARN -> Log.w(TAG, "$message$suffix")
            }
        }
    }

    internal val controller: AlbusController = AlbusController(
        logger = androidLogger,
        coroutineScope = sdkScope,
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var customExternalUrlHandler: ((String) -> Unit)? = null

    private val lifecycleRegistered = AtomicBoolean(false)
    private val startedActivities = AtomicInteger(0)

    /**
     * Initializes the Albus SDK. Defaults to [EncryptedPrefsStorage] backed by AndroidX Security
     * Crypto (`AES256_GCM`) when [storage] is omitted.
     */
    @JvmOverloads
    fun configure(
        context: Context,
        configuration: AlbusConfiguration,
        storage: AlbusStorage? = null,
        onOpenExternalUrl: ((String) -> Unit)? = null,
    ) {
        val applicationContext = context.applicationContext ?: context
        appContext = applicationContext
        customExternalUrlHandler = onOpenExternalUrl

        val resolvedStorage = storage ?: EncryptedPrefsStorage(applicationContext)
        controller.configure(
            configuration = configuration,
            storage = resolvedStorage,
            onOpenExternalUrl = { url -> openExternalUrl(applicationContext, url) },
        )
        registerForegroundRefreshIfPossible(applicationContext)
    }

    /**
     * Identifies the customer with a server-signed `ssoToken` JWT.
     * Never bundle your workspace widget secret or sign tokens inside your Android app.
     */
    suspend fun identify(ssoToken: String): AlbusIdentifyResult =
        controller.identify(ssoToken)

    fun identify(ssoToken: String, callback: AlbusResultCallback<AlbusIdentifyResult>) {
        controller.identify(ssoToken, callback)
    }

    /** Unregisters push notifications, revokes the active widget session, and clears local state. */
    suspend fun logout() {
        controller.logout()
    }

    fun logout(callback: AlbusResultCallback<Unit>) {
        controller.logout(callback)
    }

    /** Presents the full-screen Albus messenger Activity from an [Activity]. */
    @JvmOverloads
    fun present(activity: Activity, options: AlbusPresentOptions = AlbusPresentOptions()) {
        val wasVisible = controller.getSnapshot().visible
        controller.present(options)
        if (!wasVisible) {
            activity.startActivity(AlbusMessengerActivity.createIntent(activity))
        }
    }

    /** Presents the full-screen Albus messenger Activity from any [Context]. */
    @JvmOverloads
    fun present(context: Context, options: AlbusPresentOptions = AlbusPresentOptions()) {
        val wasVisible = controller.getSnapshot().visible
        controller.present(options)
        if (!wasVisible) {
            context.startActivity(AlbusMessengerActivity.createIntent(context))
        }
    }

    /** Dismisses the currently presented messenger. */
    fun dismiss() {
        controller.dismiss()
    }

    /** Fetches the latest unread conversation count from the Albus API. */
    suspend fun getUnreadCount(): Int = controller.getUnreadCount()

    fun getUnreadCount(callback: AlbusResultCallback<Int>) {
        controller.getUnreadCount(callback)
    }

    /** Subscribes to unread count updates. */
    fun onUnreadCountChange(handler: (Int) -> Unit): AlbusSubscription =
        controller.onUnreadCountChange(handler)

    /**
     * Registers an FCM device token with the Albus push-devices API.
     * Defaults [appId] to the host app's Android `packageName`.
     */
    suspend fun setPushToken(
        token: String,
        appId: String = appContext?.packageName.orEmpty(),
        environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
    ): AlbusPushRegistrationResult =
        controller.setPushToken(
            token = token,
            appId = appId,
            provider = AlbusPushProvider.FCM,
            environment = environment,
        )

    @JvmOverloads
    fun setPushToken(
        token: String,
        appId: String = appContext?.packageName.orEmpty(),
        environment: AlbusPushEnvironment = AlbusPushEnvironment.PRODUCTION,
        callback: AlbusResultCallback<AlbusPushRegistrationResult>,
    ) {
        controller.setPushToken(
            token = token,
            appId = appId,
            provider = AlbusPushProvider.FCM,
            environment = environment,
            callback = callback,
        )
    }

    /** Returns true if the FCM data map originated from Albus customer push delivery. */
    fun isAlbusPush(data: Map<String, Any?>?): Boolean = controller.isAlbusPush(data)

    /** Returns true if a notification [Bundle] (e.g. `intent.extras`) originated from Albus. */
    fun isAlbusPush(extras: Bundle?): Boolean = controller.isAlbusPush(extractPushData(extras))

    /**
     * Handles an Albus push notification tap: verifies workspace (awaiting canonical slug from
     * `/config.json` if needed), refreshes unread count, and opens the target conversation.
     */
    suspend fun handlePush(
        data: Map<String, Any?>?,
        context: Context? = appContext,
    ): Boolean {
        val wasVisible = controller.getSnapshot().visible
        val handled = controller.handlePush(data)
        if (handled && !wasVisible && context != null) {
            runCatching {
                context.startActivity(AlbusMessengerActivity.createIntent(context))
            }
        }
        return handled
    }

    suspend fun handlePush(
        extras: Bundle?,
        context: Context? = appContext,
    ): Boolean = handlePush(extractPushData(extras), context)

    @JvmOverloads
    fun handlePush(
        data: Map<String, Any?>?,
        context: Context? = appContext,
        callback: AlbusResultCallback<Boolean>,
    ) {
        sdkScope.launch {
            try {
                callback.onComplete(handlePush(data, context), null)
            } catch (t: Throwable) {
                callback.onComplete(null, t)
            }
        }
    }

    /** Returns false to suppress foreground notification banners when the target conversation is open. */
    fun shouldShowForeground(data: Map<String, Any?>?): Boolean =
        controller.shouldShowForeground(data)

    fun shouldShowForeground(extras: Bundle?): Boolean =
        controller.shouldShowForeground(extractPushData(extras))

    /** Manually triggers a foreground unread count refresh. */
    suspend fun handleAppForeground(): Int = controller.handleAppForeground()

    fun handleAppForeground(callback: AlbusResultCallback<Int>) {
        controller.handleAppForeground(callback)
    }

    fun setLocale(locale: String) {
        controller.setLocale(locale)
    }

    fun setTheme(theme: AlbusTheme) {
        controller.setTheme(theme)
    }

    fun setMetadata(metadata: Map<String, String?>) {
        controller.setMetadata(metadata)
    }

    fun on(handler: (AlbusEvent) -> Unit): AlbusSubscription = controller.on(handler)

    @JvmOverloads
    fun off(handler: ((AlbusEvent) -> Unit)? = null) {
        controller.off(handler)
    }

    /** Extracts a flat map of key-value pairs from a notification [Bundle]. */
    fun extractPushData(extras: Bundle?): Map<String, Any?>? {
        if (extras == null || extras.isEmpty) return null
        val map = LinkedHashMap<String, Any?>()
        for (key in extras.keySet()) {
            @Suppress("DEPRECATION")
            map[key] = extras.get(key)
        }
        return map
    }

    internal fun openExternalUrl(context: Context, url: String) {
        val custom = customExternalUrlHandler
        if (custom != null) {
            custom.invoke(url)
            return
        }
        AlbusWebView.openExternalUrl(context, url)
    }

    private fun registerForegroundRefreshIfPossible(context: Context) {
        val app = context as? Application ?: return
        if (!lifecycleRegistered.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (startedActivities.getAndIncrement() == 0) {
                        sdkScope.launch { runCatching { controller.handleAppForeground() } }
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }
}
