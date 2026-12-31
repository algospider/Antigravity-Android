package dev.algospider.agent.browser

import dev.algospider.agent.workspace.NativeWorkspaceBridge
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

@Serializable
data class WebSearchHit(
    val title: String,
    val url: String,
    val canonicalUrl: String,
    val snippet: String? = null,
    val engines: List<String> = emptyList(),
    val score: Double = 0.0,
)

@Serializable
data class EngineSearchStatus(
    val engine: String,
    val ok: Boolean,
    val hitCount: Int = 0,
    val skippedCooldown: Boolean = false,
    val error: String? = null,
)

@Serializable
data class WebSearchReport(
    val query: String,
    val engineKey: String,
    val hits: List<WebSearchHit>,
    val engineStatuses: List<EngineSearchStatus>,
    val elapsedMs: Long,
    val fromCache: Boolean = false,
)

data class WebFetchPageResult(
    val url: String,
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String,
    val title: String,
    val byline: String? = null,
    val siteName: String? = null,
    val excerpt: String? = null,
    val markdown: String,
    val links: List<NativeWorkspaceBridge.WebLinkDto> = emptyList(),
    val usedBrowserRender: Boolean = false,
    val error: String? = null,
) {
    val isError: Boolean
        get() = error != null && markdown.isBlank()
}

data class WebResearchDossier(val query: String, val searchReport: WebSearchReport, val pages: List<WebFetchPageResult>)

data class SearchEndpointsConfig(
    val duckduckgoHtmlUrl: String = "https://html.duckduckgo.com/html/",
    val duckduckgoLiteUrl: String = "https://lite.duckduckgo.com/lite/",
    val bingUrl: String = "https://www.bing.com/search",
    val braveUrl: String = "https://search.brave.com/search",
    val wikipediaApiUrl: String = "https://en.wikipedia.org/w/api.php",
    val githubSearchApiUrl: String = "https://api.github.com/search/repositories",
    val arxivApiUrl: String = "https://export.arxiv.org/api/query",
    val stackOverflowApiUrl: String = "https://api.stackexchange.com/2.3/search/advanced",
    val cratesIoApiUrl: String = "https://crates.io/api/v1/crates",
)

/**
 * Lightweight open-source meta-search & readability web research engine modeled on `metasearch-rust` (concurrent
 * fan-out with per-engine cooldowns, URL canonicalization, and Reciprocal Rank Fusion) paired with Rust
 * `dom_smoothie` + `htmd` HTML-to-Markdown extraction.
 */
