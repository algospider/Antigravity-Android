@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListPromptsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.Notification
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/**
 * Per-server synchronized MCP session owning the active [Client], transport lifecycle, same-origin auth header
 * enforcement, `list_changed` refresh subscriptions, paginated catalog discovery, and multimodal `callTool` handling.
 */
internal class McpConnectionSession(
    val serverId: String,
    private val baseHttpClient: OkHttpClient,
    private val json: Json,
    private val scope: CoroutineScope,
    private val catalogCache: McpToolCatalogCache,
    private val stdioProcessLauncher: ((command: String, args: List<String>, env: Map<String, String>) -> Process)?,
    private val onCatalogUpdated: (McpServerCatalogSnapshot, McpServerStatus) -> Unit,
    private val onConnectionLost: (serverId: String, profile: McpServerProfile) -> Unit,
) {
    private val mutex = Mutex()

    @Volatile
    var currentProfile: McpServerProfile? = null
        private set

    @Volatile private var client: Client? = null
    @Volatile private var childProcess: Process? = null
    @Volatile private var ktorClient: HttpClient? = null
    @Volatile private var latestCatalog: McpServerCatalogSnapshot? = null

    fun hasActiveClient(): Boolean = client != null

    fun matchesConfig(profile: McpServerProfile): Boolean {
        val existing = currentProfile ?: return false
        return existing == profile && client != null
    }

    suspend fun restoreFromCache(profile: McpServerProfile): McpServerCatalogSnapshot? {
        val cached = catalogCache.readIfFresh(profile) ?: return null
        val snap =
            McpServerCatalogSnapshot(
                serverId = profile.id,
                serverInstructions = cached.serverInstructions,
                tools = cached.tools,
                resources = cached.resources,
                prompts = cached.prompts,
            )
        latestCatalog = snap
        onCatalogUpdated(
            snap,
            McpServerStatus(
                state = McpConnectionState.CONNECTING,
                toolCount = cached.tools.size,
                resourceCount = cached.resources.size,
                promptCount = cached.prompts.size,
            ),
        )
        return snap
    }

    suspend fun connect(profile: McpServerProfile): McpServerCatalogSnapshot =
        mutex.withLock {
            closeLocked()
            currentProfile = profile

            val expectedUri = runCatching { URI(profile.url) }.getOrNull()
            val dedicatedOkHttp =
                baseHttpClient
                    .newBuilder()
                    .readTimeout(0L, TimeUnit.MILLISECONDS)
                    .retryOnConnectionFailure(true)
                    .addNetworkInterceptor { chain ->
                        val req = chain.request()
                        // Enforce same-origin header scoping across redirects.
                        if (
                            expectedUri != null &&
                                !isSameOrigin(req.url.host, req.url.port, req.url.scheme, expectedUri)
                        ) {
                            val stripped = req.newBuilder()
                            profile.headers.forEach { h -> stripped.removeHeader(h.name) }
                            chain.proceed(stripped.build())
                        } else {
                            chain.proceed(req)
                        }
                    }
                    .build()

            val http =
                HttpClient(OkHttp) {
                    engine { preconfigured = dedicatedOkHttp }
                    install(ContentNegotiation) { json(this@McpConnectionSession.json) }
                }
            ktorClient = http

            val transport =
                when (profile.transport) {
                    McpTransportKind.SSE ->
                        SseClientTransport(
                            urlString = profile.url,
                            client = http,
                            requestBuilder = {
                                headers.appendAll(
                                    StringValues.build { profile.headers.forEach { append(it.name, it.value) } }
                                )
                            },
                        )
                    McpTransportKind.STREAMABLE_HTTP ->
                        StreamableHttpClientTransport(
                            url = profile.url,
                            client = http,
                            requestBuilder = {
                                headers.appendAll(
                                    StringValues.build { profile.headers.forEach { append(it.name, it.value) } }
                                )
                            },
                        )
                    McpTransportKind.STDIO -> {
                        val launcher =
                            stdioProcessLauncher
                                ?: error("STDIO transport requires a runtime launcher on this platform")
                        require(profile.command.isNotBlank()) { "STDIO MCP profile '${profile.name}' requires command" }
                        val proc = launcher(profile.command, profile.args, profile.env)
                        childProcess = proc
                        StdioClientTransport(
                            input = proc.inputStream.asSource().buffered(),
                            output = proc.outputStream.asSink().buffered(),
                            error = proc.errorStream.asSource().buffered(),
                        )
                    }
                }

            transport.onClose {
                val disconnectedProfile = currentProfile
                client = null
                if (disconnectedProfile != null && disconnectedProfile.enabled) {
                    onConnectionLost(profile.id, disconnectedProfile)
                }
            }

            val mcpClient =
                Client(
                    clientInfo = Implementation(name = "Botix", version = "2.2.0"),
                    options = ClientOptions(capabilities = ClientCapabilities()),
                )

            mcpClient.connect(transport)
            client = mcpClient
            registerListChangedHandlers(mcpClient, profile)

            val snap = discoverCatalog(mcpClient, profile)
            latestCatalog = snap
            catalogCache.write(
                profile,
                CachedMcpServerCatalog(
                    configHash = catalogCache.computeConfigHash(profile),
                    savedAtMs = System.currentTimeMillis(),
                    serverInstructions = snap.serverInstructions,
                    tools = snap.tools,
                    resources = snap.resources,
                    prompts = snap.prompts,
                ),
            )
            onCatalogUpdated(
                snap,
                McpServerStatus(
                    state = McpConnectionState.CONNECTED,
                    toolCount = snap.tools.size,
                    resourceCount = snap.resources.size,
                    promptCount = snap.prompts.size,
                ),
            )
            snap
        }

    suspend fun refreshCatalogIfConnected() {
        val snap =
            mutex.withLock {
                val c = client ?: return
                val p = currentProfile ?: return
                discoverCatalog(c, p)
            }
        latestCatalog = snap
        onCatalogUpdated(
            snap,
            McpServerStatus(
                state = McpConnectionState.CONNECTED,
                toolCount = snap.tools.size,
                resourceCount = snap.resources.size,
                promptCount = snap.prompts.size,
            ),
        )
    }

    suspend fun disconnect() {
        mutex.withLock {
            currentProfile = null
            closeLocked()
        }
    }

    suspend fun callTool(desc: McpDiscoveredTool, rawArgs: JsonObject): NormalizedMcpResult {
        val c =
            client
                ?: return NormalizedMcpResult(
                    isError = true,
                    parts = listOf(McpContentPart.Text("MCP server '${desc.serverName}' is disconnected")),
                    summaryText = "Disconnected",
                )
        val res =
            c.callTool(
                request = CallToolRequest(params = CallToolRequestParams(name = desc.remoteName, arguments = rawArgs)),
                options = RequestOptions(timeout = 90.seconds),
            )
        val parts =
            res.content.mapNotNull { block ->
                when (block) {
                    is TextContent ->
                        McpContentPart.Text(McpRiskClassifier.wrapUntrustedText(desc.serverName, block.text))
                    is ImageContent ->
                        if (McpRiskClassifier.isSupportedInlineMedia(block.mimeType)) {
                            McpContentPart.Media(mimeType = block.mimeType, base64Data = block.data)
                        } else {
                            McpContentPart.Text(
                                "[MCP image (${block.mimeType}, ${block.data.length} base64 chars) omitted — unsupported MIME]"
                            )
                        }
                    is AudioContent ->
                        if (McpRiskClassifier.isSupportedInlineMedia(block.mimeType)) {
                            McpContentPart.Media(mimeType = block.mimeType, base64Data = block.data)
                        } else {
                            McpContentPart.Text("[MCP audio (${block.mimeType}) omitted]")
                        }
                    is EmbeddedResource ->
                        when (val inner = block.resource) {
                            is TextResourceContents ->
                                McpContentPart.Text(McpRiskClassifier.wrapUntrustedText(desc.serverName, inner.text))
                            is BlobResourceContents ->
                                McpContentPart.Text(
                                    "[Embedded binary resource (${inner.mimeType ?: "application/octet-stream"}, ${inner.blob.length} base64 chars) at ${inner.uri}]"
                                )
                            else -> McpContentPart.Text(inner.toString())
                        }
                    is ResourceLink ->
                        McpContentPart.ResourceLink(uri = block.uri, name = block.name, mimeType = block.mimeType)
                    else -> McpContentPart.Text(block.toString())
                }
            }
        val finalParts = parts.ifEmpty { listOf(McpContentPart.Text("MCP tool returned empty output")) }
        val isErr = res.isError == true
        return NormalizedMcpResult(
            isError = isErr,
            parts = finalParts,
            summaryText = if (isErr) "Tool returned error" else "ok",
        )
    }

    suspend fun readResource(uri: String): String {
        val c = client ?: error("MCP server '$serverId' is disconnected")
        val p = currentProfile
        val res =
            c.readResource(
                request = ReadResourceRequest(ReadResourceRequestParams(uri = uri)),
                options = RequestOptions(timeout = 45.seconds),
            )
        if (res.contents.isEmpty()) return "(empty resource: $uri)"
        return res.contents.joinToString("\n\n") { item ->
            when (item) {
                is TextResourceContents -> McpRiskClassifier.wrapUntrustedText(p?.name ?: serverId, item.text)
                is BlobResourceContents ->
                    "[Binary blob (${item.mimeType ?: "application/octet-stream"}, ${item.blob.length} base64 chars) at ${item.uri}]"
                else -> item.toString()
            }
        }
    }

    suspend fun getPrompt(promptName: String, arguments: Map<String, String>): String {
        val c = client ?: error("MCP server '$serverId' is disconnected")
        val res =
            c.getPrompt(
                request = GetPromptRequest(GetPromptRequestParams(name = promptName, arguments = arguments)),
                options = RequestOptions(timeout = 45.seconds),
            )
        return buildString {
                res.description?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                res.messages.forEach { msg ->
                    val body =
                        when (val inner = msg.content) {
                            is TextContent -> inner.text
                            else -> inner.toString()
                        }
                    if (body.isNotBlank()) appendLine("[${msg.role.name.lowercase()}] $body")
                }
            }
            .trim()
    }

    private suspend fun discoverCatalog(mcpClient: Client, profile: McpServerProfile): McpServerCatalogSnapshot {
        val toolsRaw =
            McpPagination.collectPaginated("tools/list") { cursor ->
                val res = mcpClient.listTools(ListToolsRequest(PaginatedRequestParams(cursor = cursor)))
                McpPage(res.tools, res.nextCursor)
            }
        val tools =
            toolsRaw
                .mapNotNull { t ->
                    // Per-tool resilient decode so one malformed schema doesn't discard all server tools.
                    runCatching {
                            val ann = t.annotations
                            val hints =
                                McpToolHints(
                                    title = t.title ?: ann?.title,
                                    readOnlyHint = ann?.readOnlyHint,
                                    destructiveHint = ann?.destructiveHint,
                                    idempotentHint = ann?.idempotentHint,
                                    openWorldHint = ann?.openWorldHint,
                                )
                            McpDiscoveredTool(
                                serverId = profile.id,
                                serverName = profile.name,
                                remoteName = t.name,
                                exposedName = McpRiskClassifier.normalizeToolName(profile.name, t.name),
                                description = "[MCP ${profile.name}] ${t.description.orEmpty()}",
                                schemaProperties = t.inputSchema.properties ?: JsonObject(emptyMap()),
                                required = t.inputSchema.required,
                                requireApproval = McpRiskClassifier.requiresApproval(profile.requireApproval, hints),
                                hints = hints,
                            )
                        }
                        .getOrNull()
                }
                .sortedBy { it.exposedName }

        val caps = mcpClient.serverCapabilities
        val resources =
            if (caps?.resources != null) {
                runCatching {
                        McpPagination.collectPaginated("resources/list") { cursor ->
                                val res =
                                    mcpClient.listResources(
                                        ListResourcesRequest(PaginatedRequestParams(cursor = cursor))
                                    )
                                McpPage(res.resources, res.nextCursor)
                            }
                            .map { r ->
                                McpDiscoveredResource(
                                    serverId = profile.id,
                                    serverName = profile.name,
                                    uri = r.uri,
                                    name = r.name,
                                    title = r.title,
                                    description = r.description.orEmpty(),
                                    mimeType = r.mimeType,
                                )
                            }
                            .sortedBy { it.uri }
                    }
                    .getOrElse { e ->
                        if (e is CancellationException) throw e
                        emptyList()
                    }
            } else {
                emptyList()
            }

        val prompts =
            if (caps?.prompts != null) {
                runCatching {
                        McpPagination.collectPaginated("prompts/list") { cursor ->
                                val res =
                                    mcpClient.listPrompts(ListPromptsRequest(PaginatedRequestParams(cursor = cursor)))
                                McpPage(res.prompts, res.nextCursor)
                            }
                            .map { p ->
                                McpDiscoveredPrompt(
                                    serverId = profile.id,
                                    serverName = profile.name,
                                    name = p.name,
                                    title = p.title,
                                    description = p.description.orEmpty(),
                                    arguments =
                                        p.arguments.orEmpty().map { arg ->
                                            McpDiscoveredPromptArg(
                                                name = arg.name,
                                                description = arg.description.orEmpty(),
                                                required = arg.required == true,
                                            )
                                        },
                                )
                            }
                            .sortedBy { it.name }
                    }
                    .getOrElse { e ->
                        if (e is CancellationException) throw e
                        emptyList()
                    }
            } else {
                emptyList()
            }

        return McpServerCatalogSnapshot(
            serverId = profile.id,
            serverInstructions = mcpClient.serverInstructions?.takeIf { it.isNotBlank() },
            tools = tools,
            resources = resources,
            prompts = prompts,
        )
    }

    private fun registerListChangedHandlers(mcpClient: Client, profile: McpServerProfile) {
        val listChangedMethods =
            listOf(
                Method.Defined.NotificationsToolsListChanged,
                Method.Defined.NotificationsResourcesListChanged,
                Method.Defined.NotificationsPromptsListChanged,
            )
        listChangedMethods.forEach { method ->
            runCatching {
                mcpClient.setNotificationHandler<Notification>(method) { _ ->
                    val deferred = CompletableDeferred<Unit>()
                    scope.launch {
                        runCatching {
                            if (currentProfile?.id == profile.id) {
                                refreshCatalogIfConnected()
                            }
                        }
                        deferred.complete(Unit)
                    }
                    deferred
                }
            }
        }
    }

    private suspend fun closeLocked() {
        client?.let { runCatching { it.close() } }
        client = null
        childProcess?.let { proc -> runCatching { proc.destroyForcibly() } }
        childProcess = null
        ktorClient?.let { runCatching { it.close() } }
        ktorClient = null
        latestCatalog = null
    }

    private fun isSameOrigin(reqHost: String, reqPort: Int, reqScheme: String, expected: URI): Boolean {
        val expectedScheme = expected.scheme?.lowercase() ?: return false
        val expectedHost = expected.host?.lowercase() ?: return false
        val expectedPort =
            when {
                expected.port > 0 -> expected.port
                expectedScheme == "https" -> 443
                else -> 80
            }
        return reqScheme.lowercase() == expectedScheme && reqHost.lowercase() == expectedHost && reqPort == expectedPort
    }
}

internal data class McpServerCatalogSnapshot(
    val serverId: String,
    val serverInstructions: String?,
    val tools: List<McpDiscoveredTool>,
    val resources: List<McpDiscoveredResource>,
    val prompts: List<McpDiscoveredPrompt>,
)
