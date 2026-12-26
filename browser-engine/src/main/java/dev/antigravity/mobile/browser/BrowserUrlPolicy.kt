package dev.antigravity.mobile.browser

import java.net.URI

object BrowserUrlPolicy {

    private val ALLOWED_SCHEMES = setOf("http", "https", "about")
    private val KNOWN_OPAQUE_OR_UNSAFE_SCHEMES =
        setOf("about", "javascript", "file", "content", "data", "mailto", "tel")

    fun normalizeUserInput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "about:blank"
        if (trimmed.equals("about:blank", ignoreCase = true)) return "about:blank"

        val hasAuthorityScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(trimmed)
        val colonIdx = trimmed.indexOf(':')
        val prefixBeforeColon = if (colonIdx > 0) trimmed.substring(0, colonIdx).lowercase() else ""
        val hasKnownPrefixScheme = prefixBeforeColon in KNOWN_OPAQUE_OR_UNSAFE_SCHEMES

        if (!hasAuthorityScheme && !hasKnownPrefixScheme) {
            val hostPart = trimmed.substringBefore('/').substringBefore(':').lowercase()
            val isLocalhost =
                hostPart == "localhost" ||
                    hostPart == "127.0.0.1" ||
                    hostPart == "0.0.0.0" ||
                    hostPart == "10.0.2.2" ||
                    trimmed.startsWith("[::1]")
            val scheme = if (isLocalhost) "http" else "https"
            return "$scheme://$trimmed"
        }
        return trimmed
    }

    fun isAllowedNavigation(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.equals("about:blank", ignoreCase = true)) return true
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in ALLOWED_SCHEMES) return false
        if (scheme == "about") return trimmed.equals("about:blank", ignoreCase = true)
        return !uri.host.isNullOrBlank()
    }
}
