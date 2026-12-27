package app.usealbus.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import app.usealbus.core.AlbusController
import app.usealbus.core.AlbusSubscription
import java.lang.ref.WeakReference

/**
 * Embeddable hardened Android view hosting the Albus `/widget/native` messenger.
 *
 * Can be placed directly in any Activity, Fragment, or bottom sheet layout, or hosted full-screen
 * via [AlbusMessengerActivity].
 */
class AlbusMessengerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var controller: AlbusController = Albus.controller
    private var openExternalUrl: (String) -> Unit = defaultExternalUrlHandler(Albus.controller)
    private var webView: WebView? = null
    private var activeChromeClient: AlbusWebChromeClient? = null
    private var snapshotSub: AlbusSubscription? = null
    private var loadedUrl: String? = null
    private var configuredOrigin: String? = null
    private var destroyed: Boolean = false

    /**
     * Binds this view to a specific [AlbusController] (defaults to [Albus]'s shared controller)
     * and optional external URL handler.
     */
    fun bind(
        controller: AlbusController = Albus.controller,
        onOpenExternalUrl: ((String) -> Unit)? = null,
    ) {
        detachSubscriptions()
        val controllerChanged = this.controller !== controller
        if (controllerChanged) {
            tearDownWebViewOnly()
        }
        this.controller = controller
        this.openExternalUrl = onOpenExternalUrl ?: defaultExternalUrlHandler(controller)
        destroyed = false
        if (isAttachedToWindow) {
            subscribeAndSync()
        }
    }

    /** Returns true if the hosted WebView has internal back navigation history. */
    fun canGoBack(): Boolean = webView?.canGoBack() == true

    /** Navigates back inside the hosted WebView if history is available. */
    fun goBack() {
        webView?.goBack()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        destroyed = false
        subscribeAndSync()
    }

    override fun onDetachedFromWindow() {
        destroyWebView()
        super.onDetachedFromWindow()
    }

    /** Explicitly tears down the underlying WebView and unsubscribes from controller state. */
    fun destroy() {
        destroyWebView()
    }

    private fun defaultExternalUrlHandler(targetController: AlbusController): (String) -> Unit =
        if (targetController === Albus.controller) {
            { url -> Albus.openExternalUrl(context, url) }
        } else {
            { url -> AlbusWebView.openExternalUrl(context, url) }
        }

    private fun subscribeAndSync() {
        detachSubscriptions()
        snapshotSub = controller.subscribeSnapshot {
            mainHandler.post { syncWithSnapshot() }
        }
        syncWithSnapshot()
    }

    private fun syncWithSnapshot() {
        if (destroyed) return
        val snapshot = controller.getSnapshot()
        val url = snapshot.url
        val origin = snapshot.instanceOrigin
        if (!snapshot.configured || url.isNullOrEmpty() || origin.isNullOrEmpty()) {
            return
        }

        val currentWebView = ensureWebView(origin)
        // Keep the loaded URL stable while mounted so live commands use QuillsNative.receive(...)
        // without reloading the WebView.
        if (loadedUrl == null) {
            loadedUrl = url
            currentWebView.loadUrl(url)
        }
    }

    private fun ensureWebView(origin: String): WebView {
        val existing = webView
        if (existing != null && configuredOrigin == origin) {
            return existing
        }
        tearDownWebViewOnly()

        val delegateExternal: (String) -> Unit = { url -> openExternalUrl(url) }
        val chromeClient = AlbusWebChromeClient(origin, delegateExternal, mainHandler)
        val created = WebView(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            AlbusWebView.configureHardenedSettings(settings)
            webViewClient = AlbusWebViewClient(origin, delegateExternal)
            webChromeClient = chromeClient
        }

        val isWebViewDestroyed: () -> Boolean = { destroyed || webView !== created }
        val jsBridge = AlbusJavascriptInterface(
            webViewRef = WeakReference(created),
            controller = controller,
            isDestroyed = isWebViewDestroyed,
            mainHandler = mainHandler,
        )
        created.addJavascriptInterface(jsBridge, AlbusWebView.JAVASCRIPT_INTERFACE_NAME)

        addView(created)
        webView = created
        activeChromeClient = chromeClient
        configuredOrigin = origin
        loadedUrl = null
        controller.attachWebView(
            AlbusWebView.createMainThreadHost(
                webView = created,
                isDestroyed = isWebViewDestroyed,
                mainHandler = mainHandler,
            ),
        )
        return created
    }

    private fun detachSubscriptions() {
        snapshotSub?.unsubscribe()
        snapshotSub = null
    }

    private fun tearDownWebViewOnly() {
        activeChromeClient?.disposeActivePopups()
        activeChromeClient = null
        val existing = webView ?: return
        webView = null
        configuredOrigin = null
        loadedUrl = null
        controller.attachWebView(null)
        runCatching { existing.removeJavascriptInterface(AlbusWebView.JAVASCRIPT_INTERFACE_NAME) }
        removeView(existing)
        runCatching {
            existing.stopLoading()
            existing.loadUrl("about:blank")
            existing.clearHistory()
            existing.destroy()
        }
    }

    private fun destroyWebView() {
        destroyed = true
        detachSubscriptions()
        tearDownWebViewOnly()
    }
}
