package dev.algospider.agent.browser

import java.net.URI

sealed interface OmniboxDestination {
    data class Url(val url: String) : OmniboxDestination

    data class SearchQuery(val query: String, val engine: SearchEnginePreset, val searchUrl: String) :
        OmniboxDestination
}

object BrowserUrlPolicy {

    private val ALLOWED_SCHEMES = setOf("http", "https", "about")
    private val KNOWN_OPAQUE_OR_UNSAFE_SCHEMES =
        setOf("about", "javascript", "file", "content", "data", "mailto", "tel")

    private val HOST_WITH_PORT_OR_TLD = Regex("""^[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?::\d+)?(?:/.*)?$""")

    fun looksLikeUrlOrHost(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.equals("about:blank", ignoreCase = true)) return true
        if (trimmed.any { it.isWhitespace() }) return false
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(trimmed)) return true
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx > 0) {
            val prefix = trimmed.substring(0, colonIdx).lowercase()
            if (prefix in KNOWN_OPAQUE_OR_UNSAFE_SCHEMES) return true
        }
        val hostPart = trimmed.substringBefore('/').substringBefore(':').lowercase()
        if (
            hostPart == "localhost" ||
                hostPart == "127.0.0.1" ||
                hostPart == "0.0.0.0" ||
                hostPart == "10.0.2.2" ||
                trimmed.startsWith("[::1]")
        ) {
            return true
        }
        return HOST_WITH_PORT_OR_TLD.matches(trimmed)
    }

    fun resolveOmniboxInput(
        raw: String,
        engine: SearchEnginePreset = SearchEnginePreset.MULTI,
        searxngBaseUrl: String = "",
    ): OmniboxDestination {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return OmniboxDestination.Url("about:blank")
        if (looksLikeUrlOrHost(trimmed)) {
            return OmniboxDestination.Url(normalizeUserInput(trimmed))
        }
        return OmniboxDestination.SearchQuery(
            query = trimmed,
            engine = engine,
            searchUrl = engine.buildSearchUrl(trimmed, searxngBaseUrl),
        )
    }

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
