@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.mcp

import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.llm.models.Tool
import dev.antigravity.mobile.llm.models.UIMessagePart
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

@Serializable
enum class McpTransportKind {
    SSE,
    STREAMABLE_HTTP,
}

@Serializable data class McpHeader(val name: String, val value: String)

@Serializable
data class McpServerProfile(
    val id: String,
    val name: String,
    val url: String,
    val transport: McpTransportKind = McpTransportKind.STREAMABLE_HTTP,
    val headers: List<McpHeader> = emptyList(),
    val enabled: Boolean = true,
    val requireApproval: Boolean = true,
)

@Serializable
data class McpDiscoveredTool(
    val serverId: String,
    val serverName: String,
    val remoteName: String,
    val exposedName: String,
    val description: String,
    val schemaProperties: JsonObject = JsonObject(emptyMap()),
    val required: List<String>? = null,
    val requireApproval: Boolean = true,
)

enum class McpConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    ERROR,
}

data class McpServerStatus(
    val state: McpConnectionState = McpConnectionState.IDLE,
    val toolCount: Int = 0,
    val error: String? = null,
)

class DynamicMcpClient(httpClient: OkHttpClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val ktorClient =
        HttpClient(OkHttp) {
            engine { preconfigured = httpClient }
            install(ContentNegotiation) { json(this@DynamicMcpClient.json) }
        }

    private val activeClients = ConcurrentHashMap<String, Client>()
    private val discoveredTools = ConcurrentHashMap<String, List<McpDiscoveredTool>>()

    private val _statuses = MutableStateFlow<Map<String, McpServerStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, McpServerStatus>> = _statuses.asStateFlow()

    fun syncServers(profiles: List<McpServerProfile>) {
        val enabledIds = profiles.filter { it.enabled }.map { it.id }.toSet()
        activeClients.keys.filter { it !in enabledIds }.forEach { removedId -> scope.launch { disconnect(removedId) } }
        profiles
            .filter { it.enabled }
            .forEach { profile ->
                if (!activeClients.containsKey(profile.id)) {
                    scope.launch { connect(profile) }
                }
            }
    }

    suspend fun connect(profile: McpServerProfile) =
        withContext(Dispatchers.IO) {
            updateStatus(profile.id, McpServerStatus(McpConnectionState.CONNECTING))
            runCatching {
                    disconnect(profile.id)
                    val transport =
                        when (profile.transport) {
                            McpTransportKind.SSE ->
                                SseClientTransport(
                                    urlString = profile.url,
                                    client = ktorClient,
                                    requestBuilder = {
                                        headers.appendAll(
                                            StringValues.build { profile.headers.forEach { append(it.name, it.value) } }
                                        )
                                    },
                                )
                            McpTransportKind.STREAMABLE_HTTP ->
                                StreamableHttpClientTransport(
                                    url = profile.url,
                                    client = ktorClient,
                                    requestBuilder = {
                                        headers.appendAll(
                                            StringValues.build { profile.headers.forEach { append(it.name, it.value) } }
                                        )
                                    },
                                )
                        }
                    val client = Client(clientInfo = Implementation(name = "AntigravityMobile", version = "2.0.0"))
                    client.connect(transport)
                    val listRes = client.listTools()
                    val slugServer =
                        profile.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "mcp" }
                    val tools =
                        listRes.tools.map { t ->
                            val cleanTool = t.name.lowercase().replace(Regex("[^a-z0-9_]+"), "_")
                            McpDiscoveredTool(
                                serverId = profile.id,
                                serverName = profile.name,
                                remoteName = t.name,
                                exposedName = "mcp_${slugServer}_${cleanTool}".take(60),
                                description = "[MCP ${profile.name}] ${t.description.orEmpty()}",
                                schemaProperties = t.inputSchema.properties ?: JsonObject(emptyMap()),
                                required = t.inputSchema.required,
                                requireApproval = profile.requireApproval,
                            )
                        }
                    activeClients[profile.id] = client
                    discoveredTools[profile.id] = tools
                    updateStatus(profile.id, McpServerStatus(McpConnectionState.CONNECTED, toolCount = tools.size))
                }
                .onFailure { err ->
                    updateStatus(
                        profile.id,
                        McpServerStatus(
                            McpConnectionState.ERROR,
                            toolCount = 0,
                            error = err.message ?: "Connection failed",
                        ),
                    )
                }
        }

    suspend fun disconnect(serverId: String) =
        withContext(Dispatchers.IO) {
            activeClients.remove(serverId)?.let { runCatching { it.close() } }
            discoveredTools.remove(serverId)
            updateStatus(serverId, McpServerStatus(McpConnectionState.IDLE))
        }

    fun getDiscoveredTools(): List<McpDiscoveredTool> = discoveredTools.values.flatten()

    fun buildLlmTools(): List<Tool> =
        getDiscoveredTools().map { desc ->
            Tool(
                name = desc.exposedName,
                description = desc.description,
                needsApproval = desc.requireApproval,
                parameters = { InputSchema.Obj(properties = desc.schemaProperties, required = desc.required) },
                execute = { gsonElement ->
                    val client =
                        activeClients[desc.serverId]
                            ?: return@Tool listOf(UIMessagePart.Text("MCP server '${desc.serverName}' is disconnected"))
                    val argsObj =
                        runCatching {
                                json.parseToJsonElement(gsonElement.toString()) as? JsonObject ?: JsonObject(emptyMap())
                            }
                            .getOrDefault(JsonObject(emptyMap()))
                    val res =
                        client.callTool(
                            request =
                                CallToolRequest(
                                    params = CallToolRequestParams(name = desc.remoteName, arguments = argsObj)
                                ),
                            options = RequestOptions(timeout = 90.seconds),
                        )
                    val parts =
                        res.content.map { content ->
                            when (content) {
                                is TextContent -> UIMessagePart.Text(content.text)
                                else -> UIMessagePart.Text(content.toString())
                            }
                        }
                    parts.ifEmpty { listOf(UIMessagePart.Text("MCP tool returned empty output")) }
                },
            )
        }

    private fun updateStatus(id: String, status: McpServerStatus) {
        _statuses.value = _statuses.value.toMutableMap().apply { put(id, status) }
    }
}
