package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.ArtifactKind
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.intVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.mcp.McpToolHints
import java.util.UUID
import kotlinx.serialization.json.JsonObject

class BrowserOpenTool : DeclarativeTool {
    override val name = "browser_open"
    override val displayName = "Open Browser URL"
    override val kind = ToolKind.FETCH
    override val description = "Opens a workspace preview or HTTP URL inside the in-app WebView browser."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("url")) {
            strProp("url", "Target URL (use 'preview://' to open the local static workspace server).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawUrl = args.str("url").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserOpenTool.displayName
            override val kind = this@BrowserOpenTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Open $rawUrl"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val url = if (rawUrl == "preview://") context.browserBridge.ensurePreviewStarted() else rawUrl
                val status = context.browserBridge.agentNavigate(url)
                return ToolExecutionResult("Navigated to $url: $status", isError = isBrowserFailureOrPause(status))
            }
        }
    }
}

class BrowserInspectTool : DeclarativeTool {
    override val name = "browser_inspect"
    override val displayName = "Inspect Browser DOM"
    override val kind = ToolKind.READ
    override val description =
        "Captures a structured interactive snapshot (`[e1]`, `[e2]` refs + visible page text, password-redacted) and uses incremental LCS diffs on unchanged URLs."

    override fun schema(): InputSchema = schemaObj {
        boolProp("boxes", "Include bounding coordinates @(x,y,wxH) per element.")
        boolProp("full", "Force full snapshot instead of incremental LCS delta on same URL.")
        intProp("max_chars", "Maximum output characters (default 18000).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val boxes = args.boolVal("boxes") ?: false
        val full = args.boolVal("full") ?: false
        val maxChars = (args.intVal("max_chars") ?: 18_000).coerceIn(2_000, 48_000)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserInspectTool.displayName
            override val kind = this@BrowserInspectTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Inspect browser page"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val res =
                    context.browserBridge.agentSnapshot(
                        maxChars = maxChars,
                        includeBoxes = boxes,
                        diffIfSameUrl = !full,
                    )
                return ToolExecutionResult(
                    "<untrusted_context source=\"browser_dom\">\n$res\n</untrusted_context>",
                    isError = isBrowserFailureOrPause(res),
                )
            }
        }
    }
}

class BrowserClickTool : DeclarativeTool {
    override val name = "browser_click"
    override val displayName = "Browser Click"
    override val kind = ToolKind.FETCH
    override val description =
        "Clicks an interactive element by snapshot ref (`e1`), CSS selector, or visible button/link text in the embedded browser."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("selector")) {
            strProp("selector", "Snapshot ref (`e1`), CSS selector, or visible label text.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val selector = args.str("selector") ?: args.str("ref").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserClickTool.displayName
            override val kind = ToolKind.FETCH
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Click '$selector'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, ToolKind.FETCH)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val out = context.browserBridge.agentClick(selector)
                return ToolExecutionResult(out, isError = isBrowserFailureOrPause(out))
            }
        }
    }
}

class BrowserTypeTool : DeclarativeTool {
    override val name = "browser_type"
    override val displayName = "Browser Type"
    override val kind = ToolKind.FETCH
    override val description =
        "Types text into an input/textarea/contentEditable (compatible with React/Vue controlled inputs) by snapshot ref (`e1`) or CSS selector."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("selector", "text")) {
            strProp("selector", "Snapshot ref (`e1`) or CSS selector of input element.")
            strProp("text", "Text to fill.")
            boolProp("submit", "Press Enter / submit form after typing.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val selector = args.str("selector") ?: args.str("ref").orEmpty()
        val text = args.str("text").orEmpty()
        val submit = args.boolVal("submit") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserTypeTool.displayName
            override val kind = this@BrowserTypeTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Type into '$selector'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val out = context.browserBridge.agentType(selector, text, submit)
                return ToolExecutionResult(out, isError = isBrowserFailureOrPause(out))
            }
        }
    }
}

class BrowserScreenshotTool : DeclarativeTool {
    override val name = "browser_screenshot"
    override val displayName = "Browser Screenshot"
    override val kind = ToolKind.READ
    override val description =
        "Captures the currently rendered WebView viewport as an inline image for visual UI inspection."

    override fun schema(): InputSchema = schemaObj {
        intProp("max_width", "Optional max width in pixels (default 1080).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val maxWidth = (args.intVal("max_width") ?: 1080).coerceIn(360, 1440)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserScreenshotTool.displayName
            override val kind = this@BrowserScreenshotTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Capture viewport screenshot"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val captured =
                    context.browserBridge.agentCaptureScreenshotBase64(maxWidth)
                        ?: return ToolExecutionResult(
                            "Browser screenshot unavailable (paused or uninitialized).",
                            isError = true,
                        )
                val (b64, mime) = captured
                val state = context.browserBridge.state
                return ToolExecutionResult(
                    llmContent = "Captured viewport screenshot for ${state.currentUrl} (${state.title}) [$mime].",
                    mediaParts =
                        listOf(HistoryPart.InlineMedia(mimeType = mime, base64OrUri = "data:$mime;base64,$b64")),
                )
            }
        }
    }
}

