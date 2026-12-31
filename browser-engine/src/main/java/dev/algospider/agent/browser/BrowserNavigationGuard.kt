package dev.algospider.agent.browser

import java.net.URI
import java.util.Locale

/**
 * URL normalization, unknown-scheme blocking, and SSRF cross-origin loopback/private-network protection for WebView
 * navigation and subresource requests.
 */
object BrowserNavigationGuard {

    private val PRIVATE_IPV4_PREFIXES = listOf("127.", "10.", "192.168.", "169.254.", "0.0.0.0")

    fun isLoopbackOrPrivateHost(host: String?): Boolean {
        val norm = host?.trim()?.lowercase(Locale.US)?.removeSurrounding("[", "]") ?: return false
        if (norm.isEmpty()) return false
        if (norm == "localhost" || norm == "::1" || norm == "0:0:0:0:0:0:0:1" || norm.endsWith(".local")) {
            return true
        }
        if (PRIVATE_IPV4_PREFIXES.any { norm == it.trimEnd('.') || norm.startsWith(it) }) {
            return true
        }
        val parts = norm.split('.')
        if (parts.size == 4) {
            val first = parts[0].toIntOrNull()
            val second = parts[1].toIntOrNull()
            if (first == 172 && second != null && second in 16..31) return true
            if (first == 100 && second != null && second in 64..127) return true
        }
        return false
    }

    /**
     * Blocks dangerous schemes everywhere and prevents external public websites from making silent subresource
     * (`fetch`/`xhr`/`img`) calls into the device's local loopback preview servers or LAN services (SSRF / DNS
     * rebinding).
     */
    fun shouldBlockSubresourceRequest(pageUrl: String?, requestUrl: String?): Boolean {
        val req = requestUrl?.trim().orEmpty()
        if (req.isEmpty()) return false
        val reqUri = runCatching { URI(req) }.getOrNull() ?: return true
        val reqScheme = reqUri.scheme?.lowercase(Locale.US) ?: return false
        if (reqScheme in BLOCKED_SUBRESOURCE_SCHEMES) return true
        if (reqScheme != "http" && reqScheme != "https") return false

        val reqHost = reqUri.host ?: return true
        if (!isLoopbackOrPrivateHost(reqHost)) return false

        val pageHost = runCatching { pageUrl?.let { URI(it).host } }.getOrNull()
        // Allow local preview pages to talk to loopback/local dev servers, block public pages hitting loopback/LAN.
        if (pageHost == null) return false
        return !isLoopbackOrPrivateHost(pageHost)
    }

    private val BLOCKED_SUBRESOURCE_SCHEMES = setOf("file", "content", "intent", "javascript", "android-app")
}
