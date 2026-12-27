package app.usealbus.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.usealbus.core.AlbusApiClient
import app.usealbus.core.AlbusBridge
import app.usealbus.core.AlbusController
import app.usealbus.core.AlbusWebViewHost
import app.usealbus.core.NavigationDecision
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JavaScript bridge registered under `window.QuillsAndroid` matching `/widget/native`.
 *
 * `@JavascriptInterface` methods execute on Chromium's background JavaBridge thread, so this
 * adapter posts to the Android main thread to check [isDestroyed] and read `webView.url` safely
 * before invoking [AlbusController.handleWebViewMessage] (which fails closed on missing or
 * mismatched origins).
 */
class AlbusJavascriptInterface(
    private val webViewRef: WeakReference<WebView>,
    private val controller: AlbusController,
    private val isDestroyed: () -> Boolean = { false },
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) {
    @JavascriptInterface
    fun postMessage(payload: String) {
        mainHandler.post {
            if (isDestroyed()) return@post
            val currentUrl = webViewRef.get()?.url
            controller.handleWebViewMessage(payload, currentUrl)
        }
    }
}

/** Hardened [WebViewClient] restricting in-WebView navigation strictly to [instanceOrigin]. */
class AlbusWebViewClient(
    private val instanceOrigin: String,
    private val onOpenExternalUrl: (String) -> Unit,
) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        handleNavigation(request.url?.toString())

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
        handleNavigation(url)

    internal fun handleNavigation(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        return when (AlbusBridge.classifyWebViewNavigation(url, instanceOrigin)) {
            NavigationDecision.ALLOW -> false
            NavigationDecision.EXTERNAL -> {
                onOpenExternalUrl(url)
                true
            }
            NavigationDecision.BLOCK -> true
        }
    }
}

/**
 * Hardened [WebChromeClient] routing `window.open` / `target="_blank"` popups to the OS browser
 * while blocking unsafe URL schemes, preventing popup WebView leaks, and enforcing a bounded
 * cleanup timeout.
 */
class AlbusWebChromeClient(
    private val instanceOrigin: String,
    private val onOpenExternalUrl: (String) -> Unit,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : WebChromeClient() {
    private val activePopups = CopyOnWriteArraySet<() -> Unit>()

    override fun onCreateWindow(
        view: WebView,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?,
    ): Boolean {
        val transport = resultMsg?.obj as? WebView.WebViewTransport
        if (transport != null) {
            val ephemeral = WebView(view.context).apply {
                AlbusWebView.configureEphemeralPopupSettings(settings)
            }
            val disposed = AtomicBoolean(false)
            var timeoutRunnable: Runnable? = null
            lateinit var dispose: () -> Unit
            dispose = {
                if (disposed.compareAndSet(false, true)) {
                    timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    activePopups.remove(dispose)
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        runCatching { ephemeral.stopLoading() }
                    }
                    mainHandler.post {
                        runCatching {
                            ephemeral.stopLoading()
                            ephemeral.webViewClient = WebViewClient()
                            ephemeral.webChromeClient = null
                            ephemeral.destroy()
                        }
                    }
                }
            }

            fun handleTarget(targetUrl: String?): Boolean {
                if (AlbusWebView.shouldAllowPopupUrl(targetUrl, instanceOrigin)) {
                    onOpenExternalUrl(targetUrl!!)
                }
                dispose()
                return true
            }

            ephemeral.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    popupView: WebView,
                    request: WebResourceRequest,
                ): Boolean = handleTarget(request.url?.toString())

                @Deprecated("Deprecated in Java")
                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(popupView: WebView, url: String): Boolean =
                    handleTarget(url)

                override fun onPageStarted(popupView: WebView, url: String?, favicon: Bitmap?) {
                    runCatching { popupView.stopLoading() }
                    handleTarget(url)
                }
            }
            ephemeral.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView?) {
                    dispose()
                }
            }

            activePopups.add(dispose)
            val fallbackTimeout = Runnable { dispose() }
            timeoutRunnable = fallbackTimeout
            mainHandler.postDelayed(fallbackTimeout, POPUP_CLEANUP_TIMEOUT_MS)

            transport.webView = ephemeral
            resultMsg.sendToTarget()
            return true
        }

        val hitUrl = view.hitTestResult?.extra
        if (AlbusWebView.shouldAllowPopupUrl(hitUrl, instanceOrigin)) {
            onOpenExternalUrl(hitUrl!!)
            return true
        }
        return false
    }

    /** Tears down any in-flight ephemeral popup WebViews immediately. */
    fun disposeActivePopups() {
        for (dispose in activePopups) {
            dispose()
        }
    }

    companion object {
        const val POPUP_CLEANUP_TIMEOUT_MS: Long = 5_000L
    }
}

/** Hardened Android [WebView] configuration, bridge wiring, and external browser helpers. */
object AlbusWebView {
    /** Exact JavaScript interface name expected by `packages/widget/src/native/host.ts`. */
    const val JAVASCRIPT_INTERFACE_NAME: String = "QuillsAndroid"

    /** Configures strict security settings on a [WebView] hosting `/widget/native`. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureHardenedSettings(settings: WebSettings) {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        run {
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
        }
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.databaseEnabled = false
    }

    /** Configures strictly locked-down settings on ephemeral popup transport WebViews. */
    fun configureEphemeralPopupSettings(settings: WebSettings) {
        settings.javaScriptEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        run {
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
        }
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.databaseEnabled = false
    }

    /** Returns true when a popup / `window.open` target URL is a valid http(s) URL to hand off. */
    fun shouldAllowPopupUrl(url: String?, instanceOrigin: String): Boolean {
        if (url.isNullOrBlank() || url == "about:blank") return false
        return AlbusBridge.classifyWebViewNavigation(url, instanceOrigin) != NavigationDecision.BLOCK
    }

    /** Creates a main-thread [AlbusWebViewHost] invoking `WebView.evaluateJavascript`. */
    fun createMainThreadHost(
        webView: WebView,
        isDestroyed: () -> Boolean,
        mainHandler: Handler = Handler(Looper.getMainLooper()),
    ): AlbusWebViewHost = AlbusWebViewHost { script ->
        mainHandler.post {
            if (!isDestroyed()) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    /** Opens an `http://` or `https://` URL in the OS browser safely. */
    fun openExternalUrl(context: Context, url: String): Boolean {
        if (AlbusApiClient.extractNormalizedOrigin(url) == null) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