class BrowserWaitTool : DeclarativeTool {
    override val name = "browser_wait"
    override val displayName = "Browser Wait"
    override val kind = ToolKind.READ
    override val description = "Waits for visible text, text disappearance, a CSS selector, or DOM stabilization."

    override fun schema(): InputSchema = schemaObj {
        strProp("text", "Text expected to appear on page.")
        strProp("text_gone", "Text expected to disappear (e.g. 'Loading...').")
        strProp("selector", "CSS selector expected to exist.")
        boolProp("wait_stable", "Also wait for HTML length to stabilize.")
        intProp("timeout_ms", "Timeout in milliseconds (default 10000, max 30000).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val text = args.str("text")
        val textGone = args.str("text_gone")
        val selector = args.str("selector")
        val waitStable = args.boolVal("wait_stable") ?: false
        val timeoutMs = (args.intVal("timeout_ms") ?: 10_000).toLong().coerceIn(250L, 30_000L)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserWaitTool.displayName
            override val kind = this@BrowserWaitTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Wait for browser condition"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val out = context.browserBridge.agentWaitFor(text, textGone, selector, timeoutMs, waitStable)
                return ToolExecutionResult(out, isError = isBrowserFailureOrPause(out))
            }
        }
    }
}

class BrowserNetworkLogsTool : DeclarativeTool {
    override val name = "browser_network_logs"
    override val displayName = "Browser Network Logs"
    override val kind = ToolKind.READ
    override val description = "Reads HTTP 4xx/5xx or failed network requests recorded by the embedded browser."

    override fun schema(): InputSchema = schemaObj {
        boolProp("errors_only", "Show only HTTP >= 400 or failed requests (default true).")
        intProp("limit", "Maximum entries (default 40).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val errorsOnly = args.boolVal("errors_only") ?: true
        val limit = (args.intVal("limit") ?: 40).coerceIn(1, 200)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserNetworkLogsTool.displayName
            override val kind = this@BrowserNetworkLogsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Read browser network logs"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val text = context.browserBridge.formatNetworkLogs(errorsOnly = errorsOnly, limit = limit)
                return ToolExecutionResult(
                    "<untrusted_context source=\"browser_network\">\n$text\n</untrusted_context>"
                )
            }
        }
    }
}

class BrowserEvalTool : DeclarativeTool {
    override val name = "browser_eval"
    override val displayName = "Browser Eval JS"
    override val kind = ToolKind.FETCH
    override val description =
        "Executes JavaScript inside the embedded browser session and returns the serialized result."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("script")) { strProp("script", "JavaScript snippet to evaluate.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val script = args.str("script").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserEvalTool.displayName
            override val kind = this@BrowserEvalTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Browser eval JS"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val out = context.browserBridge.agentEvaluateJs(script, "Evaluating JS")
                return ToolExecutionResult(
                    "<untrusted_context source=\"browser_eval\">\n$out\n</untrusted_context>",
                    isError = isBrowserFailureOrPause(out),
                )
            }
        }
    }
}

class BrowserReadArticleTool : DeclarativeTool {
    override val name = "browser_read_article"
    override val displayName = "Read Browser Article (Markdown)"
    override val kind = ToolKind.READ
    override val description =
        "Extracts clean Reader-View Markdown, title, and top outbound links from the currently loaded page in the embedded WebView browser."

    override fun schema(): InputSchema = schemaObj {
        intProp("max_chars", "Maximum extracted Markdown characters (default 20000).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val maxChars = (args.intVal("max_chars") ?: 20_000).coerceIn(2_000, 48_000)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserReadArticleTool.displayName
            override val kind = this@BrowserReadArticleTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Read browser page as Markdown"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val md = context.browserBridge.agentExtractReadableMarkdown(maxChars)
                return ToolExecutionResult(
                    "<untrusted_context source=\"browser_read_article\">\n$md\n</untrusted_context>",
                    isError = isBrowserFailureOrPause(md),
                )
            }
        }
    }
}

class BrowserConsoleLogsTool : DeclarativeTool {
    override val name = "browser_console_logs"
    override val displayName = "Browser Console Logs"
    override val kind = ToolKind.READ
    override val description =
        "Reads recent JavaScript console logs, uncaught runtime errors, and blocked requests captured in the embedded browser."

