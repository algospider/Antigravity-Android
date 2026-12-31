package dev.algospider.agent.browser

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BrowserNetworkEntry(
    val method: String,
    val url: String,
    val statusCode: Int?,
    val detail: String,
    val timestamp: String,
) {
    val isFailure: Boolean
        get() = statusCode == null || statusCode >= 400
}

/**
 * Thread-safe bounded browser console/network diagnostics recorder with sensitive header redaction using java.time
 * thread-safe formatting.
 */
class BrowserConsoleRecorder(
    private val maxConsoleEntries: Int = 200,
    private val maxNetworkEntries: Int = 250,
    private val maxTotalChars: Int = 768 * 1024,
) {
    private val lock = Any()
    private val consoleDeque = ArrayDeque<BrowserConsoleEntry>()
    private val networkDeque = ArrayDeque<BrowserNetworkEntry>()
    private var totalChars = 0

    private val _consoleLogs = MutableStateFlow<List<BrowserConsoleEntry>>(emptyList())
    val consoleLogs: StateFlow<List<BrowserConsoleEntry>> = _consoleLogs.asStateFlow()

    private val _networkLogs = MutableStateFlow<List<BrowserNetworkEntry>>(emptyList())
    val networkLogs: StateFlow<List<BrowserNetworkEntry>> = _networkLogs.asStateFlow()

    fun appendConsole(level: String, message: String, source: String, line: Int) {
        val cleanMsg = redactSensitiveTokens(message.take(600))
        val entry =
            BrowserConsoleEntry(
                level = level,
                message = cleanMsg,
                source = source.substringAfterLast('/'),
                line = line,
                timestamp = nowStamp(),
            )
        synchronized(lock) {
            consoleDeque.addLast(entry)
            totalChars += cleanMsg.length + entry.source.length
            trimToBudgetLocked()
            _consoleLogs.value = consoleDeque.toList()
        }
    }

    fun recordNetworkFailure(method: String, url: String, statusCode: Int?, detail: String) {
        val safeUrl = stripSensitiveQueryParams(url.take(360))
        val cleanDetail = redactSensitiveTokens(detail.take(240))
        val entry =
            BrowserNetworkEntry(
                method = method.ifBlank { "GET" },
                url = safeUrl,
                statusCode = statusCode,
                detail = cleanDetail,
                timestamp = nowStamp(),
            )
        synchronized(lock) {
            networkDeque.addLast(entry)
            totalChars += safeUrl.length + cleanDetail.length
            trimToBudgetLocked()
            _networkLogs.value = networkDeque.toList()
        }
    }

    fun formatNetworkLogs(errorsOnly: Boolean = true, limit: Int = 40): String {
        val snapshot =
            synchronized(lock) { networkDeque.filter { !errorsOnly || it.isFailure }.takeLast(limit.coerceIn(1, 200)) }
        if (snapshot.isEmpty()) {
            return if (errorsOnly) "No HTTP 4xx/5xx or failed network requests recorded."
            else "No network events recorded."
        }
        return snapshot.joinToString("\n") { e ->
            val code = e.statusCode?.toString() ?: "FAILED"
            "[${e.timestamp}] ${e.method} $code ${e.url}${if (e.detail.isNotBlank()) " — ${e.detail}" else ""}"
        }
    }

    fun clear() {
        synchronized(lock) {
            consoleDeque.clear()
            networkDeque.clear()
            totalChars = 0
            _consoleLogs.value = emptyList()
            _networkLogs.value = emptyList()
        }
    }

    private fun trimToBudgetLocked() {
        while (consoleDeque.size > maxConsoleEntries) {
            val evicted = consoleDeque.removeFirst()
            totalChars = (totalChars - evicted.message.length - evicted.source.length).coerceAtLeast(0)
        }
        while (networkDeque.size > maxNetworkEntries) {
            val evicted = networkDeque.removeFirst()
            totalChars = (totalChars - evicted.url.length - evicted.detail.length).coerceAtLeast(0)
        }
        while (totalChars > maxTotalChars && (networkDeque.isNotEmpty() || consoleDeque.isNotEmpty())) {
            if (networkDeque.isNotEmpty()) {
                val evicted = networkDeque.removeFirst()
                totalChars = (totalChars - evicted.url.length - evicted.detail.length).coerceAtLeast(0)
            } else {
                val evicted = consoleDeque.removeFirst()
                totalChars = (totalChars - evicted.message.length - evicted.source.length).coerceAtLeast(0)
            }
        }
    }

    companion object {
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
        private val TOKEN_REGEX =
            Regex(
                """(?i)\b((?:authorization\s*[:=]\s*(?:bearer|basic)\s+|bearer\s+|(?:token|cookie|authorization)\s*[:=]\s*))[^\s;,"']+"""
            )
        private val QUERY_SECRET_REGEX =
            Regex("""([?&](?:token|key|secret|auth|password|code|session)=)[^&]+""", RegexOption.IGNORE_CASE)

        fun nowStamp(): String = TIME_FMT.format(Instant.now().atZone(ZoneId.systemDefault()))

        fun redactSensitiveTokens(text: String): String =
            TOKEN_REGEX.replace(text) { m -> "${m.groupValues[1]}<REDACTED>" }

        fun stripSensitiveQueryParams(url: String): String = QUERY_SECRET_REGEX.replace(url, "$1<REDACTED>")
    }
}
