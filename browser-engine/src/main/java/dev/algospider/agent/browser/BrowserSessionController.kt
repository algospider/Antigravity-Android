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
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

enum class BrowserControlMode {
    IDLE,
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
    val controlMode: BrowserControlMode = BrowserControlMode.IDLE,
    val userPausedAgent: Boolean = false,
    val lastAgentAction: String? = null,
    val consoleLogs: List<BrowserConsoleEntry> = emptyList(),
    val networkLogs: List<BrowserNetworkEntry> = emptyList(),
    val previewServerUrl: String? = null,
    val activeSearchEngine: SearchEnginePreset = SearchEnginePreset.MULTI,
    val searxngUrl: String = "",
    val lastSearchQuery: String = "",
    val searchReport: WebSearchReport? = null,
    val isSearching: Boolean = false,
    val showSearchResults: Boolean = false,
    val readerModeEnabled: Boolean = false,
    val readerPage: WebFetchPageResult? = null,
    val isExtractingReader: Boolean = false,
    val findQuery: String = "",
)

class BrowserSessionController(
    context: Context,
    val previewServer: WorkspacePreviewServer,
    val researchEngine: WebResearchEngine = WebResearchEngine(),
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = BrowserConsoleRecorder()

    private val _state = MutableStateFlow(BrowserUiState())
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()

    private val loadSeq = AtomicLong(0L)
    @Volatile private var pendingLoad: Pair<Long, CompletableDeferred<String?>>? = null
    @Volatile private var lastSnapshotText: String? = null
    @Volatile private var lastSnapshotUrl: String? = null
    @Volatile private var webViewInitialized = false

    val webView: WebView by lazy {
        webViewInitialized = true
        createConfiguredWebView()
    }

    val hostContainer: FrameLayout by lazy {
        FrameLayout(appContext).apply {
            layoutParams =
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(webView)
        }
    }

    init {
        scope.launch { recorder.consoleLogs.collect { logs -> _state.update { it.copy(consoleLogs = logs) } } }
        scope.launch { recorder.networkLogs.collect { net -> _state.update { it.copy(networkLogs = net) } } }
    }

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
                            recorder.appendConsole("BLOCKED", "Blocked unsafe scheme URL: $url", "policy", 0)
                            return true
                        }
                        if (
                            request?.isForMainFrame == false &&
                                BrowserNavigationGuard.shouldBlockSubresourceRequest(_state.value.currentUrl, url)
                        ) {
                            recorder.appendConsole("BLOCKED", "Blocked SSRF sub-frame URL: $url", "policy", 0)
                            return true
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null
                        if (BrowserNavigationGuard.shouldBlockSubresourceRequest(_state.value.currentUrl, reqUrl)) {
                            recorder.recordNetworkFailure(request.method, reqUrl, 403, "Blocked local/scheme SSRF")
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        _state.update { s ->
                            s.copy(
                                currentUrl = url ?: s.currentUrl,
                                isLoading = true,
                                canGoBack = view?.canGoBack() == true,
                                canGoForward = view?.canGoForward() == true,
                            )
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        _state.update { s ->
                            s.copy(
                                currentUrl = url ?: s.currentUrl,
                                title = view?.title?.takeIf { it.isNotBlank() } ?: url.orEmpty(),
                                isLoading = false,
                                progress = 100,
                                canGoBack = view?.canGoBack() == true,
                                canGoForward = view?.canGoForward() == true,
                            )
                        }
                        pendingLoad?.let { (_, signal) -> signal.complete(null) }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        val url = request?.url?.toString().orEmpty()
                        val desc =
                            error?.description?.toString()?.ifBlank { "error code ${error.errorCode}" }
                                ?: "network error"
                        if (request?.isForMainFrame == true) {
                            recorder.appendConsole("ERROR", "Page load error: $desc ($url)", "webview", 0)
                            recorder.recordNetworkFailure(request.method, url, null, desc)
                            _state.update { it.copy(isLoading = false) }
                            pendingLoad?.let { (_, signal) -> signal.complete(desc) }
                        } else if (url.isNotEmpty()) {
                            recorder.recordNetworkFailure(request?.method ?: "GET", url, null, desc)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        val code = errorResponse?.statusCode ?: return
                        val url = request?.url?.toString().orEmpty()
                        if (code >= 400) {
                            recorder.recordNetworkFailure(
                                request?.method ?: "GET",
                                url,
                                code,
                                errorResponse.reasonPhrase.orEmpty(),
                            )
                        }
                        if (request?.isForMainFrame == true && code >= 500) {
                            recorder.appendConsole("ERROR", "HTTP $code for $url", "webview", 0)
                        }
                    }
                }
            webChromeClient =
                object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        _state.update { it.copy(progress = newProgress, isLoading = newProgress < 100) }
                    }

                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) _state.update { it.copy(title = title) }
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage ?: return false
                        recorder.appendConsole(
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
        _state.update { it.copy(previewServerUrl = url, showSearchResults = false, readerModeEnabled = false) }
        navigateUser(url)
    }

    fun configureSearchDefaults(defaultEngineKey: String, searxngUrl: String) {
        val preset = SearchEnginePreset.fromKey(defaultEngineKey)
        _state.update { it.copy(activeSearchEngine = preset, searxngUrl = searxngUrl.trim()) }
    }

    fun selectSearchEngine(preset: SearchEnginePreset) {
        val prevQuery = _state.value.lastSearchQuery
        _state.update { it.copy(activeSearchEngine = preset) }
        if (prevQuery.isNotBlank() && (_state.value.showSearchResults || _state.value.currentUrl == "about:blank")) {
            submitOmnibox(prevQuery, engineOverride = preset)
        }
    }

    fun submitOmnibox(rawInput: String, engineOverride: SearchEnginePreset? = null) {
        val engine = engineOverride ?: _state.value.activeSearchEngine
        val searx = _state.value.searxngUrl
        when (val dest = BrowserUrlPolicy.resolveOmniboxInput(rawInput, engine, searx)) {
            is OmniboxDestination.Url -> {
                _state.update { it.copy(showSearchResults = false, readerModeEnabled = false) }
                navigateUser(dest.url)
            }
            is OmniboxDestination.SearchQuery -> {
                _state.update { it.copy(lastSearchQuery = dest.query, activeSearchEngine = dest.engine) }
                if (
                    dest.engine == SearchEnginePreset.MULTI ||
                        (dest.engine == SearchEnginePreset.SEARXNG && searx.isNotBlank())
                ) {
                    runMetaSearch(dest.query, dest.engine)
                } else {
                    _state.update { it.copy(showSearchResults = false, readerModeEnabled = false) }
                    navigateUser(dest.searchUrl)
                }
            }
        }
    }

    fun runMetaSearch(query: String, engine: SearchEnginePreset = _state.value.activeSearchEngine) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        _state.update {
            it.copy(
                lastSearchQuery = trimmed,
                activeSearchEngine = engine,
                isSearching = true,
                showSearchResults = true,
                readerModeEnabled = false,
            )
        }
        scope.launch {
            val report =
                researchEngine.search(
                    query = trimmed,
                    engine = engine,
                    maxResults = 12,
                    searxngBaseUrl = _state.value.searxngUrl,
                )
            _state.update { it.copy(searchReport = report, isSearching = false, showSearchResults = true) }
        }
    }

    fun openSearchResultInBrowser(url: String) {
        _state.update { it.copy(showSearchResults = false, readerModeEnabled = false, readerPage = null) }
        navigateUser(url)
    }

    fun closeSearchResultsOverlay() {
        _state.update { it.copy(showSearchResults = false) }
    }

    fun toggleReaderMode(forceEnabled: Boolean? = null) {
        val next = forceEnabled ?: !_state.value.readerModeEnabled
        if (!next) {
            _state.update { it.copy(readerModeEnabled = false) }
            return
        }
        _state.update { it.copy(readerModeEnabled = true, isExtractingReader = true) }
        scope.launch {
            val extracted = extractCurrentPageAsMarkdown()
            _state.update { it.copy(readerModeEnabled = true, readerPage = extracted, isExtractingReader = false) }
        }
    }

    suspend fun extractCurrentPageAsMarkdown(maxChars: Int = 24_000): WebFetchPageResult? {
        val curUrl = _state.value.currentUrl
        if (curUrl.isBlank() || curUrl == "about:blank") return null
        val rawHtml = evaluateOuterHtml() ?: return null
        return withContext(Dispatchers.IO) { researchEngine.extractFromHtml(curUrl, rawHtml, maxChars) }
    }

    suspend fun agentRenderHtmlForUrl(url: String): String? {
        val nav = agentNavigate(url)
        if (nav.startsWith("PAUSED:") || nav.startsWith("error:")) return null
        delay(350L)
        return evaluateOuterHtml()
    }

    suspend fun agentExtractReadableMarkdown(maxChars: Int = 20_000): String {
        val page = extractCurrentPageAsMarkdown(maxChars) ?: return "No active web page loaded."
        if (page.isError) return "error: ${page.error}"
        return buildString {
                appendLine("# ${page.title.ifBlank { page.url }}")
                appendLine("Source: ${page.finalUrl}")
                page.byline?.let { appendLine("Byline: $it") }
                page.siteName?.let { appendLine("Site: $it") }
                appendLine()
                appendLine(page.markdown)
                if (page.links.isNotEmpty()) {
                    appendLine("\n## Key Extracted Links")
                    page.links.take(12).forEach { l -> appendLine("- [${l.text}](${l.url})") }
                }
            }
            .trim()
    }

    private suspend fun evaluateOuterHtml(): String? =
        withContext(Dispatchers.Main) {
            if (_state.value.userPausedAgent) return@withContext null
            ensureWebViewReadyForHeadlessOps()
            val deferred = CompletableDeferred<String>()
            webView.evaluateJavascript(
                "(() => document.documentElement ? document.documentElement.outerHTML : '')()"
            ) { v ->
                deferred.complete(v ?: "null")
            }
            val raw = withTimeoutOrNull(8_000L) { deferred.await() } ?: return@withContext null
            decodeEvaluateResult(raw).takeIf { it.isNotBlank() && it != "null" }
        }

    fun updateFindInPage(query: String) {
        _state.update { it.copy(findQuery = query) }
        scope.launch {
            if (query.isBlank()) {
                webView.clearMatches()
            } else {
                webView.findAllAsync(query)
            }
        }
    }

    fun findNextInPage(forward: Boolean = true) {
        scope.launch { webView.findNext(forward) }
    }

    fun navigateUser(rawUrl: String) {
        val normalized = BrowserUrlPolicy.normalizeUserInput(rawUrl)
        if (!BrowserUrlPolicy.isAllowedNavigation(normalized)) {
            recorder.appendConsole("WARN", "Unsupported URL: $rawUrl", "browser", 0)
            return
        }
        _state.update { it.copy(readerModeEnabled = false, readerPage = null) }
        scope.launch { webView.loadUrl(normalized) }
    }

    fun goBack() {
        scope.launch { if (webView.canGoBack()) webView.goBack() }
    }

    fun goForward() {
        scope.launch { if (webView.canGoForward()) webView.goForward() }
    }

    fun reload() {
        scope.launch { webView.reload() }
    }

    fun takeControlByUser() {
        _state.update {
            it.copy(
                controlMode = BrowserControlMode.USER_TAKEOVER,
                userPausedAgent = true,
                lastAgentAction = "Paused: user took control",
            )
        }
    }

    fun releaseAgentControl() {
        _state.update {
            if (it.controlMode == BrowserControlMode.IDLE && !it.userPausedAgent && it.lastAgentAction == null) it
            else it.copy(controlMode = BrowserControlMode.IDLE, userPausedAgent = false, lastAgentAction = null)
        }
    }

    fun resumeAgentControl() {
        _state.update {
            it.copy(
                controlMode = BrowserControlMode.AGENT_ACTIVE,
                userPausedAgent = false,
                lastAgentAction = "Agent control resumed",
            )
        }
    }

    fun resetAgentPause() = resumeAgentControl()

    fun allowAgentControl(actionLabel: String? = null) {
        if (_state.value.userPausedAgent) return
        _state.update {
            it.copy(
                controlMode = BrowserControlMode.AGENT_ACTIVE,
                lastAgentAction = actionLabel ?: "Agent automating WebView",
            )
        }
    }

    private fun ensureWebViewReadyForHeadlessOps() {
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
            lastSnapshotText = null
            lastSnapshotUrl = null

            val token = loadSeq.incrementAndGet()
            val loadSignal = CompletableDeferred<String?>()
            pendingLoad = token to loadSignal
            _state.update { it.copy(isLoading = true, progress = 0) }
            try {
                webView.loadUrl(normalized)
                val loadErr = withTimeoutOrNull(12_000L) { loadSignal.await() }
                if (loadErr == null && !loadSignal.isCompleted) {
                    webView.stopLoading()
                    return@withContext "error: Navigation to $normalized timed out"
                }
                if (!loadErr.isNullOrBlank()) {
                    return@withContext "error: Failed to load $normalized ($loadErr)"
                }
                "Navigated to ${_state.value.currentUrl} (title: ${_state.value.title})"
            } finally {
                if (pendingLoad?.first == token) {
                    pendingLoad = null
                }
            }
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

    /** Captures a structured numbered DOM/AX snapshot, returning a compact delta when unchanged-URL diffing applies. */
    suspend fun agentSnapshot(
        maxChars: Int = 18_000,
        includeBoxes: Boolean = false,
        diffIfSameUrl: Boolean = true,
    ): String {
        val rawJsonQuoted =
            agentEvaluateJs(BrowserDomBridge.buildSnapshotScript(maxChars, includeBoxes), "Capturing DOM snapshot")
        if (rawJsonQuoted.startsWith("PAUSED:") || rawJsonQuoted.startsWith("error:")) return rawJsonQuoted
        val snapshot = decodeEvaluateResult(rawJsonQuoted)
        val curUrl = _state.value.currentUrl
        val prev = lastSnapshotText
        val prevUrl = lastSnapshotUrl
        lastSnapshotText = snapshot
        lastSnapshotUrl = curUrl
        return if (diffIfSameUrl && prev != null && prevUrl == curUrl) {
            "Snapshot delta ($curUrl):\n" + BrowserDomBridge.diffSnapshots(prev, snapshot)
        } else {
            snapshot
        }
    }

    suspend fun agentClick(target: String): String {
        val raw = agentEvaluateJs(BrowserDomBridge.buildClickScript(target), "Clicking $target")
        return decodeEvaluateResult(raw)
    }

    suspend fun agentType(target: String, text: String, submitEnter: Boolean = false): String {
        val raw = agentEvaluateJs(BrowserDomBridge.buildTypeScript(target, text, submitEnter), "Typing into $target")
        return decodeEvaluateResult(raw)
    }

    suspend fun agentWaitFor(
        text: String? = null,
        textGone: String? = null,
        selector: String? = null,
        timeoutMs: Long = 10_000L,
        waitDomStable: Boolean = false,
    ): String {
        if (_state.value.userPausedAgent) {
            return "PAUSED: User took control of browser. Wait until user taps Resume Agent."
        }
        allowAgentControl("Waiting for page condition")
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(250L, 30_000L)
        val script = BrowserDomBridge.buildWaitProbeScript(text, textGone, selector)
        var lastLen = -1
        var stableCount = 0

        while (System.currentTimeMillis() < deadline) {
            val raw = agentEvaluateJs(script, "Polling page state")
            if (raw.startsWith("PAUSED:") || raw.startsWith("error:")) return raw
            val jsonStr = decodeEvaluateResult(raw)
            val obj = runCatching { JSONObject(jsonStr) }.getOrNull()
            if (obj != null) {
                val ready = obj.optBoolean("ready", false)
                val htmlLen = obj.optInt("htmlLen", -1)
                if (!waitDomStable && ready) {
                    return "Condition met (title: ${obj.optString("title")})"
                }
                if (waitDomStable && ready) {
                    if (htmlLen == lastLen && htmlLen >= 0) stableCount++ else stableCount = 0
                    lastLen = htmlLen
                    if (stableCount >= 2) return "DOM stabilized and condition met"
                }
            }
            delay(350L)
        }
        return "error: Timed out waiting after ${timeoutMs}ms"
    }

    suspend fun agentCaptureScreenshotBase64(maxWidthPx: Int = 1080): Pair<String, String>? =
        withContext(Dispatchers.Main) {
            if (_state.value.userPausedAgent) return@withContext null
            allowAgentControl("Capturing viewport screenshot")
            ensureWebViewReadyForHeadlessOps()
            BrowserDomBridge.captureScreenshotBase64(webView, maxWidthPx)
        }

    fun formatNetworkLogs(errorsOnly: Boolean = true, limit: Int = 40): String =
        recorder.formatNetworkLogs(errorsOnly = errorsOnly, limit = limit)

    fun clearConsoleLogs() = recorder.clear()

    fun destroy() {
        pendingLoad?.let { (_, signal) -> signal.complete("Browser disposed") }
        pendingLoad = null
        previewServer.stop()
        if (webViewInitialized) {
            val wv = webView
            wv.post {
                runCatching {
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.stopLoading()
                    wv.destroy()
                }
            }
        }
        scope.cancel()
    }

    private fun decodeEvaluateResult(raw: String): String =
        runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrElse { raw.trim('"') }
}
