package dev.algospider.agent.browser

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

class BrowserUrlPolicyTest {

    @Test
    fun normalizeUserInput_handlesLocalhostExternalAndBlank() {
        assertThat(BrowserUrlPolicy.normalizeUserInput("")).isEqualTo("about:blank")
        assertThat(BrowserUrlPolicy.normalizeUserInput("  about:blank ")).isEqualTo("about:blank")
        assertThat(BrowserUrlPolicy.normalizeUserInput("localhost:3000")).isEqualTo("http://localhost:3000")
        assertThat(BrowserUrlPolicy.normalizeUserInput("127.0.0.1:8080/app")).isEqualTo("http://127.0.0.1:8080/app")
        assertThat(BrowserUrlPolicy.normalizeUserInput("example.com/docs")).isEqualTo("https://example.com/docs")
    }

    @Test
    fun isAllowedNavigation_blocksUnsafeSchemes() {
        assertThat(BrowserUrlPolicy.isAllowedNavigation("http://127.0.0.1:8080/")).isTrue()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("https://developer.android.com")).isTrue()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("about:blank")).isTrue()

        assertThat(BrowserUrlPolicy.isAllowedNavigation("javascript:alert(1)")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("file:///etc/passwd")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("content://settings/secure")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("data:text/html,<h1>x</h1>")).isFalse()
    }

    @Test
    fun navigationGuard_blocksExternalPagesTargetingLoopbackOrPrivateLan() {
        assertThat(
                BrowserNavigationGuard.shouldBlockSubresourceRequest(
                    pageUrl = "https://untrusted.example.com/app",
                    requestUrl = "http://127.0.0.1:8080/api/secret",
                )
            )
            .isTrue()
        assertThat(
                BrowserNavigationGuard.shouldBlockSubresourceRequest(
                    pageUrl = "https://untrusted.example.com/app",
                    requestUrl = "http://192.168.1.10/admin",
                )
            )
            .isTrue()
        assertThat(
                BrowserNavigationGuard.shouldBlockSubresourceRequest(
                    pageUrl = "http://127.0.0.1:3000/",
                    requestUrl = "http://localhost:8080/api/items",
                )
            )
            .isFalse()
        assertThat(
                BrowserNavigationGuard.shouldBlockSubresourceRequest(
                    pageUrl = "https://example.com/",
                    requestUrl = "file:///etc/passwd",
                )
            )
            .isTrue()
    }

    @Test
    fun consoleRecorder_redactsSecretsAndFiltersNetworkErrors() {
        val recorder = BrowserConsoleRecorder()
        recorder.appendConsole("INFO", "Authorization: Bearer super_secret_token_123", "app.js", 10)
        recorder.recordNetworkFailure("GET", "https://api.example.com/v1?token=abc123&ok=1", 502, "Bad Gateway")

        val logs = recorder.consoleLogs.value
        assertThat(logs).hasSize(1)
        assertThat(logs.first().message).doesNotContain("super_secret_token_123")
        assertThat(logs.first().message).contains("<REDACTED>")

        val net = recorder.formatNetworkLogs(errorsOnly = true)
        assertThat(net).contains("GET 502")
        assertThat(net).doesNotContain("abc123")
        assertThat(net).contains("<REDACTED>")
    }

    @Test
    fun domBridge_diffsSnapshotsViaLcsAndEscapesSelectors() {
        val before = "URL: http://localhost:3000\nheading 'Title'\nbutton [e1] 'Submit'"
        val after = "URL: http://localhost:3000\nheading 'Title'\n+ alert 'Saved!'\nbutton [e1] 'Submit'"
        val diff = BrowserDomBridge.diffSnapshots(before, after)
        assertThat(diff).contains("+ + alert 'Saved!'")

        val clickJs = BrowserDomBridge.buildClickScript("button[name=\"ok's\"]")
        assertThat(clickJs).contains("\\\"ok's\\\"")
    }

    @Test
    fun workspacePreviewServer_servesFilesBlocksTraversalAndSiblingPrefixEscape() {
        val parent = java.nio.file.Files.createTempDirectory("preview_root_parent").toFile()
        val dir = java.io.File(parent, "ws").apply { mkdirs() }
        val sibling = java.io.File(parent, "ws_secret").apply { mkdirs() }
        val server = WorkspacePreviewServer { dir }
        try {
            java.io.File(dir, "hello.html").writeText("<h1>hi</h1>")
            java.io.File(sibling, "leak.txt").writeText("TOP_SECRET")
            val url = server.ensureStarted()

            val okConn = java.net.URL("${url}hello.html").openConnection() as java.net.HttpURLConnection
            assertThat(okConn.responseCode).isEqualTo(200)
            assertThat(okConn.getHeaderField("Cache-Control")).isEqualTo("no-store")
            assertThat(okConn.inputStream.bufferedReader().readText()).contains("<h1>hi</h1>")
            okConn.disconnect()

            val traversalConn =
                java.net.URL("${url}../ws_secret/leak.txt").openConnection() as java.net.HttpURLConnection
            assertThat(traversalConn.responseCode).isEqualTo(403)
            traversalConn.disconnect()

            val missingConn = java.net.URL("${url}index.html").openConnection() as java.net.HttpURLConnection
            assertThat(missingConn.responseCode).isEqualTo(404)
            val errHtml = missingConn.errorStream.bufferedReader().readText()
            assertThat(errHtml).contains("#0e1117")
            assertThat(errHtml).contains("404 Not Found: index.html")
            missingConn.disconnect()
        } finally {
            server.stop()
            parent.deleteRecursively()
        }
    }

    @Test
    fun omnibox_routesUrlsVersusSearchQueriesAcrossEngines() {
        val searchDest = BrowserUrlPolicy.resolveOmniboxInput("rust readability parser", SearchEnginePreset.GITHUB)
        assertThat(searchDest).isInstanceOf(OmniboxDestination.SearchQuery::class.java)
        val q = searchDest as OmniboxDestination.SearchQuery
        assertThat(q.query).isEqualTo("rust readability parser")
        assertThat(q.searchUrl).contains("https://github.com/search?q=rust+readability+parser")

        val searxUrl = SearchEnginePreset.SEARXNG.buildSearchUrl("llm agents", "https://searx.local:8080/")
        assertThat(searxUrl).isEqualTo("https://searx.local:8080/search?q=llm+agents")

        val domainDest = BrowserUrlPolicy.resolveOmniboxInput("docs.rs/dom_smoothie", SearchEnginePreset.MULTI)
        assertThat(domainDest).isEqualTo(OmniboxDestination.Url("https://docs.rs/dom_smoothie"))

        val localDest = BrowserUrlPolicy.resolveOmniboxInput("localhost:5173/app", SearchEnginePreset.MULTI)
        assertThat(localDest).isEqualTo(OmniboxDestination.Url("http://localhost:5173/app"))
    }

    @Test
    fun webResearchEngine_fusesEnginesStripsBoilerplateAndEnforcesSsrfAndCooldowns() = runBlocking {
        var braveHitsRequested = 0
        val mockClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    val (code, contentType, body) =
                        when {
                            url.contains("html.duckduckgo.com") ->
                                Triple(
                                    200,
                                    "text/html",
                                    """
                                    <div class="result">
                                        <a class="result__a" href="/l/?uddg=https%3A%2F%2Fdocs.rs%2Fdom_smoothie%3Futm_source%3Dddg">dom_smoothie - Docs.rs</a>
                                        <a class="result__snippet">Readability extractor for Rust.</a>
                                    </div>
                                    """
                                        .trimIndent(),
                                )
                            url.contains("www.bing.com") ->
                                Triple(
                                    200,
                                    "text/html",
                                    """
                                    <li class="b_algo">
                                        <h2><a href="https://docs.rs/dom_smoothie/index.html#main">dom_smoothie documentation</a></h2>
                                        <div class="b_caption"><p>Detailed Rust HTML readability documentation and usage.</p></div>
                                    </li>
                                    """
                                        .trimIndent(),
                                )
                            url.contains("en.wikipedia.org") ->
                                Triple(
                                    200,
                                    "application/json",
                                    """{"query":{"search":[{"title":"Readability","snippet":"Readable <b>content</b> extraction"}]}}""",
                                )
                            url.contains("api.github.com") ->
                                Triple(
                                    200,
                                    "application/json",
                                    """{"items":[{"full_name":"niklak/dom_smoothie","html_url":"https://github.com/niklak/dom_smoothie","description":"Rust readability","stargazers_count":420,"language":"Rust"}]}""",
                                )
                            url.contains("api.stackexchange.com") -> Triple(200, "application/json", """{"items":[]}""")
                            url.contains("search.brave.com") -> {
                                braveHitsRequested++
                                Triple(429, "text/html", "Too Many Requests")
                            }
                            url.contains("raw.githubusercontent.com") ->
                                Triple(200, "text/plain", "fun fromRaw() = 1\n")
                            url.contains("docs.rs/dom_smoothie") ->
                                Triple(
                                    200,
                                    "text/html",
                                    """
                                    <html>
                                      <head><title>dom_smoothie - Docs.rs</title></head>
                                      <body>
                                        <nav><a href="/about">About</a></nav>
                                        <article>
                                          <h1>dom_smoothie Crate</h1>
                                          <p>Pure-Rust Mozilla Readability extraction compiled safely to Android arm64 and host JVM without any C dependencies. Strips navigation bars and converts structured HTML to Markdown cleanly.</p>
                                          <p>See the <a href="/guide">Reader Guide</a> for options.</p>
                                        </article>
                                        <footer>Footer boilerplate</footer>
                                      </body>
                                    </html>
                                    """
                                        .trimIndent(),
                                )
                            else -> Triple(404, "text/plain", "Not found")
                        }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code == 200) "OK" else "Error")
                        .header("Content-Type", contentType)
                        .body(body.toResponseBody(contentType.toMediaType()))
                        .build()
                }
                .build()

        val engine = WebResearchEngine(httpClient = mockClient)

        // 1. Multi-engine search & RRF ranking across DDG + Bing + Wikipedia + GitHub
        val dossier = engine.researchTopic("dom_smoothie", SearchEnginePreset.MULTI, fetchTopK = 2)
        assertThat(dossier.searchReport.hits).isNotEmpty()
        assertThat(dossier.searchReport.hits.first().canonicalUrl).isEqualTo("https://docs.rs/dom_smoothie")
        assertThat(dossier.searchReport.hits.first().engines).containsAtLeast("duckduckgo", "bing")
        assertThat(dossier.pages).isNotEmpty()
        assertThat(dossier.pages.first().markdown).contains("Mozilla Readability extraction")
        assertThat(dossier.pages.first().markdown).contains("[Reader Guide](https://docs.rs/guide)")
        assertThat(dossier.pages.first().markdown).doesNotContain("Footer boilerplate")

        // 2. GitHub blob -> raw conversion & SSRF blocking
        val rawGh = engine.fetchAndExtract("https://github.com/org/repo/blob/main/Demo.kt")
        assertThat(rawGh.finalUrl).isEqualTo("https://raw.githubusercontent.com/org/repo/main/Demo.kt")
        assertThat(rawGh.markdown).contains("fun fromRaw()")

        val blockedMetadata = engine.fetchAndExtract("http://169.254.169.254/latest/meta-data/")
        assertThat(blockedMetadata.isError).isTrue()
        assertThat(blockedMetadata.error).contains("Blocked")

        // 3. HTTP 429 puts engine into cooldown so second immediate call short-circuits
        val firstBrave = engine.search("test", SearchEnginePreset.BRAVE, bypassCache = true)
        assertThat(firstBrave.engineStatuses.first().ok).isFalse()
        val secondBrave = engine.search("test 2", SearchEnginePreset.BRAVE, bypassCache = true)
        assertThat(secondBrave.engineStatuses.first().skippedCooldown).isTrue()
        assertThat(braveHitsRequested).isEqualTo(1)
    }
}