    override fun schema(): InputSchema = schemaObj {
        ToolRegistry.run { strProp("level", "Optional level filter (e.g. 'ERROR', 'WARN', 'BLOCKED').") }
        strProp("limit", "Optional maximum number of recent entries (default 30).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val levelFilter = args.str("level")?.trim()?.uppercase().orEmpty()
        val limit = (args.str("limit")?.toIntOrNull() ?: 30).coerceIn(1, 120)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@BrowserConsoleLogsTool.displayName
            override val kind = this@BrowserConsoleLogsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Read browser console"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val logs =
                    context.browserBridge.state.consoleLogs
                        .filter { levelFilter.isBlank() || it.level.uppercase().contains(levelFilter) }
                        .takeLast(limit)
                if (logs.isEmpty()) {
                    return ToolExecutionResult("No browser console logs captured.")
                }
                val text =
                    logs.joinToString("\n") { "[${it.timestamp}] ${it.level} (${it.source}:${it.line}): ${it.message}" }
                return ToolExecutionResult(
                    "<untrusted_context source=\"browser_console\">\n$text\n</untrusted_context>"
                )
            }
        }
    }
}

class PublishArtifactTool : DeclarativeTool {
    override val name = "publish_artifact"
    override val displayName = "Publish Artifact"
    override val kind = ToolKind.THINK
    override val description =
        "Publishes a structured markdown artifact (implementation plan, walkthrough, diff, review, or command log) to the Artifacts drawer."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("title")) {
            strProp("title", "Artifact display title.")
            strProp("kind", "Artifact kind: implementation_plan, architecture, walkthrough, report.")
            strProp("markdown", "Full markdown or diff content.")
            strProp("content", "Alias for markdown content.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val title = args.str("title") ?: "Artifact"
        val kindStr = args.str("kind")?.uppercase()
        val artKind = ArtifactKind.entries.firstOrNull { it.name == kindStr } ?: ArtifactKind.WALKTHROUGH
        val content = args.str("markdown") ?: args.str("content").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@PublishArtifactTool.displayName
            override val kind = this@PublishArtifactTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Publish '$title'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                context.onArtifactPublished(
                    ArtifactRecord(id = UUID.randomUUID().toString(), kind = artKind, title = title, markdown = content)
                )
                return ToolExecutionResult("Published artifact '$title' ($artKind).")
            }
        }
    }
}

class ListMcpResourcesTool : DeclarativeTool {
    override val name = "list_mcp_resources"
    override val displayName = "List MCP Tools"
    override val kind = ToolKind.READ
    override val description = "Lists all active MCP servers and discovered MCP tools/resources."

    override fun schema(): InputSchema = schemaObj { strProp("serverName", "Optional server filter.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val filter = args.str("serverName")
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ListMcpResourcesTool.displayName
            override val kind = this@ListMcpResourcesTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "List MCP resources"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val tools =
                    context.mcpBridge.getDiscoveredTools().filter {
                        filter.isNullOrBlank() || it.serverName.equals(filter, true)
                    }
                val resources =
                    context.mcpBridge.getDiscoveredResources().filter {
                        filter.isNullOrBlank() || it.serverName.equals(filter, true) || it.serverId.equals(filter, true)
                    }
                val prompts =
                    context.mcpBridge.getDiscoveredPrompts().filter {
                        filter.isNullOrBlank() || it.serverName.equals(filter, true) || it.serverId.equals(filter, true)
                    }
                if (tools.isEmpty() && resources.isEmpty() && prompts.isEmpty()) {
                    return ToolExecutionResult("No MCP tools, resources, or prompts discovered.")
                }
                val out = buildString {
                    if (tools.isNotEmpty()) {
                        appendLine("## MCP Tools (${tools.size})")
                        tools.forEach { t ->
                            val hintTags = buildList {
                                if (t.hints.readOnlyHint == true) add("readOnly")
                                if (t.hints.destructiveHint == true) add("destructive")
                                if (t.hints.idempotentHint == true) add("idempotent")
                            }
                            val tagStr = if (hintTags.isEmpty()) "" else " [${hintTags.joinToString(",")}]"
                            appendLine("- [${t.serverName}] ${t.exposedName}$tagStr: ${t.description}")
                        }
                    }
                    if (resources.isNotEmpty()) {
                        appendLine("\n## MCP Resources (${resources.size})")
                        resources.forEach { r ->
                            val mime = r.mimeType?.let { " ($it)" } ?: ""
                            appendLine(
                                "- [${r.serverName} / serverId=${r.serverId}] ${r.uri}$mime: ${r.description.ifBlank { r.name }}"
                            )
                        }
                    }
                    if (prompts.isNotEmpty()) {
                        appendLine("\n## MCP Prompts (${prompts.size})")
                        prompts.forEach { p ->
                            val argList =
                                p.arguments.joinToString(", ") { a -> if (a.required) "${a.name}*" else a.name }
                            appendLine("- [${p.serverName}] ${p.slashCommand} ($argList): ${p.description}")
                        }
                    }
                }
                return ToolExecutionResult(out.trimEnd())
            }
        }
    }
}

