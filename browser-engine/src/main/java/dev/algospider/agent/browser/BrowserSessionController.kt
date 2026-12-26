package dev.algospider.agent.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class BrowserControlMode {
    AGENT_ACTIVE,
    USER_TAKEOVER,
}

data class BrowserConsoleEntry(
    val level: String,
    val message: String,
    val source: String,
    val line: Int,
    val timestamp: String,
)

data class BrowserUiState(
    val currentUrl: String = "about:blank",
    val title: String = "New Tab",
    val progress: Int = 100,
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val controlMode: BrowserControlMode = BrowserControlMode.USER_TAKEOVER,
    val userPausedAgent: Boolean = false,
    val lastAgentAction: String? = null,
    val consoleLogs: List<BrowserConsoleEntry> = emptyList(),
    val previewServerUrl: String? = null,
)

class BrowserSessionController(context: Context, val previewServer: WorkspacePreviewServer) {
    private val appContext = context.applicationContext
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(BrowserUiState())
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()
    @Volatile private var pendingLoad: CompletableDeferred<String?>? = null
    @Volatile private var pendingLoadTargetUrl: String? = null

    val hostContainer: FrameLayout by lazy {
        FrameLayout(appContext).apply {
            layoutParams =
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(webView)
        }
    }

    val webView: WebView by lazy { createConfiguredWebView() }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        return WebView(appContext).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            layoutParams =
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
            }
            webViewClient =
                object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        if (!BrowserUrlPolicy.isAllowedNavigation(url)) {
                            appendConsole("BLOCKED", "Blocked unsafe scheme URL: $url", "policy", 0)
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        _state.value =
                            _state.value.copy(
                                currentUrl = url ?: _state.value.currentUrl,
                                isLoading = true,
                                canGoBack = view?.canGoBack() == true,
                                canGoForward = view?.canGoForward() == true,
                            )
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        _state.value =
                            _state.value.copy(
                                currentUrl = url ?: _state.value.currentUrl,
                                title = view?.title?.takeIf { it.isNotBlank() } ?: url.orEmpty(),
                                isLoading = false,
                                progress = 100,
                                canGoBack = view?.canGoBack() == true,
                                canGoForward = view?.canGoForward() == true,
                            )
                        val expected = pendingLoadTargetUrl
                        if (expected == null || (url != null && url != "about:blank") || expected == "about:blank") {
                            pendingLoad?.complete(null)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame != true) return
                        val desc =
                            error?.description?.toString()?.ifBlank { "error code ${error.errorCode}" }
                                ?: "network error"
                        appendConsole("ERROR", "Page load error: $desc (${request.url})", "webview", 0)
                        _state.value = _state.value.copy(isLoading = false)
                        pendingLoad?.complete(desc)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 500) {
                            appendConsole("ERROR", "HTTP ${errorResponse?.statusCode} for ${request.url}", "webview", 0)
                        }
                    }
                }
            webChromeClient =
                object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        _state.value = _state.value.copy(progress = newProgress, isLoading = newProgress < 100)
                    }

                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) _state.value = _state.value.copy(title = title)
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage ?: return false
                        appendConsole(
                            level = consoleMessage.messageLevel().name,
                            message = consoleMessage.message().orEmpty(),
                            source = consoleMessage.sourceId().orEmpty(),
                            line = consoleMessage.lineNumber(),
                        )
                        return false
                    }
                }
        }
    }

    fun startOrOpenWorkspacePreview() {
        val url = previewServer.ensureStarted()
        _state.value = _state.value.copy(previewServerUrl = url)
        navigateUser(url)
    }

    fun navigateUser(rawUrl: String) {
        val normalized = BrowserUrlPolicy.normalizeUserInput(rawUrl)
        if (!BrowserUrlPolicy.isAllowedNavigation(normalized)) {
            appendConsole("WARN", "Unsupported URL: $rawUrl", "browser", 0)
            return
        }
        webView.post { webView.loadUrl(normalized) }
    }

    fun goBack() = webView.post { if (webView.canGoBack()) webView.goBack() }

    fun goForward() = webView.post { if (webView.canGoForward()) webView.goForward() }

    fun reload() = webView.post { webView.reload() }

    fun takeControlByUser() {
        _state.value =
            _state.value.copy(
                controlMode = BrowserControlMode.USER_TAKEOVER,
                userPausedAgent = true,
                lastAgentAction = "Paused — user took control",
            )
    }

    fun resumeAgentControl() {
        _state.value =
            _state.value.copy(
                controlMode = BrowserControlMode.AGENT_ACTIVE,
                userPausedAgent = false,
                lastAgentAction = "Agent control resumed",
            )
    }

    fun allowAgentControl(actionLabel: String? = null) {
        if (_state.value.userPausedAgent) return
        _state.value =
            _state.value.copy(
                controlMode = BrowserControlMode.AGENT_ACTIVE,
                lastAgentAction = actionLabel ?: "Agent automating WebView",
            )
    }

    private fun ensureWebViewReadyForHeadlessOps() {
        // When user stays on Mission tab, Compose hasn't attached hostContainer yet; give WebView non-zero bounds
        // and resume Chromium timers so agent navigation/JS checks don't stall on an unmeasured 0x0 view.
        if (webView.width == 0 || webView.height == 0) {
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            webView.measure(wSpec, hSpec)
            webView.layout(0, 0, 1080, 1920)
        }
        webView.onResume()
        webView.resumeTimers()
    }

    suspend fun agentNavigate(rawUrl: String): String =
        withContext(Dispatchers.Main) {
            if (_state.value.userPausedAgent) {
                return@withContext "PAUSED: User took control of browser. Wait until user taps Resume Agent."
            }
            allowAgentControl("Navigating to $rawUrl")
            val normalized = BrowserUrlPolicy.normalizeUserInput(rawUrl)
            if (!BrowserUrlPolicy.isAllowedNavigation(normalized)) {
                return@withContext "error: blocked unsafe URL '$rawUrl' (only http/https/about:blank allowed)"
            }
            ensureWebViewReadyForHeadlessOps()
            val loadSignal = CompletableDeferred<String?>()
            pendingLoadTargetUrl = normalized
            pendingLoad = loadSignal
            _state.value = _state.value.copy(isLoading = true, progress = 0)
            webView.loadUrl(normalized)
            val loadErr = withTimeoutOrNull(12_000L) { loadSignal.await() }
            if (pendingLoad === loadSignal) {
                pendingLoad = null
                pendingLoadTargetUrl = null
            }
            if (!loadErr.isNullOrBlank()) {
                return@withContext "error: Failed to load $normalized ($loadErr)"
            }
            "Navigated to ${_state.value.currentUrl} (title: ${_state.value.title})"
        }

    suspend fun agentEvaluateJs(script: String, actionLabel: String): String =
        withContext(Dispatchers.Main) {
            if (_state.value.userPausedAgent) {
                return@withContext "PAUSED: User took control of browser. Wait until user taps Resume Agent."
            }
            allowAgentControl(actionLabel)
            ensureWebViewReadyForHeadlessOps()
            val resultDeferred = CompletableDeferred<String>()
            webView.evaluateJavascript(script) { value -> resultDeferred.complete(value ?: "null") }
            withTimeoutOrNull(8000L) { resultDeferred.await() } ?: "error: javascript evaluation timed out"
        }

    fun clearConsoleLogs() {
        _state.value = _state.value.copy(consoleLogs = emptyList())
    }

    private fun appendConsole(level: String, message: String, source: String, line: Int) {
        val entry =
            BrowserConsoleEntry(
                level = level,
                message = message.take(500),
                source = source.substringAfterLast('/'),
                line = line,
                timestamp = timeFmt.format(Date()),
            )
        _state.value = _state.value.copy(consoleLogs = (_state.value.consoleLogs + entry).takeLast(120))
    }
}
