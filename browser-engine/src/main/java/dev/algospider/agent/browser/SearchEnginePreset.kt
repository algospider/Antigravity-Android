package dev.algospider.agent.browser

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class SearchEnginePreset(
    val key: String,
    val label: String,
    val subtitle: String,
    val webUrlTemplate: String,
    val supportsApiSearch: Boolean,
) {
    MULTI(
        key = "multi",
        label = "All (RRF)",
        subtitle = "Meta-search fusion across DuckDuckGo, Bing, Wikipedia, GitHub, arXiv & StackOverflow",
        webUrlTemplate = "https://duckduckgo.com/?q=%s",
        supportsApiSearch = true,
    ),
    DUCKDUCKGO(
        key = "duckduckgo",
        label = "DuckDuckGo",
        subtitle = "Private general web search (HTML & Lite)",
        webUrlTemplate = "https://duckduckgo.com/?q=%s",
        supportsApiSearch = true,
    ),
    BING(
        key = "bing",
        label = "Bing",
        subtitle = "Broad web & technical docs index",
        webUrlTemplate = "https://www.bing.com/search?q=%s",
        supportsApiSearch = true,
    ),
    GOOGLE(
        key = "google",
        label = "Google",
        subtitle = "Interactive WebView Google Search",
        webUrlTemplate = "https://www.google.com/search?q=%s",
        supportsApiSearch = false,
    ),
    BRAVE(
        key = "brave",
        label = "Brave",
        subtitle = "Independent Brave Search index",
        webUrlTemplate = "https://search.brave.com/search?q=%s",
        supportsApiSearch = true,
    ),
    WIKIPEDIA(
        key = "wikipedia",
        label = "Wikipedia",
        subtitle = "Encyclopedic concepts & references",
        webUrlTemplate = "https://en.wikipedia.org/w/index.php?search=%s",
        supportsApiSearch = true,
    ),
    GITHUB(
        key = "github",
        label = "GitHub",
        subtitle = "Repositories, crates & open-source implementations",
        webUrlTemplate = "https://github.com/search?q=%s&type=repositories",
        supportsApiSearch = true,
    ),
    ARXIV(
        key = "arxiv",
        label = "arXiv",
        subtitle = "Research papers & preprints",
        webUrlTemplate = "https://arxiv.org/search/?query=%s&searchtype=all",
        supportsApiSearch = true,
    ),
    STACKOVERFLOW(
        key = "stackoverflow",
        label = "StackOverflow",
        subtitle = "Debugging & API Q&A",
        webUrlTemplate = "https://stackoverflow.com/search?q=%s",
        supportsApiSearch = true,
    ),
    CRATES_IO(
        key = "crates",
        label = "Crates.io",
        subtitle = "Rust crates & documentation",
        webUrlTemplate = "https://crates.io/search?q=%s",
        supportsApiSearch = true,
    ),
    SEARXNG(
        key = "searxng",
        label = "SearXNG",
        subtitle = "Custom self-hosted or public SearXNG instance",
        webUrlTemplate = "",
        supportsApiSearch = true,
    );

    fun buildSearchUrl(query: String, searxngBaseUrl: String = ""): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        if (this == SEARXNG) {
            val base = searxngBaseUrl.trim().trimEnd('/')
            return if (base.startsWith("http://") || base.startsWith("https://")) {
                "$base/search?q=$encoded"
            } else {
                "https://duckduckgo.com/?q=$encoded"
            }
        }
        return webUrlTemplate.replace("%s", encoded)
    }

    companion object {
        fun fromKey(raw: String?): SearchEnginePreset {
            val norm = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return when (norm) {
                "all",
                "meta",
                "rrf",
                "multi" -> MULTI
                "ddg",
                "duckduckgo" -> DUCKDUCKGO
                "bing" -> BING
                "google" -> GOOGLE
                "brave" -> BRAVE
                "wiki",
                "wikipedia",
                "docs" -> WIKIPEDIA
                "gh",
                "github",
                "code" -> GITHUB
                "arxiv",
                "papers" -> ARXIV
                "so",
                "stackoverflow" -> STACKOVERFLOW
                "crates",
                "crates.io",
                "rust" -> CRATES_IO
                "searx",
                "searxng" -> SEARXNG
                else -> MULTI
            }
        }
    }
}