class WebResearchEngine(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val endpoints: SearchEndpointsConfig = SearchEndpointsConfig(),
    private val cacheTtlMs: Long = 5 * 60_000L,
    private val fanOutDeadlineMs: Long = 6_500L,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val responseCache = LinkedHashMap<String, Pair<Long, WebSearchReport>>(64, 0.75f, true)

    suspend fun search(
        query: String,
        engine: SearchEnginePreset = SearchEnginePreset.MULTI,
        maxResults: Int = 10,
        searxngBaseUrl: String = "",
        bypassCache: Boolean = false,
    ): WebSearchReport =
        withContext(Dispatchers.IO) {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) {
                return@withContext WebSearchReport(
                    query = "",
                    engineKey = engine.key,
                    hits = emptyList(),
                    engineStatuses = emptyList(),
                    elapsedMs = 0L,
                )
            }

            val boundedMax = maxResults.coerceIn(1, 30)
            val cacheKey = "${engine.key}|${searxngBaseUrl.trim()}|$boundedMax|${cleanQuery.lowercase(Locale.US)}"
            if (!bypassCache) {
                synchronized(responseCache) {
                    val cached = responseCache[cacheKey]
                    if (cached != null && System.currentTimeMillis() - cached.first <= cacheTtlMs) {
                        return@withContext cached.second.copy(fromCache = true)
                    }
                }
            }

            val startMs = System.currentTimeMillis()
            val selectedEngines = resolveTargetEngines(engine, cleanQuery, searxngBaseUrl)
            val perEngineCap = boundedMax.coerceAtLeast(8)

            val batches = mutableListOf<NativeWorkspaceBridge.FusedSearchBatchInput>()
            val statuses = mutableListOf<EngineSearchStatus>()

            val outcomes = coroutineScope {
                selectedEngines
                    .map { target ->
                        async {
                            if (isOnCooldown(target.key)) {
                                Triple(
                                    target,
                                    emptyList<NativeWorkspaceBridge.SerpHitDto>(),
                                    EngineSearchStatus(
                                        engine = target.key,
                                        ok = false,
                                        skippedCooldown = true,
                                        error = "Cooling down after recent rate limit or error",
                                    ),
                                )
                            } else {
                                val res =
                                    withTimeoutOrNull(fanOutDeadlineMs) {
                                        runCatching {
                                            querySingleEngine(target, cleanQuery, perEngineCap, searxngBaseUrl)
                                        }
                                    }
                                when {
                                    res == null ->
                                        Triple(
                                            target,
                                            emptyList(),
                                            EngineSearchStatus(
                                                engine = target.key,
                                                ok = false,
                                                error = "Timed out after ${fanOutDeadlineMs}ms",
                                            ),
                                        )
                                    res.isSuccess -> {
                                        val hits = res.getOrThrow()
                                        cooldownUntilMs.remove(target.key)
                                        Triple(
                                            target,
                                            hits,
                                            EngineSearchStatus(engine = target.key, ok = true, hitCount = hits.size),
                                        )
                                    }
                                    else -> {
                                        val err = res.exceptionOrNull()
                                        val isRateLimit =
                                            err is UpstreamHttpException && (err.code == 429 || err.code == 403)
                                        val cooldownWindow = if (isRateLimit) 300_000L else 30_000L
                                        cooldownUntilMs[target.key] = System.currentTimeMillis() + cooldownWindow
                                        Triple(
                                            target,
                                            emptyList(),
                                            EngineSearchStatus(
                                                engine = target.key,
                                                ok = false,
                                                error = err?.message ?: "Search failed",
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    .awaitAll()
            }

            for ((target, hits, status) in outcomes) {
                statuses += status
                if (hits.isNotEmpty()) {
                    batches += NativeWorkspaceBridge.FusedSearchBatchInput(engine = target.key, hits = hits)
                }
            }

            val fused = fuseBatches(batches, boundedMax)
            val report =
                WebSearchReport(
                    query = cleanQuery,
                    engineKey = engine.key,
                    hits = fused,
                    engineStatuses = statuses,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                )

            if (fused.isNotEmpty()) {
                synchronized(responseCache) {
                    if (responseCache.size >= 64) {
                        val oldest = responseCache.entries.firstOrNull()?.key
                        if (oldest != null) responseCache.remove(oldest)
                    }
                    responseCache[cacheKey] = System.currentTimeMillis() to report
                }
            }
            report
        }

    suspend fun fetchAndExtract(
        rawUrl: String,
        maxChars: Int = 18_000,
        allowPrivateNetwork: Boolean = false,
        jsRenderFallback: (suspend (String) -> String?)? = null,
    ): WebFetchPageResult =
        withContext(Dispatchers.IO) {
            val normalizedUrl = normalizeFetchUrl(rawUrl.trim())
            val guardError = validateFetchUrl(normalizedUrl, allowPrivateNetwork)
            if (guardError != null) {
                return@withContext WebFetchPageResult(
                    url = rawUrl,
                    finalUrl = normalizedUrl,
                    statusCode = 0,
                    contentType = "",
                    title = "",
                    markdown = "",
                    error = guardError,
                )
            }

            val direct =
                runCatching {
                        val req =
                            Request.Builder()
                                .url(normalizedUrl)
                                .header("User-Agent", APP_USER_AGENT)
                                .header(
                                    "Accept",
                                    "text/html,application/xhtml+xml,application/json,text/plain;q=0.9,*/*;q=0.8",
                                )
                                .header("Accept-Language", "en-US,en;q=0.9")
                                .build()
                        httpClient.newCall(req).execute().use { resp ->
                            val finalUrl = resp.request.url.toString()
                            val code = resp.code
                            val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                            val body = resp.body.string()
                            if (!resp.isSuccessful) {
                                return@use WebFetchPageResult(
                                    url = rawUrl,
                                    finalUrl = finalUrl,
                                    statusCode = code,
                                    contentType = contentType,
                                    title = "",
                                    markdown = "",
                                    error = "HTTP $code ${resp.message}",
                                )
                            }
                            if (contentType.contains("html") || body.trimStart().startsWith("<", ignoreCase = true)) {
                                val extracted = extractFromHtml(finalUrl, body, maxChars)
                                extracted.copy(
                                    url = rawUrl,
                                    finalUrl = finalUrl,
                                    statusCode = code,
                                    contentType = contentType,
                                )
                            } else {
                                WebFetchPageResult(
                                    url = rawUrl,
                                    finalUrl = finalUrl,
                                    statusCode = code,
                                    contentType = contentType,
                                    title = finalUrl.substringAfterLast('/').ifBlank { finalUrl },
                                    markdown = body.take(maxChars),
                                )
                            }
                        }
                    }
                    .getOrElse { err ->
                        WebFetchPageResult(
                            url = rawUrl,
                            finalUrl = normalizedUrl,
                            statusCode = 0,
                            contentType = "",
                            title = "",
                            markdown = "",
                            error = "Fetch error: ${err.message}",
                        )
                    }

            val needsBrowserFallback =
                jsRenderFallback != null &&
                    (direct.markdown.trim().length < 120 ||
                        direct.markdown.contains("enable javascript", ignoreCase = true) ||
                        direct.statusCode == 403)
            if (needsBrowserFallback) {
                val renderedHtml = runCatching { jsRenderFallback.invoke(normalizedUrl) }.getOrNull()
                if (!renderedHtml.isNullOrBlank()) {
                    val parsed = extractFromHtml(normalizedUrl, renderedHtml, maxChars)
                    if (parsed.markdown.trim().length > direct.markdown.trim().length) {
                        return@withContext parsed.copy(url = rawUrl, usedBrowserRender = true)
                    }
                }
            }
            direct
        }

    fun extractFromHtml(url: String, html: String, maxChars: Int = 18_000): WebFetchPageResult {
        val native = NativeWorkspaceBridge.extractReadableMarkdown(url, html, maxChars)
        if (native != null && native.ok) {
            return WebFetchPageResult(
                url = url,
                finalUrl = url,
                statusCode = 200,
                contentType = "text/html",
                title = native.title,
                byline = native.byline,
                siteName = native.siteName,
                excerpt = native.excerpt,
                markdown = native.markdown,
                links = native.links,
            )
        }
        return kotlinHtmlFallback(url, html, maxChars)
    }

    suspend fun researchTopic(
        query: String,
        engine: SearchEnginePreset = SearchEnginePreset.MULTI,
        maxSearchResults: Int = 10,
        fetchTopK: Int = 3,
        maxCharsPerPage: Int = 10_000,
        searxngBaseUrl: String = "",
        jsRenderFallback: (suspend (String) -> String?)? = null,
    ): WebResearchDossier {
        val report =
            search(query = query, engine = engine, maxResults = maxSearchResults, searxngBaseUrl = searxngBaseUrl)
        val targets = report.hits.take(fetchTopK.coerceIn(0, 6))
        val pages =
            if (targets.isEmpty()) {
                emptyList()
            } else {
                coroutineScope {
                    targets
                        .map { hit ->
                            async {
                                fetchAndExtract(
                                    rawUrl = hit.url,
                                    maxChars = maxCharsPerPage,
                                    allowPrivateNetwork = false,
                                    jsRenderFallback = jsRenderFallback,
                                )
                            }
                        }
                        .awaitAll()
                }
            }
        return WebResearchDossier(query = query.trim(), searchReport = report, pages = pages)
    }

    private fun resolveTargetEngines(
        preset: SearchEnginePreset,
        query: String,
        searxngBaseUrl: String,
    ): List<SearchEnginePreset> {
        if (preset == SearchEnginePreset.GOOGLE) {
            // Interactive Google uses WebView directly; programmatic search uses DDG + Bing fallback.
            return listOf(SearchEnginePreset.DUCKDUCKGO, SearchEnginePreset.BING)
        }
        if (preset != SearchEnginePreset.MULTI) {
            return listOf(preset)
        }
        val list =
            mutableListOf(
                SearchEnginePreset.DUCKDUCKGO,
                SearchEnginePreset.BING,
                SearchEnginePreset.WIKIPEDIA,
                SearchEnginePreset.GITHUB,
                SearchEnginePreset.STACKOVERFLOW,
            )
        val low = query.lowercase(Locale.US)
        if (low.contains("arxiv") || low.contains("paper") || low.contains("research") || low.contains("benchmark")) {
            list += SearchEnginePreset.ARXIV
        }
        if (low.contains("rust") || low.contains("crate") || low.contains("cargo")) {
            list += SearchEnginePreset.CRATES_IO
        }
        if (searxngBaseUrl.trim().startsWith("http")) {
            list += SearchEnginePreset.SEARXNG
        }
        return list.distinct()
    }

    private fun isOnCooldown(engineKey: String): Boolean {
        val until = cooldownUntilMs[engineKey] ?: return false
        if (System.currentTimeMillis() >= until) {
            cooldownUntilMs.remove(engineKey)
            return false
        }
        return true
    }

    private fun querySingleEngine(
        engine: SearchEnginePreset,
        query: String,
        maxResults: Int,
        searxngBaseUrl: String,
    ): List<NativeWorkspaceBridge.SerpHitDto> =
        when (engine) {
            SearchEnginePreset.DUCKDUCKGO -> queryDuckDuckGo(query, maxResults)
            SearchEnginePreset.BING ->
                queryHtmlSerp("bing", endpoints.bingUrl, mapOf("q" to query, "setlang" to "en"), maxResults)
            SearchEnginePreset.BRAVE ->
                queryHtmlSerp("brave", endpoints.braveUrl, mapOf("q" to query, "source" to "web"), maxResults)
            SearchEnginePreset.WIKIPEDIA -> queryWikipedia(query, maxResults)
            SearchEnginePreset.GITHUB -> queryGitHub(query, maxResults)
            SearchEnginePreset.ARXIV -> queryArxiv(query, maxResults)
            SearchEnginePreset.STACKOVERFLOW -> queryStackOverflow(query, maxResults)
            SearchEnginePreset.CRATES_IO -> queryCratesIo(query, maxResults)
            SearchEnginePreset.SEARXNG -> querySearxng(searxngBaseUrl, query, maxResults)
            SearchEnginePreset.MULTI,
            SearchEnginePreset.GOOGLE -> queryDuckDuckGo(query, maxResults)
        }

    private fun queryDuckDuckGo(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val primary = runCatching {
            queryHtmlSerp("duckduckgo", endpoints.duckduckgoHtmlUrl, mapOf("q" to query), maxResults)
        }
        val firstHits = primary.getOrNull().orEmpty()
        if (firstHits.isNotEmpty()) return firstHits

        val lite = queryHtmlSerp("duckduckgo_lite", endpoints.duckduckgoLiteUrl, mapOf("q" to query), maxResults)
        if (lite.isNotEmpty()) return lite
        primary.exceptionOrNull()?.let { throw it }
        return emptyList()
    }

    private fun queryHtmlSerp(
        parserEngine: String,
        baseUrl: String,
        queryParams: Map<String, String>,
        maxResults: Int,
    ): List<NativeWorkspaceBridge.SerpHitDto> {
        val fullUrl = buildUrlWithParams(baseUrl, queryParams)
        val html = fetchTextOrThrow(fullUrl, BROWSER_USER_AGENT)
        val native = NativeWorkspaceBridge.parseSerpHtml(parserEngine, baseUrl, html, maxResults)
        if (native != null && native.ok) {
            if (native.blocked) {
                throw UpstreamHttpException(429, native.blockedReason ?: "Bot challenge detected on $parserEngine")
            }
            return native.hits
        }
        return kotlinSerpFallback(parserEngine, baseUrl, html, maxResults)
    }

    private fun queryWikipedia(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val url =
            buildUrlWithParams(
                endpoints.wikipediaApiUrl,
                mapOf(
                    "action" to "query",
                    "list" to "search",
                    "srsearch" to query,
                    "format" to "json",
                    "srlimit" to maxResults.coerceIn(1, 10).toString(),
                ),
            )
        val raw = fetchTextOrThrow(url, APP_USER_AGENT)
        val root = json.parseToJsonElement(raw).jsonObject
        val items = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            val slug = URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8.name())
            val rawSnippet = obj["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val cleanSnippet = Jsoup.parse(rawSnippet).text().trim().ifEmpty { null }
            NativeWorkspaceBridge.SerpHitDto(
                title = "$title — Wikipedia",
                url = "https://en.wikipedia.org/wiki/$slug",
                snippet = cleanSnippet,
                engine = SearchEnginePreset.WIKIPEDIA.key,
            )
        }
    }

    private fun queryGitHub(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val url =
            buildUrlWithParams(
                endpoints.githubSearchApiUrl,
                mapOf(
                    "q" to query,
                    "sort" to "stars",
                    "order" to "desc",
                    "per_page" to maxResults.coerceIn(1, 10).toString(),
                ),
            )
        val raw = fetchTextOrThrow(url, APP_USER_AGENT, accept = "application/vnd.github+json")
        val items = json.parseToJsonElement(raw).jsonObject["items"]?.jsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val fullName = obj["full_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val htmlUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val stars = obj["stargazers_count"]?.jsonPrimitive?.intOrNull ?: 0
            val lang = obj["language"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val meta =
                buildString {
                        if (lang.isNotBlank()) append("[$lang · ★$stars] ") else append("[★$stars] ")
                        append(desc)
                    }
                    .trim()
            NativeWorkspaceBridge.SerpHitDto(
                title = fullName,
                url = htmlUrl,
                snippet = meta.ifBlank { null },
                engine = SearchEnginePreset.GITHUB.key,
            )
        }
    }

    private fun queryArxiv(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val url =
            buildUrlWithParams(
                endpoints.arxivApiUrl,
                mapOf(
                    "search_query" to "all:$query",
                    "start" to "0",
                    "max_results" to maxResults.coerceIn(1, 8).toString(),
                ),
            )
        val xml = fetchTextOrThrow(url, APP_USER_AGENT)
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        return doc.select("entry").mapNotNull { entry ->
            val title = entry.selectFirst("title")?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            val idUrl = entry.selectFirst("id")?.text()?.trim().orEmpty()
            val summary = entry.selectFirst("summary")?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            if (title.isEmpty() || !idUrl.startsWith("http")) return@mapNotNull null
            NativeWorkspaceBridge.SerpHitDto(
                title = title,
                url = idUrl,
                snippet = summary.take(260).ifBlank { null },
                engine = SearchEnginePreset.ARXIV.key,
            )
        }
    }

    private fun queryStackOverflow(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val url =
            buildUrlWithParams(
                endpoints.stackOverflowApiUrl,
                mapOf(
                    "order" to "desc",
                    "sort" to "relevance",
                    "site" to "stackoverflow",
                    "pagesize" to maxResults.coerceIn(1, 8).toString(),
                    "q" to query,
                ),
            )
        val raw = fetchTextOrThrow(url, APP_USER_AGENT)
        val items = json.parseToJsonElement(raw).jsonObject["items"]?.jsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = Jsoup.parse(rawTitle).text().trim()
            val link = obj["link"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val score = obj["score"]?.jsonPrimitive?.intOrNull ?: 0
            val answers = obj["answer_count"]?.jsonPrimitive?.intOrNull ?: 0
            val accepted = obj["is_answered"]?.jsonPrimitive?.booleanOrNull == true
            val tags =
                obj["tags"]
                    ?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.take(4)
                    ?.joinToString(", ")
                    .orEmpty()
            val badge = if (accepted) "answered" else "$answers answers"
            NativeWorkspaceBridge.SerpHitDto(
                title = title,
                url = link,
                snippet = "StackOverflow · score $score · $badge" + if (tags.isNotBlank()) " [$tags]" else "",
                engine = SearchEnginePreset.STACKOVERFLOW.key,
            )
        }
    }

    private fun queryCratesIo(query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val url =
            buildUrlWithParams(
                endpoints.cratesIoApiUrl,
                mapOf("q" to query, "per_page" to maxResults.coerceIn(1, 8).toString()),
            )
        val raw = fetchTextOrThrow(url, APP_USER_AGENT)
        val crates = json.parseToJsonElement(raw).jsonObject["crates"]?.jsonArray ?: return emptyList()
        return crates.mapNotNull { el ->
            val obj = el.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val version = obj["max_version"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            NativeWorkspaceBridge.SerpHitDto(
                title = "$name ($version) — crates.io",
                url = "https://crates.io/crates/$name",
                snippet = desc.ifBlank { null },
                engine = SearchEnginePreset.CRATES_IO.key,
            )
        }
    }

    private fun querySearxng(baseUrl: String, query: String, maxResults: Int): List<NativeWorkspaceBridge.SerpHitDto> {
        val trimmed = baseUrl.trim().trimEnd('/')
        val err = validateFetchUrl(trimmed, allowPrivateNetwork = true)
        if (err != null) throw IllegalArgumentException("SearXNG URL invalid or not configured: $err")
        val searchBase = "$trimmed/search"
        val jsonUrl = buildUrlWithParams(searchBase, mapOf("q" to query, "format" to "json"))
        val raw = fetchTextOrThrow(jsonUrl, APP_USER_AGENT)
        if (raw.trimStart().startsWith("{")) {
            val arr = json.parseToJsonElement(raw).jsonObject["results"]?.jsonArray ?: JsonArray(emptyList())
            val out =
                arr.take(maxResults).mapNotNull { el ->
                    val obj = el.jsonObject
                    val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val snippet = obj["content"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (title.isEmpty() || !url.startsWith("http")) null
                    else NativeWorkspaceBridge.SerpHitDto(title, url, snippet, SearchEnginePreset.SEARXNG.key)
                }
            if (out.isNotEmpty()) return out
        }
        return queryHtmlSerp("searxng", searchBase, mapOf("q" to query), maxResults)
    }

    private fun fetchTextOrThrow(url: String, userAgent: String, accept: String = "*/*"): String {
        val req =
            Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", accept)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) {
                throw UpstreamHttpException(resp.code, "HTTP ${resp.code} ${resp.message}")
            }
            return body
        }
    }

    private fun fuseBatches(
        batches: List<NativeWorkspaceBridge.FusedSearchBatchInput>,
        maxResults: Int,
    ): List<WebSearchHit> {
        val native = NativeWorkspaceBridge.fuseSearchResults(batches, maxResults)
        if (native != null && native.ok) {
            return native.results.map { r ->
                WebSearchHit(
                    title = r.title,
                    url = r.url,
                    canonicalUrl = r.canonicalUrl,
                    snippet = r.snippet,
                    engines = r.engines,
                    score = r.score,
                )
            }
        }
        // Kotlin RRF fallback when native library is absent.
        val map = LinkedHashMap<String, MutableFusedHit>()
        for (batch in batches) {
            var rank = 0
            for (hit in batch.hits) {
                val canon = normalizeCanonicalUrlFallback(hit.url) ?: continue
                rank++
                val score = 1.0 / (60.0 + rank)
                val existing = map[canon]
                val source = hit.engine.ifBlank { batch.engine }
                if (existing != null) {
                    existing.score += score
                    if (source.isNotBlank() && source !in existing.engines) existing.engines += source
                    if ((hit.snippet?.length ?: 0) > (existing.snippet?.length ?: 0)) {
                        existing.snippet = hit.snippet
                    }
                } else {
                    map[canon] =
                        MutableFusedHit(
                            title = hit.title,
                            url = hit.url,
                            canonicalUrl = canon,
                            snippet = hit.snippet,
                            engines = if (source.isNotBlank()) mutableListOf(source) else mutableListOf(),
                            score = score,
                        )
                }
            }
        }
        return map.values
            .sortedWith(compareByDescending<MutableFusedHit> { it.score }.thenBy { it.title })
            .take(maxResults)
            .map { WebSearchHit(it.title, it.url, it.canonicalUrl, it.snippet, it.engines, it.score) }
    }

    private fun kotlinSerpFallback(
        engine: String,
        baseUrl: String,
        html: String,
        maxResults: Int,
    ): List<NativeWorkspaceBridge.SerpHitDto> {
        val doc = Jsoup.parse(html, baseUrl)
        return when (engine) {
            "duckduckgo" ->
                doc.select("div.result")
                    .mapNotNull { el ->
                        val a = el.selectFirst("a.result__a") ?: return@mapNotNull null
                        val title = a.text().trim()
                        val href = unwrapDuckUrl(a.attr("href"))
                        val snippet = el.selectFirst("a.result__snippet, .result__snippet")?.text()?.trim()
                        if (title.isBlank() || !href.startsWith("http")) null
                        else NativeWorkspaceBridge.SerpHitDto(title, href, snippet, "duckduckgo")
                    }
                    .take(maxResults)
            "duckduckgo_lite" ->
                doc.select("a.result-link")
                    .mapNotNull { a ->
                        val title = a.text().trim()
                        val href = unwrapDuckUrl(a.attr("href"))
                        if (title.isBlank() || !href.startsWith("http")) null
                        else NativeWorkspaceBridge.SerpHitDto(title, href, null, "duckduckgo")
                    }
                    .take(maxResults)
            "bing" ->
                doc.select("li.b_algo")
                    .mapNotNull { el ->
                        val a = el.selectFirst("h2 a") ?: return@mapNotNull null
                        val title = a.text().trim()
                        val href = a.absUrl("href")
                        val snippet = el.selectFirst(".b_caption p")?.text()?.trim()
                        if (title.isBlank() || !href.startsWith("http")) null
                        else NativeWorkspaceBridge.SerpHitDto(title, href, snippet, "bing")
                    }
                    .take(maxResults)
            else -> emptyList()
        }
    }

    private fun kotlinHtmlFallback(url: String, html: String, maxChars: Int): WebFetchPageResult {
        val doc = Jsoup.parse(html, url)
        val title = doc.title().trim()
        doc.select("script, style, noscript, iframe, svg").remove()
        val main = doc.selectFirst("article, main") ?: doc.body()
        val text = main.text().replace(Regex("""\s+"""), " ").trim().take(maxChars)
        val links =
            doc.select("a[href]")
                .mapNotNull { a ->
                    val href = a.absUrl("href").trim()
                    val t = a.text().trim().take(100)
                    if (href.startsWith("http") && t.isNotEmpty()) NativeWorkspaceBridge.WebLinkDto(t, href) else null
                }
                .distinctBy { it.url }
                .take(20)
        return WebFetchPageResult(
            url = url,
            finalUrl = url,
            statusCode = 200,
            contentType = "text/html",
            title = title,
            markdown = text,
            links = links,
        )
    }

    private fun normalizeFetchUrl(raw: String): String {
        val ghBlob = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""")
        val m = ghBlob.find(raw) ?: return raw
        return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
    }

    private fun validateFetchUrl(url: String, allowPrivateNetwork: Boolean): String? {
        if (!BrowserUrlPolicy.isAllowedNavigation(url) || url.equals("about:blank", ignoreCase = true)) {
            return "Blocked URL scheme (only public http:// and https:// supported)"
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return "Malformed URL"
        val host = uri.host?.lowercase(Locale.US) ?: return "Missing host"
        if (host == "metadata.google.internal" || host.startsWith("169.254.")) {
            return "Blocked cloud metadata address ($host)"
        }
        if (!allowPrivateNetwork && BrowserNavigationGuard.isLoopbackOrPrivateHost(host)) {
            return "Blocked private/loopback network fetch ($host)"
        }
        return null
    }

    private fun buildUrlWithParams(base: String, params: Map<String, String>): String {
        val sep = if ('?' in base) "&" else "?"
        val encoded =
            params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
            }
        return "$base$sep$encoded"
    }

    private fun unwrapDuckUrl(raw: String): String {
        val norm = if (raw.startsWith("//")) "https:$raw" else raw
        val m = Regex("""[?&]uddg=([^&]+)""").find(norm) ?: return norm
        return runCatching { URLDecoder.decode(m.groupValues[1], StandardCharsets.UTF_8.name()) }.getOrDefault(norm)
    }

    private fun normalizeCanonicalUrlFallback(raw: String): String? {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = (uri.path ?: "/").let { if (it.length > 1) it.trimEnd('/') else it }
        return "$scheme://$host$port$path"
    }

    private class UpstreamHttpException(val code: Int, message: String) : RuntimeException(message)

    private data class MutableFusedHit(
        val title: String,
        val url: String,
        val canonicalUrl: String,
        var snippet: String?,
        val engines: MutableList<String>,
        var score: Double,
    )

    companion object {
        const val APP_USER_AGENT = "BotixStudio/2.2 (research-agent; https://algospider.dev)"
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; SM-S931W) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
    }
}
