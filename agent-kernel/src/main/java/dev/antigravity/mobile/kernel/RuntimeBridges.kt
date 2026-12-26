package dev.antigravity.mobile.kernel

import dev.antigravity.mobile.browser.BrowserSessionController
import dev.antigravity.mobile.browser.BrowserUiState
import dev.antigravity.mobile.llm.models.Tool
import dev.antigravity.mobile.mcp.DynamicMcpClient
import dev.antigravity.mobile.mcp.McpDiscoveredTool
import dev.antigravity.mobile.terminal.runtime.BackgroundServerInfo
import dev.antigravity.mobile.terminal.runtime.ShellMode
import dev.antigravity.mobile.terminal.runtime.ShellResult
import dev.antigravity.mobile.terminal.runtime.TerminalRuntime
import java.io.File

interface ShellBridge {
    val preferredMode: ShellMode
    val backgroundServers: List<BackgroundServerInfo>

    fun getRecentTranscript(lines: Int): String

    suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult

    suspend fun execute(
        command: String,
        workDir: File,
        timeoutSeconds: Long,
        preferUbuntu: Boolean? = null,
        onOutputLine: (suspend (String) -> Unit)? = null,
    ): ShellResult = execute(command, workDir, timeoutSeconds)

    suspend fun startBackgroundServer(name: String, command: String, workDir: File): BackgroundServerInfo

    suspend fun startBackgroundServer(
        name: String,
        command: String,
        workDir: File,
        preferUbuntu: Boolean? = null,
    ): BackgroundServerInfo = startBackgroundServer(name, command, workDir)

    fun stopBackgroundServer(id: String)
}

interface BrowserBridge {
    val state: BrowserUiState

    fun ensurePreviewStarted(): String

    suspend fun agentNavigate(url: String): String

    suspend fun agentEvaluateJs(script: String, statusLabel: String): String
}

interface McpBridge {
    fun getDiscoveredTools(): List<McpDiscoveredTool>

    fun buildLlmTools(): List<Tool>
}

fun TerminalRuntime.asShellBridge(): ShellBridge =
    object : ShellBridge {
        override val preferredMode: ShellMode
            get() = this@asShellBridge.preferredMode.value

        override val backgroundServers: List<BackgroundServerInfo>
            get() = this@asShellBridge.backgroundServers.value

        override fun getRecentTranscript(lines: Int): String = this@asShellBridge.getRecentTranscript(lines)

        override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
            this@asShellBridge.execute(command, workDir, timeoutSeconds)

        override suspend fun execute(
            command: String,
            workDir: File,
            timeoutSeconds: Long,
            preferUbuntu: Boolean?,
            onOutputLine: (suspend (String) -> Unit)?,
        ): ShellResult = this@asShellBridge.execute(command, workDir, timeoutSeconds, preferUbuntu, onOutputLine)

        override suspend fun startBackgroundServer(name: String, command: String, workDir: File): BackgroundServerInfo =
            this@asShellBridge.startBackgroundServer(name, command, workDir)

        override suspend fun startBackgroundServer(
            name: String,
            command: String,
            workDir: File,
            preferUbuntu: Boolean?,
        ): BackgroundServerInfo = this@asShellBridge.startBackgroundServer(name, command, workDir, preferUbuntu)

        override fun stopBackgroundServer(id: String) {
            this@asShellBridge.stopBackgroundServer(id)
        }
    }

fun BrowserSessionController.asBrowserBridge(): BrowserBridge =
    object : BrowserBridge {
        override val state: BrowserUiState
            get() = this@asBrowserBridge.state.value

        override fun ensurePreviewStarted(): String = this@asBrowserBridge.previewServer.ensureStarted()

        override suspend fun agentNavigate(url: String): String = this@asBrowserBridge.agentNavigate(url)

        override suspend fun agentEvaluateJs(script: String, statusLabel: String): String =
            this@asBrowserBridge.agentEvaluateJs(script, statusLabel)
    }

fun DynamicMcpClient.asMcpBridge(): McpBridge =
    object : McpBridge {
        override fun getDiscoveredTools(): List<McpDiscoveredTool> = this@asMcpBridge.getDiscoveredTools()

        override fun buildLlmTools(): List<Tool> = this@asMcpBridge.buildLlmTools()
    }