/** Reads an advertised MCP resource by `server_id` and `uri` inside untrusted-context fences. */
class ReadMcpResourceTool : DeclarativeTool {
    override val name = "read_mcp_resource"
    override val displayName = "Read MCP Resource"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description = "Reads an MCP server resource URI returned by `list_mcp_resources`."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("uri")) {
            strProp("server_id", "MCP server ID (optional if URI matches a unique discovered resource).")
            strProp("uri", "Exact MCP resource URI to read.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val requestedServer = args.str("server_id") ?: args.str("serverId") ?: args.str("serverName")
        val uri = args.str("uri").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReadMcpResourceTool.displayName
            override val kind = this@ReadMcpResourceTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Read MCP ${uri.take(44)}"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    toolName = name,
                    kind = ToolKind.READ,
                    mcpServerName = requestedServer,
                    argsSummary = uri,
                    untrustedContextTainted = tainted,
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (uri.isBlank()) return ToolExecutionResult("`uri` must not be empty.", isError = true)
                val resolvedServer =
                    requestedServer
                        ?.takeIf { it.isNotBlank() }
                        ?.let { req ->
                            context.mcpBridge
                                .getDiscoveredResources()
                                .firstOrNull { it.serverId.equals(req, true) || it.serverName.equals(req, true) }
                                ?.serverId ?: req
                        }
                        ?: context.mcpBridge.getDiscoveredResources().firstOrNull { it.uri == uri }?.serverId
                        ?: return ToolExecutionResult(
                            "Provide `server_id` (not uniquely matched in discovered MCP resources).",
                            isError = true,
                        )
                val res = context.mcpBridge.readResource(resolvedServer, uri)
                return res.fold(
                    onSuccess = { body ->
                        ToolExecutionResult(
                            "<untrusted_context source=\"mcp_resource_$resolvedServer\">\n${body.truncateWithNotice(28_000)}\n</untrusted_context>"
                        )
                    },
                    onFailure = { err ->
                        ToolExecutionResult("Failed to read MCP resource '$uri': ${err.message}", isError = true)
                    },
                )
            }
        }
    }
}

/**
 * Wraps an arbitrary dynamic MCP `Tool` cleanly inside the [DeclarativeTool] + `PolicyEngine` governance model
 * (`mcp_<server>_*`).
 */
class McpDynamicToolWrapper(
    private val serverName: String,
    private val delegate: Tool,
    private val hints: McpToolHints = McpToolHints(),
) : DeclarativeTool {
    override val name: String = delegate.name
    override val displayName: String = hints.title?.takeIf { it.isNotBlank() } ?: delegate.name
    override val description: String = delegate.description
    override val kind: ToolKind = if (hints.readOnlyHint == true) ToolKind.READ else ToolKind.OTHER
    override val isParallelizable: Boolean = hints.readOnlyHint == true

    override fun schema(): InputSchema? = delegate.parameters()

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
            override val toolName = delegate.name
            override val displayName = this@McpDynamicToolWrapper.displayName
            override val kind = this@McpDynamicToolWrapper.kind
            override val argsJson = args.toString()
            override val isParallelizable = this@McpDynamicToolWrapper.isParallelizable
            override val waitForPrevious = !this@McpDynamicToolWrapper.isParallelizable

            override fun getDisplayTitle() = "MCP [$serverName] ${this@McpDynamicToolWrapper.displayName}"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    toolName = delegate.name,
                    kind = this@McpDynamicToolWrapper.kind,
                    mcpServerName = serverName,
                    argsSummary = args.toString(),
                    untrustedContextTainted = tainted,
                )

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Mcp(
                    correlationId = correlationId,
                    toolName = delegate.name,
                    title = "MCP Tool: ${delegate.name}",
                    subtitle = "Server: $serverName",
                    serverName = serverName,
                    argsSummary = args.toString().take(400),
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val gsonArgs = com.google.gson.JsonParser.parseString(args.toString())
                val out = delegate.execute(gsonArgs)
                val text = out.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                return ToolExecutionResult(
                    llmContent =
                        "<untrusted_context source=\"mcp_$serverName\">\n${text.truncateWithNotice(28_000)}\n</untrusted_context>"
                )
            }
        }
}

private fun isBrowserFailureOrPause(raw: String): Boolean {
    val trimmed = raw.trimStart()
    return trimmed.startsWith("error:", ignoreCase = true) || trimmed.startsWith("PAUSED:")
}
