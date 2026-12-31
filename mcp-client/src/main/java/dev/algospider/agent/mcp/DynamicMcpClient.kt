@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.mcp

import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessagePart
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    STDIO,
}

@Serializable data class McpHeader(val name: String, val value: String)

@Serializable
data class McpServerProfile(
    val id: String,
    val name: String,
    val url: String = "",
    val transport: McpTransportKind = McpTransportKind.STREAMABLE_HTTP,
    val headers: List<McpHeader> = emptyList(),
    val enabled: Boolean = true,
    val requireApproval: Boolean = true,
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)

@Serializable
data class McpToolHints(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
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
    val hints: McpToolHints = McpToolHints(),
)

@Serializable
data class McpDiscoveredResource(
    val serverId: String,
    val serverName: String,
    val uri: String,
    val name: String,
    val title: String? = null,
    val description: String = "",
    val mimeType: String? = null,
)

@Serializable
data class McpDiscoveredPromptArg(val name: String, val description: String = "", val required: Boolean = false)

@Serializable
data class McpDiscoveredPrompt(
    val serverId: String,
    val serverName: String,
    val name: String,
    val title: String? = null,
    val description: String = "",
    val arguments: List<McpDiscoveredPromptArg> = emptyList(),
) {
    val slashCommand: String
        get() {
            val srv = serverName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "mcp" }
            val cmd = name.lowercase().replace(Regex("[^a-z0-9_:-]+"), "_").trim('_')
            return "/mcp:$srv:$cmd"
        }
}

enum class McpConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    ERROR,
}

data class McpServerStatus(
    val state: McpConnectionState = McpConnectionState.IDLE,
    val toolCount: Int = 0,
    val resourceCount: Int = 0,
    val promptCount: Int = 0,
    val error: String? = null,
)

