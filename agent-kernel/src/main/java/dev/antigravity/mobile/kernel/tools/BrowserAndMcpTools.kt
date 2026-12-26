package dev.antigravity.mobile.kernel.tools

import dev.antigravity.mobile.kernel.ArtifactKind
import dev.antigravity.mobile.kernel.ArtifactRecord
import dev.antigravity.mobile.kernel.confirmation.ConfirmationUiDetails
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyEvaluationRequest
import dev.antigravity.mobile.kernel.policy.ToolKind
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.str
import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.llm.models.Tool
import dev.antigravity.mobile.llm.models.UIMessagePart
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
                return ToolExecutionResult("Navigated to $url: $status")
            }
        }
    }
}

class BrowserInspectTool : DeclarativeTool {
    override val name = "browser_inspect"
    override val displayName = "Inspect Browser DOM"
    override val kind = ToolKind.READ
    override val description = "Inspects current WebView page title, URL, headings, buttons, and visible text."

    override fun schema(): InputSchema = schemaObj {}

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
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
                val script =
                    """
                    (() => {
                      const items = Array.from(document.querySelectorAll('a,button,input,select,textarea,h1,h2,h3')).slice(0,30)
                        .map(el => el.tagName + ': ' + (el.innerText || el.value || el.getAttribute('aria-label') || el.id || '').trim().slice(0,80));
                      return JSON.stringify({ url: location.href, title: document.title, text: (document.body?.innerText || '').slice(0,2500), elements: items });
                    })()
                    """
                        .trimIndent()
                val res = context.browserBridge.agentEvaluateJs(script, "Inspecting page")
                return ToolExecutionResult("<untrusted_context source=\"browser_dom\">\n$res\n</untrusted_context>")
            }
        }
}

class BrowserClickTool : DeclarativeTool {
    override val name = "browser_click"
    override val displayName = "Browser Click"
    override val kind = ToolKind.EXECUTE
    override val description = "Clicks an element matching a CSS selector in the embedded browser."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("selector")) { strProp("selector", "CSS selector for the clickable element.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val selector = args.str("selector").orEmpty()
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
                val escaped = selector.replace("\\", "\\\\").replace("'", "\\'")
                val script =
                    "(() => { const el = document.querySelector('$escaped'); if (!el) return 'Not found: $escaped'; el.click(); return 'Clicked ' + (el.innerText || '$escaped').slice(0,60); })()"
                return ToolExecutionResult(context.browserBridge.agentEvaluateJs(script, "Clicking $selector"))
            }
        }
    }
}

class BrowserTypeTool : DeclarativeTool {
    override val name = "browser_type"
    override val displayName = "Browser Type"
    override val kind = ToolKind.FETCH
    override val description = "Types text into an input or textarea matching a CSS selector in the embedded browser."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("selector", "text")) {
            strProp("selector", "CSS selector of input element.")
            strProp("text", "Text to fill.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val selector = args.str("selector").orEmpty()
        val text = args.str("text").orEmpty()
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
                val selEsc = selector.replace("\\", "\\\\").replace("'", "\\'")
                val txtEsc = text.replace("\\", "\\\\").replace("'", "\\'")
                val script =
                    "(() => { const el = document.querySelector('$selEsc'); if (!el) return 'Not found: $selEsc'; el.focus(); el.value = '$txtEsc'; el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); return 'Filled $selEsc'; })()"
                return ToolExecutionResult(context.browserBridge.agentEvaluateJs(script, "Typing into $selector"))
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
                return ToolExecutionResult("<untrusted_context source=\"browser_eval\">\n$out\n</untrusted_context>")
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
                if (tools.isEmpty()) return ToolExecutionResult("No MCP tools/resources discovered.")
                return ToolExecutionResult(
                    tools.joinToString("\n") { "- [${it.serverName}] ${it.exposedName}: ${it.description}" }
                )
            }
        }
    }
}

/**
 * Wraps an arbitrary dynamic MCP `Tool` cleanly inside the Gemini CLI `DeclarativeTool` + `PolicyEngine` governance
 * model (`mcp_<server>_*`).
 */
class McpDynamicToolWrapper(private val serverName: String, private val delegate: Tool) : DeclarativeTool {
    override val name: String = delegate.name
    override val displayName: String = delegate.name
    override val description: String = delegate.description
    override val kind: ToolKind = ToolKind.OTHER
    override val isParallelizable: Boolean = false

    override fun schema(): InputSchema? = delegate.parameters()

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
            override val toolName = delegate.name
            override val displayName = delegate.name
            override val kind = ToolKind.OTHER
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "MCP [$serverName] ${delegate.name}"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    toolName = delegate.name,
                    kind = ToolKind.OTHER,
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
