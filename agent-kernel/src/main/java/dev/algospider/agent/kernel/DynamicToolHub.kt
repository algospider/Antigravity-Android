package dev.algospider.agent.kernel

import com.google.gson.JsonParser
import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.tools.CoreToolRegistrar
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.FileEditResult
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File
import okhttp3.OkHttpClient

data class ToolMetadataPreview(
    val category: String,
    val summary: String,
    val diffPreview: String? = null,
    val addedLines: Int = 0,
    val removedLines: Int = 0,
)

/**
 * Workspace-mutation notification bridge & lightweight compatibility facade preserved for callers injecting runtime
 * bridges into [DynamicAgentKernel]. Authoritative tool schemas & execution live cleanly in
 * `dev.algospider.agent.kernel.tools.CoreToolRegistrar`.
 */
class DynamicToolHub(
    private val workspaceRootProvider: () -> File,
    private val shellBridge: ShellBridge,
    private val browserBridge: BrowserBridge,
    private val gitEngine: GitEngine,
    private val mcpBridge: McpBridge,
    val httpClient: OkHttpClient,
    val onWorkspaceMutated: () -> Unit = {},
) {
    constructor(
        workspaceRootProvider: () -> File,
        terminalRuntime: TerminalRuntime,
        browserController: BrowserSessionController,
        gitEngine: GitEngine,
        mcpClient: DynamicMcpClient,
        httpClient: OkHttpClient,
        onWorkspaceMutated: () -> Unit = {},
    ) : this(
        workspaceRootProvider = workspaceRootProvider,
        shellBridge = terminalRuntime.asShellBridge(),
        browserBridge = browserController.asBrowserBridge(),
        gitEngine = gitEngine,
        mcpBridge = mcpClient.asMcpBridge(),
        httpClient = httpClient,
        onWorkspaceMutated = onWorkspaceMutated,
    )

    interface Callbacks {
        fun onTaskBoardUpdated(title: String, tasks: List<TaskItem>)

        fun onArtifactPublished(kind: ArtifactKind, title: String, markdown: String): ArtifactRecord

        suspend fun onAskUser(question: String, options: List<String>): String

        suspend fun onSpawnSubagent(role: String, task: String, context: String): String
    }

    /** Builds provider tool schemas backed by the unified [CoreToolRegistrar] declarations. */
    fun buildTools(
        enabledGroups: Set<ToolCapabilityGroup>,
        policy: AutonomyPolicy,
        callbacks: Callbacks,
        includeOrchestration: Boolean = true,
    ): List<Tool> {
        val dummyRegistry = ToolRegistry()
        val mcpByServer =
            if (ToolCapabilityGroup.MCP in enabledGroups) {
                mcpBridge
                    .getDiscoveredTools()
                    .groupBy { it.serverName }
                    .entries
                    .map { (server, descriptors) ->
                        val all = mcpBridge.buildLlmTools()
                        server to all.filter { tool -> descriptors.any { it.exposedName == tool.name } }
                    }
            } else {
                emptyList()
            }
        val built =
            CoreToolRegistrar.buildDefaultRegistry(
                agentRegistry = AgentRegistry(workspaceRootProvider, null),
                executorFactory = { error("Use DynamicAgentKernel runtime for subagent delegation") },
                mcpServerToolsByServer = mcpByServer,
            )
        return built.toProviderTools(
            approvalMode = policy.toApprovalMode(),
            includeSubagentTool = includeOrchestration && ToolCapabilityGroup.SUBAGENTS in enabledGroups,
        )
    }

    fun inspectToolCall(toolName: String, inputJson: String): ToolMetadataPreview {
        val obj = runCatching { JsonParser.parseString(inputJson.ifBlank { "{}" }).asJsonObject }.getOrNull()
        val root = workspaceRootProvider()
        return when (toolName) {
            "write_file" -> {
                val path = (obj?.get("file_path") ?: obj?.get("path"))?.asString.orEmpty()
                val content = obj?.get("content")?.asString.orEmpty()
                val prepared: FileEditResult? = WorkspaceFiles.prepareWrite(root, path, content)
                ToolMetadataPreview(
                    category = "Edit File",
                    summary = "Write ${prepared?.relativePath ?: path}",
                    diffPreview = prepared?.diffPreview,
                    addedLines = prepared?.addedLines ?: 0,
                    removedLines = prepared?.removedLines ?: 0,
                )
            }
            "replace",
            "replace_in_file" -> {
                val path = (obj?.get("file_path") ?: obj?.get("path"))?.asString.orEmpty()
                val target = (obj?.get("old_string") ?: obj?.get("target"))?.asString.orEmpty()
                val replacement = (obj?.get("new_string") ?: obj?.get("replacement"))?.asString.orEmpty()
                val replaceAll = (obj?.get("allow_multiple") ?: obj?.get("replaceAll"))?.asBoolean ?: false
                val prepared = WorkspaceFiles.prepareReplace(root, path, target, replacement, replaceAll).getOrNull()
                ToolMetadataPreview(
                    category = "Patch File",
                    summary = "Patch ${prepared?.relativePath ?: path}",
                    diffPreview = prepared?.diffPreview,
                    addedLines = prepared?.addedLines ?: 0,
                    removedLines = prepared?.removedLines ?: 0,
                )
            }
            "delete_file" ->
                ToolMetadataPreview(
                    "Delete File",
                    "Delete ${(obj?.get("file_path") ?: obj?.get("path"))?.asString.orEmpty()}",
                )
            "read_file" ->
                ToolMetadataPreview(
                    "Read File",
                    "Read ${(obj?.get("file_path") ?: obj?.get("path"))?.asString.orEmpty()}",
                )
            "run_shell_command",
            "run_shell" -> ToolMetadataPreview("Terminal", "$ ${obj?.get("command")?.asString.orEmpty()}")
            "browser_open" -> ToolMetadataPreview("Browser", "Navigate to ${obj?.get("url")?.asString.orEmpty()}")
            "browser_inspect" -> ToolMetadataPreview("Browser", "Inspect DOM snapshot")
            "browser_read_article" -> ToolMetadataPreview("Browser", "Extract Reader Markdown")
            "browser_click" -> ToolMetadataPreview("Browser", "Click ${obj?.get("selector")?.asString.orEmpty()}")
            "browser_type" -> ToolMetadataPreview("Browser", "Type into ${obj?.get("selector")?.asString.orEmpty()}")
            "google_web_search" -> ToolMetadataPreview("Web Search", "Search: ${obj?.get("query")?.asString.orEmpty()}")
            "web_research" -> ToolMetadataPreview("Web Research", "Research: ${obj?.get("query")?.asString.orEmpty()}")
            "web_fetch" -> ToolMetadataPreview("Web Fetch", "Read ${obj?.get("prompt")?.asString.orEmpty().take(56)}")
            else -> ToolMetadataPreview("Tool", toolName)
        }
    }
}