class DynamicMcpClient(
    private val httpClient: OkHttpClient,
    cacheDir: File? = null,
    private val stdioProcessLauncher: ((command: String, args: List<String>, env: Map<String, String>) -> Process)? =
        null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val catalogCache = McpToolCatalogCache(cacheDir, json)
    private val reconnectCoordinator = McpReconnectCoordinator(scope)
    private val sessions = ConcurrentHashMap<String, McpConnectionSession>()
    private val desiredProfiles = ConcurrentHashMap<String, McpServerProfile>()

    private val serverInstructions = ConcurrentHashMap<String, String>()
    private val discoveredTools = ConcurrentHashMap<String, List<McpDiscoveredTool>>()
    private val discoveredResources = ConcurrentHashMap<String, List<McpDiscoveredResource>>()
    private val discoveredPrompts = ConcurrentHashMap<String, List<McpDiscoveredPrompt>>()

    private val _statuses = MutableStateFlow<Map<String, McpServerStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, McpServerStatus>> = _statuses.asStateFlow()

    fun syncServers(profiles: List<McpServerProfile>) {
        val enabledById = profiles.filter { it.enabled }.associateBy { it.id }
        desiredProfiles.keys
            .filter { it !in enabledById }
            .forEach { removedId ->
                desiredProfiles.remove(removedId)
                reconnectCoordinator.cancel(removedId)
                scope.launch { disconnect(removedId) }
            }
        enabledById.values.forEach { profile ->
            desiredProfiles[profile.id] = profile
            val existing = sessions[profile.id]
            if (existing == null || !existing.matchesConfig(profile)) {
                scope.launch { connect(profile) }
            }
        }
    }

    suspend fun connect(profile: McpServerProfile) =
        withContext(Dispatchers.IO) {
            desiredProfiles[profile.id] = profile
            reconnectCoordinator.cancel(profile.id)
            updateStatus(profile.id, McpServerStatus(McpConnectionState.CONNECTING))
            val session = getOrCreateSession(profile.id)
            session.restoreFromCache(profile)
            val result = runCatching { session.connect(profile) }
            if (result.isFailure) {
                val err = result.exceptionOrNull()!!
                if (err is CancellationException) throw err
                updateStatus(
                    profile.id,
                    McpServerStatus(
                        McpConnectionState.ERROR,
                        toolCount = discoveredTools[profile.id]?.size ?: 0,
                        resourceCount = discoveredResources[profile.id]?.size ?: 0,
                        promptCount = discoveredPrompts[profile.id]?.size ?: 0,
                        error = err.message ?: "Connection failed",
                    ),
                )
                scheduleReconnectInternal(profile, coldStart = true)
            }
        }

    suspend fun disconnect(serverId: String) =
        withContext(Dispatchers.IO) {
            reconnectCoordinator.cancel(serverId)
            sessions.remove(serverId)?.disconnect()
            serverInstructions.remove(serverId)
            discoveredTools.remove(serverId)
            discoveredResources.remove(serverId)
            discoveredPrompts.remove(serverId)
            updateStatus(serverId, McpServerStatus(McpConnectionState.IDLE))
        }

    fun shutdown() {
        reconnectCoordinator.shutdown()
        desiredProfiles.clear()
        sessions.keys.toList().forEach { id -> sessions.remove(id)?.let { s -> scope.launch { s.disconnect() } } }
        scope.cancel()
    }

    fun getDiscoveredTools(): List<McpDiscoveredTool> = discoveredTools.values.flatten().sortedBy { it.exposedName }

    fun getDiscoveredResources(): List<McpDiscoveredResource> =
        discoveredResources.values.flatten().sortedWith(compareBy({ it.serverName }, { it.uri }))

    fun getDiscoveredPrompts(): List<McpDiscoveredPrompt> =
        discoveredPrompts.values.flatten().sortedWith(compareBy({ it.serverName }, { it.name }))

    fun getServerInstructions(): Map<String, String> = serverInstructions.toMap()

    suspend fun readResource(serverId: String, uri: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val session = sessions[serverId] ?: error("MCP server '$serverId' is disconnected")
                session.readResource(uri)
            }
        }

    suspend fun getPrompt(
        serverId: String,
        promptName: String,
        arguments: Map<String, String> = emptyMap(),
    ): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val session = sessions[serverId] ?: error("MCP server '$serverId' is disconnected")
                session.getPrompt(promptName, arguments)
            }
        }

    fun buildLlmTools(): List<Tool> =
        getDiscoveredTools().map { desc ->
            Tool(
                name = desc.exposedName,
                description = desc.description,
                needsApproval = desc.requireApproval,
                parameters = { InputSchema.Obj(properties = desc.schemaProperties, required = desc.required) },
                execute = { gsonElement ->
                    val session =
                        sessions[desc.serverId]
                            ?: return@Tool listOf(UIMessagePart.Text("MCP server '${desc.serverName}' is disconnected"))
                    val parsed =
                        runCatching {
                                json.parseToJsonElement(gsonElement.toString()) as? JsonObject ?: JsonObject(emptyMap())
                            }
                            .getOrDefault(JsonObject(emptyMap()))
                    val argsObj = McpRiskClassifier.canonicalizeJson(parsed) as? JsonObject ?: parsed
                    val normalized = session.callTool(desc, argsObj)
                    normalized.toUiMessageParts()
                },
            )
        }

    private fun getOrCreateSession(serverId: String): McpConnectionSession =
        sessions.computeIfAbsent(serverId) { id ->
            McpConnectionSession(
                serverId = id,
                baseHttpClient = httpClient,
                json = json,
                scope = scope,
                catalogCache = catalogCache,
                stdioProcessLauncher = stdioProcessLauncher,
                onCatalogUpdated = { snap, status ->
                    if (!snap.serverInstructions.isNullOrBlank()) {
                        serverInstructions[snap.serverId] = snap.serverInstructions
                    } else {
                        serverInstructions.remove(snap.serverId)
                    }
                    discoveredTools[snap.serverId] = snap.tools
                    discoveredResources[snap.serverId] = snap.resources
                    discoveredPrompts[snap.serverId] = snap.prompts
                    updateStatus(snap.serverId, status)
                },
                onConnectionLost = { lostId, lostProfile ->
                    if (desiredProfiles[lostId]?.enabled == true) {
                        scheduleReconnectInternal(lostProfile, coldStart = false)
                    }
                },
            )
        }

    private fun scheduleReconnectInternal(profile: McpServerProfile, coldStart: Boolean) {
        val gen = reconnectCoordinator.nextGeneration(profile.id)
        reconnectCoordinator.scheduleReconnect(
            serverId = profile.id,
            expectedGeneration = gen,
            coldStart = coldStart,
            isStillWanted = { desiredProfiles[profile.id]?.enabled == true },
            attemptConnect = {
                val desired = desiredProfiles[profile.id] ?: return@scheduleReconnect false
                val session = getOrCreateSession(profile.id)
                val res = runCatching { session.connect(desired) }
                if (res.isFailure) {
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    updateStatus(
                        profile.id,
                        McpServerStatus(
                            McpConnectionState.ERROR,
                            toolCount = discoveredTools[profile.id]?.size ?: 0,
                            error = err?.message ?: "Reconnect failed",
                        ),
                    )
                    false
                } else {
                    true
                }
            },
        )
    }

    private fun updateStatus(id: String, status: McpServerStatus) {
        _statuses.update { current -> current + (id to status) }
    }
}

private fun NormalizedMcpResult.toUiMessageParts(): List<UIMessagePart> {
    if (parts.isEmpty()) return listOf(UIMessagePart.Text(summaryText))
    val mapped =
        parts.map { part ->
            when (part) {
                is McpContentPart.Text -> UIMessagePart.Text(part.text)
                is McpContentPart.Media ->
                    when {
                        part.mimeType.startsWith("image/") ->
                            UIMessagePart.Image(url = "data:${part.mimeType};base64,${part.base64Data}")
                        part.mimeType.startsWith("audio/") ->
                            UIMessagePart.Audio(url = "data:${part.mimeType};base64,${part.base64Data}")
                        else -> UIMessagePart.Text("[MCP media ${part.mimeType}]")
                    }
                is McpContentPart.ResourceLink ->
                    UIMessagePart.Text(
                        "[MCP resource link: ${part.name} -> ${part.uri}${part.mimeType?.let { " ($it)" }.orEmpty()}]"
                    )
            }
        }
    return if (isError) {
        listOf(UIMessagePart.Text("MCP TOOL ERROR (isError=true):")) + mapped
    } else {
        mapped
    }
}
