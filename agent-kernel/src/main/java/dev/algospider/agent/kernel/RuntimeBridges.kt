package dev.algospider.agent.kernel

import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.mcp.McpDiscoveredPrompt
import dev.algospider.agent.mcp.McpDiscoveredResource
import dev.algospider.agent.mcp.McpDiscoveredTool
import dev.algospider.agent.terminal.runtime.BackgroundServerInfo
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.ShellResult
import dev.algospider.agent.terminal.runtime.TerminalRuntime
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

    suspend fun agentSnapshot(
        maxChars: Int = 18_000,
        includeBoxes: Boolean = false,
        diffIfSameUrl: Boolean = true,
    ): String =
        agentEvaluateJs(
            "(() => JSON.stringify({ url: location.href, title: document.title, text: (document.body?.innerText || '').slice(0,2500) }))()",
            "Inspecting page",
        )

    suspend fun agentClick(target: String): String =
        agentEvaluateJs(dev.algospider.agent.browser.BrowserDomBridge.buildClickScript(target), "Clicking $target")

    suspend fun agentType(target: String, text: String, submitEnter: Boolean = false): String =
        agentEvaluateJs(
            dev.algospider.agent.browser.BrowserDomBridge.buildTypeScript(target, text, submitEnter),
            "Typing into $target",
        )

    suspend fun agentWaitFor(
        text: String? = null,
        textGone: String? = null,
        selector: String? = null,
        timeoutMs: Long = 10_000L,
        waitDomStable: Boolean = false,
    ): String = "Wait unsupported on stub bridge"

    suspend fun agentCaptureScreenshotBase64(maxWidthPx: Int = 1080): Pair<String, String>? = null

    suspend fun agentExtractReadableMarkdown(maxChars: Int = 20_000): String =
        agentEvaluateJs(
            "(() => document.body ? document.body.innerText.slice(0, $maxChars) : '')()",
            "Extracting readable page text",
        )

    suspend fun agentRenderHtmlForUrl(url: String): String? {
        val nav = agentNavigate(url)
        if (nav.startsWith("PAUSED:") || nav.startsWith("error:")) return null
        val raw =
            agentEvaluateJs(
                "(() => document.documentElement ? document.documentElement.outerHTML : '')()",
                "Reading rendered DOM",
            )
        if (raw.startsWith("PAUSED:") || raw.startsWith("error:") || raw == "null") return null
        return runCatching { org.json.JSONObject("{\"v\":$raw}").getString("v") }.getOrDefault(raw)
    }

    fun formatNetworkLogs(errorsOnly: Boolean = true, limit: Int = 40): String = "No failed network requests recorded."

    fun releaseAgentControl() {}
}

interface McpBridge {
    fun getDiscoveredTools(): List<McpDiscoveredTool>

    fun buildLlmTools(): List<Tool>

    fun getDiscoveredResources(): List<McpDiscoveredResource> = emptyList()

    fun getDiscoveredPrompts(): List<McpDiscoveredPrompt> = emptyList()

    fun getServerInstructions(): Map<String, String> = emptyMap()

    suspend fun readResource(serverId: String, uri: String): Result<String> =
        Result.failure(UnsupportedOperationException("MCP resource read unavailable"))

    suspend fun getPrompt(
        serverId: String,
        promptName: String,
        arguments: Map<String, String> = emptyMap(),
    ): Result<String> = Result.failure(UnsupportedOperationException("MCP prompt lookup unavailable"))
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

        override suspend fun agentSnapshot(maxChars: Int, includeBoxes: Boolean, diffIfSameUrl: Boolean): String =
            this@asBrowserBridge.agentSnapshot(maxChars, includeBoxes, diffIfSameUrl)

        override suspend fun agentClick(target: String): String = this@asBrowserBridge.agentClick(target)

        override suspend fun agentType(target: String, text: String, submitEnter: Boolean): String =
            this@asBrowserBridge.agentType(target, text, submitEnter)

        override suspend fun agentWaitFor(
            text: String?,
            textGone: String?,
            selector: String?,
            timeoutMs: Long,
            waitDomStable: Boolean,
        ): String = this@asBrowserBridge.agentWaitFor(text, textGone, selector, timeoutMs, waitDomStable)

        override suspend fun agentCaptureScreenshotBase64(maxWidthPx: Int): Pair<String, String>? =
            this@asBrowserBridge.agentCaptureScreenshotBase64(maxWidthPx)

        override suspend fun agentExtractReadableMarkdown(maxChars: Int): String =
            this@asBrowserBridge.agentExtractReadableMarkdown(maxChars)

        override suspend fun agentRenderHtmlForUrl(url: String): String? =
            this@asBrowserBridge.agentRenderHtmlForUrl(url)

        override fun formatNetworkLogs(errorsOnly: Boolean, limit: Int): String =
            this@asBrowserBridge.formatNetworkLogs(errorsOnly, limit)

        override fun releaseAgentControl() {
            this@asBrowserBridge.releaseAgentControl()
        }
    }

fun DynamicMcpClient.asMcpBridge(): McpBridge =
    object : McpBridge {
        override fun getDiscoveredTools(): List<McpDiscoveredTool> = this@asMcpBridge.getDiscoveredTools()

        override fun buildLlmTools(): List<Tool> = this@asMcpBridge.buildLlmTools()

        override fun getDiscoveredResources(): List<McpDiscoveredResource> = this@asMcpBridge.getDiscoveredResources()

        override fun getDiscoveredPrompts(): List<McpDiscoveredPrompt> = this@asMcpBridge.getDiscoveredPrompts()

        override fun getServerInstructions(): Map<String, String> = this@asMcpBridge.getServerInstructions()

        override suspend fun readResource(serverId: String, uri: String): Result<String> =
            this@asMcpBridge.readResource(serverId, uri)

        override suspend fun getPrompt(
            serverId: String,
            promptName: String,
            arguments: Map<String, String>,
        ): Result<String> = this@asMcpBridge.getPrompt(serverId, promptName, arguments)
    }
