@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel

import com.google.gson.JsonParser
import dev.antigravity.mobile.browser.BrowserSessionController
import dev.antigravity.mobile.browser.BrowserUrlPolicy
import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.llm.models.Tool
import dev.antigravity.mobile.llm.models.UIMessagePart
import dev.antigravity.mobile.mcp.DynamicMcpClient
import dev.antigravity.mobile.terminal.runtime.TerminalRuntime
import dev.antigravity.mobile.workspace.FileEditResult
import dev.antigravity.mobile.workspace.GitEngine
import dev.antigravity.mobile.workspace.PathSafety
import dev.antigravity.mobile.workspace.WorkspaceFiles
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener

data class ToolMetadataPreview(
    val category: String,
    val summary: String,
    val diffPreview: String? = null,
    val addedLines: Int = 0,
    val removedLines: Int = 0,
)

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

    fun buildTools(
        enabledGroups: Set<ToolCapabilityGroup>,
        policy: AutonomyPolicy,
        callbacks: Callbacks,
        includeOrchestration: Boolean = true,
    ): List<Tool> = buildList {
        if (ToolCapabilityGroup.FILES in enabledGroups) {
            addAll(buildFileTools(policy))
        }
        if (ToolCapabilityGroup.SHELL in enabledGroups) {
            addAll(buildShellTools(policy))
        }
        if (ToolCapabilityGroup.BROWSER in enabledGroups) {
            addAll(buildBrowserTools(policy))
        }
        if (ToolCapabilityGroup.GIT in enabledGroups) {
            addAll(buildGitTools(policy))
        }
        if (ToolCapabilityGroup.WEB in enabledGroups) {
            add(buildWebFetchTool())
        }
        if (includeOrchestration) {
            add(buildTaskBoardTool(callbacks))
            add(buildArtifactTool(callbacks))
            add(buildAskUserTool(callbacks))
            if (ToolCapabilityGroup.SUBAGENTS in enabledGroups) {
                add(buildSubagentTool(callbacks))
            }
        }
        if (ToolCapabilityGroup.MCP in enabledGroups) {
            addAll(
                mcpBridge.buildLlmTools().map { tool ->
                    tool.copy(needsApproval = policy == AutonomyPolicy.ASK_MUTATIONS || tool.needsApproval)
                }
            )
        }
    }

    fun inspectToolCall(toolName: String, inputJson: String): ToolMetadataPreview {
        val obj = runCatching { JsonParser.parseString(inputJson.ifBlank { "{}" }).asJsonObject }.getOrNull()
        val root = workspaceRootProvider()
        return when (toolName) {
            "write_file" -> {
                val path = obj?.get("path")?.asString.orEmpty()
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
            "replace_in_file" -> {
                val path = obj?.get("path")?.asString.orEmpty()
                val target = obj?.get("target")?.asString.orEmpty()
                val replacement = obj?.get("replacement")?.asString.orEmpty()
                val replaceAll = obj?.get("replaceAll")?.asBoolean ?: false
                val prepared = WorkspaceFiles.prepareReplace(root, path, target, replacement, replaceAll).getOrNull()
                ToolMetadataPreview(
                    category = "Patch File",
                    summary = "Patch ${prepared?.relativePath ?: path}",
                    diffPreview = prepared?.diffPreview,
                    addedLines = prepared?.addedLines ?: 0,
                    removedLines = prepared?.removedLines ?: 0,
                )
            }
            "delete_file" -> ToolMetadataPreview("Delete File", "Delete ${obj?.get("path")?.asString.orEmpty()}")
            "read_file" -> ToolMetadataPreview("Read File", "Read ${obj?.get("path")?.asString.orEmpty()}")
            "list_dir" -> ToolMetadataPreview("Explore", "List ${obj?.get("path")?.asString ?: "."}")
            "find_files" -> ToolMetadataPreview("Search Files", "Find '${obj?.get("query")?.asString.orEmpty()}'")
            "grep_search" -> ToolMetadataPreview("Grep", "Search '${obj?.get("query")?.asString.orEmpty()}'")
            "search_symbols" -> ToolMetadataPreview("Symbols", "Symbols '${obj?.get("query")?.asString.orEmpty()}'")
            "run_shell" -> ToolMetadataPreview("Terminal", "$ ${obj?.get("command")?.asString.orEmpty()}")
            "start_server" -> ToolMetadataPreview("Background Server", obj?.get("command")?.asString.orEmpty())
            "stop_server" -> ToolMetadataPreview("Stop Server", obj?.get("id")?.asString.orEmpty())
            "read_terminal" -> ToolMetadataPreview("Terminal", "Read recent terminal output")
            "browser_open" -> ToolMetadataPreview("Browser", "Navigate to ${obj?.get("url")?.asString.orEmpty()}")
            "browser_get_state" -> ToolMetadataPreview("Browser", "Inspect DOM & interactive controls")
            "browser_click" -> ToolMetadataPreview("Browser", "Click ${obj?.get("selector")?.asString.orEmpty()}")
            "browser_type" -> ToolMetadataPreview("Browser", "Type into ${obj?.get("selector")?.asString.orEmpty()}")
            "browser_eval_js" -> ToolMetadataPreview("Browser JS", obj?.get("script")?.asString?.take(80).orEmpty())
            "browser_console_logs" -> ToolMetadataPreview("Browser", "Read console logs")
            "git_status",
            "git_diff",
            "git_log" -> ToolMetadataPreview("Git", toolName)
            "git_commit" -> ToolMetadataPreview("Git Commit", obj?.get("message")?.asString.orEmpty())
            "git_branch",
            "git_checkout" ->
                ToolMetadataPreview(
                    "Git Branch",
                    obj?.get("target")?.asString ?: obj?.get("name")?.asString ?: toolName,
                )
            "web_fetch" -> ToolMetadataPreview("Web Fetch", obj?.get("url")?.asString.orEmpty())
            "update_task_board" -> ToolMetadataPreview("Task Board", obj?.get("title")?.asString ?: "Update milestones")
            "publish_artifact" -> ToolMetadataPreview("Artifact", obj?.get("title")?.asString ?: "Publish artifact")
            "ask_user" -> ToolMetadataPreview("Question", obj?.get("question")?.asString.orEmpty())
            "spawn_subagent" ->
                ToolMetadataPreview(
                    "Subagent",
                    "${obj?.get("role")?.asString ?: "worker"}: ${obj?.get("task")?.asString?.take(60).orEmpty()}",
                )
            else -> ToolMetadataPreview("Tool", toolName)
        }
    }

    private fun buildFileTools(policy: AutonomyPolicy): List<Tool> {
        val writeApproval = policy == AutonomyPolicy.ASK_MUTATIONS
        return listOf(
            Tool(
                name = "list_dir",
                description = "List files and subdirectories in the workspace.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("path") {
                                put("type", "string")
                                put("description", "Relative path (default '.')")
                            }
                            putJsonObject("recursive") { put("type", "boolean") }
                        }
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val rawPath = obj["path"]?.asJsonPrimitive?.asString ?: "."
                    val recursive = obj["recursive"]?.asJsonPrimitive?.asBoolean ?: false
                    val root = workspaceRootProvider()
                    val dir =
                        PathSafety.resolveSafePath(root, rawPath)
                            ?: return@Tool txt("ERROR: Path outside workspace: $rawPath")
                    val list =
                        WorkspaceFiles.listFiles(dir, recursive, 200).joinToString("\n") { f ->
                            val rel = PathSafety.relativePath(root, f)
                            if (f.isDirectory) "$rel/" else "$rel (${f.length()}b)"
                        }
                    txt(list.ifEmpty { "(empty directory)" })
                },
            ),
            Tool(
                name = "read_file",
                description = "Read a file's contents (with line numbers when startLine/endLine specified).",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("path") { put("type", "string") }
                            putJsonObject("startLine") { put("type", "integer") }
                            putJsonObject("endLine") { put("type", "integer") }
                        },
                        required = listOf("path"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val path = obj["path"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing path")
                    val start = obj["startLine"]?.asJsonPrimitive?.asInt
                    val end = obj["endLine"]?.asJsonPrimitive?.asInt
                    val content = WorkspaceFiles.readFileSlice(workspaceRootProvider(), path, start, end)
                    txt(content ?: "ERROR: File not found or outside workspace: $path")
                },
            ),
            Tool(
                name = "write_file",
                description = "Create or overwrite a workspace file with new contents.",
                needsApproval = writeApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("path") { put("type", "string") }
                            putJsonObject("content") { put("type", "string") }
                        },
                        required = listOf("path", "content"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val path = obj["path"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing path")
                    val content = obj["content"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing content")
                    val prepared =
                        WorkspaceFiles.prepareWrite(workspaceRootProvider(), path, content)
                            ?: return@Tool txt("ERROR: Path outside workspace boundaries: $path")
                    WorkspaceFiles.applyEdit(prepared)
                    onWorkspaceMutated()
                    txt("Wrote ${prepared.relativePath} (+${prepared.addedLines} -${prepared.removedLines})")
                },
            ),
            Tool(
                name = "replace_in_file",
                description = "Replace exact target text inside an existing workspace file.",
                needsApproval = writeApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("path") { put("type", "string") }
                            putJsonObject("target") { put("type", "string") }
                            putJsonObject("replacement") { put("type", "string") }
                            putJsonObject("replaceAll") { put("type", "boolean") }
                        },
                        required = listOf("path", "target", "replacement"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val path = obj["path"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing path")
                    val target = obj["target"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing target")
                    val replacement = obj["replacement"]?.asJsonPrimitive?.asString ?: ""
                    val replaceAll = obj["replaceAll"]?.asJsonPrimitive?.asBoolean ?: false
                    val res =
                        WorkspaceFiles.prepareReplace(workspaceRootProvider(), path, target, replacement, replaceAll)
                    res.fold(
                        onSuccess = { edit ->
                            WorkspaceFiles.applyEdit(edit)
                            onWorkspaceMutated()
                            txt("Patched ${edit.relativePath} (+${edit.addedLines} -${edit.removedLines})")
                        },
                        onFailure = { txt("ERROR: ${it.message}") },
                    )
                },
            ),
            Tool(
                name = "delete_file",
                description = "Delete a file or directory inside the workspace.",
                needsApproval = true,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject { putJsonObject("path") { put("type", "string") } },
                        required = listOf("path"),
                    )
                },
                execute = { args ->
                    val path =
                        args.asJsonObject["path"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing path")
                    val msg = WorkspaceFiles.deletePath(workspaceRootProvider(), path)
                    onWorkspaceMutated()
                    txt(msg)
                },
            ),
            Tool(
                name = "grep_search",
                description = "Search workspace text files by substring or regex.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("query") { put("type", "string") }
                            putJsonObject("path") { put("type", "string") }
                            putJsonObject("isRegex") { put("type", "boolean") }
                            putJsonObject("limit") { put("type", "integer") }
                        },
                        required = listOf("query"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val query = obj["query"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing query")
                    val path = obj["path"]?.asJsonPrimitive?.asString
                    val isRegex = obj["isRegex"]?.asJsonPrimitive?.asBoolean ?: false
                    val limit = (obj["limit"]?.asJsonPrimitive?.asInt ?: 50).coerceIn(1, 200)
                    val hits = WorkspaceFiles.grepSearch(workspaceRootProvider(), query, limit, path, isRegex)
                    if (hits.isEmpty()) txt("No matches for '$query'")
                    else txt(hits.joinToString("\n") { "${it.file}:${it.line}: ${it.preview}" })
                },
            ),
            Tool(
                name = "find_files",
                description = "Find workspace files matching a filename/path query.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("query") { put("type", "string") }
                            putJsonObject("limit") { put("type", "integer") }
                        }
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val query = obj["query"]?.asJsonPrimitive?.asString.orEmpty()
                    val limit = (obj["limit"]?.asJsonPrimitive?.asInt ?: 80).coerceIn(1, 250)
                    val root = workspaceRootProvider()
                    val files = WorkspaceFiles.findFiles(root, query, limit)
                    txt(files.joinToString("\n") { PathSafety.relativePath(root, it) }.ifEmpty { "No matching files" })
                },
            ),
            Tool(
                name = "search_symbols",
                description = "Find classes, functions, objects, or exports across the workspace.",
                parameters = { InputSchema.Obj(buildJsonObject { putJsonObject("query") { put("type", "string") } }) },
                execute = { args ->
                    val q = args.asJsonObject["query"]?.asJsonPrimitive?.asString.orEmpty()
                    val hits = WorkspaceFiles.searchSymbols(workspaceRootProvider(), q, 80)
                    txt(
                        hits
                            .joinToString("\n") { "${it.kind} ${it.name} @ ${it.file}:${it.line}" }
                            .ifEmpty { "No symbols found" }
                    )
                },
            ),
        )
    }

    private fun buildShellTools(policy: AutonomyPolicy): List<Tool> {
        val shellApproval = policy != AutonomyPolicy.FULL_AUTO
        return listOf(
            Tool(
                name = "run_shell",
                description = "Run a shell command inside the workspace (uses active Host sh or Ubuntu PRoot runtime).",
                needsApproval = shellApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("command") { put("type", "string") }
                            putJsonObject("timeoutSeconds") { put("type", "integer") }
                        },
                        required = listOf("command"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val cmd = obj["command"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing command")
                    val timeout = (obj["timeoutSeconds"]?.asJsonPrimitive?.asLong ?: 120L).coerceIn(1, 600)
                    val res = shellBridge.execute(cmd, workspaceRootProvider(), timeout)
                    onWorkspaceMutated()
                    val text = buildString {
                        if (res.output.isNotBlank()) appendLine("STDOUT:\n${res.output.take(12_000)}")
                        if (res.error.isNotBlank()) appendLine("STDERR:\n${res.error.take(6_000)}")
                        append("Exit: ${res.exitCode}")
                        if (res.timedOut) append(" (TIMED OUT)")
                    }
                    txt(text.trimEnd())
                },
            ),
            Tool(
                name = "start_server",
                description =
                    "Start a long-running background server command (e.g. 'python3 -m http.server 8080') and return detected localhost URLs.",
                needsApproval = shellApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("name") { put("type", "string") }
                            putJsonObject("command") { put("type", "string") }
                        },
                        required = listOf("command"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val cmd = obj["command"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing command")
                    val name = obj["name"]?.asJsonPrimitive?.asString ?: "dev-server"
                    val info = shellBridge.startBackgroundServer(name, cmd, workspaceRootProvider())
                    txt(
                        "Server '${info.name}' id=${info.id} alive=${info.isAlive}\nURLs: ${info.detectedUrls.joinToString(", ")}\nLog:\n${info.logTail}"
                    )
                },
            ),
            Tool(
                name = "stop_server",
                description = "Stop a running background server started by start_server.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject { putJsonObject("id") { put("type", "string") } },
                        required = listOf("id"),
                    )
                },
                execute = { args ->
                    val id = args.asJsonObject["id"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing id")
                    shellBridge.stopBackgroundServer(id)
                    txt("Stopped background server $id")
                },
            ),
            Tool(
                name = "read_terminal",
                description = "Read recent terminal transcript output (interactive PTY and command logs).",
                parameters = { InputSchema.Obj(buildJsonObject { putJsonObject("lines") { put("type", "integer") } }) },
                execute = { args ->
                    val lines = args.asJsonObject["lines"]?.asJsonPrimitive?.asInt ?: 80
                    txt(shellBridge.getRecentTranscript(lines).ifEmpty { "No terminal output recorded." })
                },
            ),
        )
    }

    private fun buildBrowserTools(policy: AutonomyPolicy): List<Tool> {
        val evalNeedsApproval = policy != AutonomyPolicy.FULL_AUTO
        return listOf(
            Tool(
                name = "browser_open",
                description =
                    "Navigate built-in WebView to a URL (pass 'preview' to start and open the workspace HTTP server).",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject { putJsonObject("url") { put("type", "string") } },
                        required = listOf("url"),
                    )
                },
                execute = { args ->
                    val raw =
                        args.asJsonObject["url"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing url")
                    val target = if (raw.equals("preview", true)) browserBridge.ensurePreviewStarted() else raw
                    txt(browserBridge.agentNavigate(target))
                },
            ),
            Tool(
                name = "browser_get_state",
                description = "Inspect current WebView URL, title, readable text, and interactive controls.",
                parameters = {
                    InputSchema.Obj(buildJsonObject { putJsonObject("maxTextChars") { put("type", "integer") } })
                },
                execute = { args ->
                    val maxChars =
                        (args.asJsonObject["maxTextChars"]?.asJsonPrimitive?.asInt ?: 4000).coerceIn(200, 16000)
                    val script =
                        """
                        (function() {
                          const text = (document.body && document.body.innerText || '').slice(0, $maxChars);
                          const els = Array.from(document.querySelectorAll('a,button,input,textarea,select,[role=button]'))
                            .slice(0, 40)
                            .map((el, i) => ({
                              index: i,
                              tag: el.tagName.toLowerCase(),
                              id: el.id || '',
                              text: (el.innerText || el.value || el.placeholder || '').trim().slice(0, 80)
                            }));
                          return JSON.stringify({ url: window.location.href, title: document.title || '', text: text, interactive: els });
                        })();
                    """
                            .trimIndent()
                    txt(decodeJsJsonString(browserBridge.agentEvaluateJs(script, "Inspecting page DOM")))
                },
            ),
            Tool(
                name = "browser_click",
                description = "Click a DOM element by CSS selector or visible button/link text.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject { putJsonObject("selector") { put("type", "string") } },
                        required = listOf("selector"),
                    )
                },
                execute = { args ->
                    val sel =
                        args.asJsonObject["selector"]?.asJsonPrimitive?.asString
                            ?: return@Tool txt("ERROR: Missing selector")
                    val q = JSONObject.quote(sel)
                    val script =
                        """
                        (function() {
                          let el = null;
                          try { el = document.querySelector($q); } catch(e) {}
                          if (!el) {
                            el = Array.from(document.querySelectorAll('a,button,[role=button],input[type=submit]'))
                              .find(c => (c.innerText || c.value || '').toLowerCase().includes($q.toLowerCase()));
                          }
                          if (!el) return JSON.stringify({ ok: false, error: 'Element not found' });
                          el.click();
                          return JSON.stringify({ ok: true, clicked: (el.innerText || el.tagName).slice(0, 60) });
                        })();
                    """
                            .trimIndent()
                    txt(decodeJsJsonString(browserBridge.agentEvaluateJs(script, "Clicking $sel")))
                },
            ),
            Tool(
                name = "browser_type",
                description = "Focus and type text into an input/textarea in the built-in browser.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("selector") { put("type", "string") }
                            putJsonObject("text") { put("type", "string") }
                            putJsonObject("submit") { put("type", "boolean") }
                        },
                        required = listOf("selector", "text"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val sel = obj["selector"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing selector")
                    val text = obj["text"]?.asJsonPrimitive?.asString.orEmpty()
                    val submit = obj["submit"]?.asJsonPrimitive?.asBoolean ?: false
                    val qSel = JSONObject.quote(sel)
                    val qTxt = JSONObject.quote(text)
                    val script =
                        """
                        (function() {
                          const el = document.querySelector($qSel);
                          if (!el) return JSON.stringify({ ok: false, error: 'Input not found' });
                          el.focus();
                          el.value = $qTxt;
                          el.dispatchEvent(new Event('input', { bubbles: true }));
                          el.dispatchEvent(new Event('change', { bubbles: true }));
                          if ($submit && el.form) el.form.submit();
                          return JSON.stringify({ ok: true });
                        })();
                    """
                            .trimIndent()
                    txt(decodeJsJsonString(browserBridge.agentEvaluateJs(script, "Typing into $sel")))
                },
            ),
            Tool(
                name = "browser_eval_js",
                description = "Execute custom JavaScript inside the built-in WebView.",
                needsApproval = evalNeedsApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject { putJsonObject("script") { put("type", "string") } },
                        required = listOf("script"),
                    )
                },
                execute = { args ->
                    val script =
                        args.asJsonObject["script"]?.asJsonPrimitive?.asString
                            ?: return@Tool txt("ERROR: Missing script")
                    txt(decodeJsJsonString(browserBridge.agentEvaluateJs(script, "Evaluating JS")))
                },
            ),
            Tool(
                name = "browser_console_logs",
                description = "Read recent JS console messages from the built-in WebView.",
                parameters = { InputSchema.Obj(buildJsonObject { putJsonObject("lines") { put("type", "integer") } }) },
                execute = { args ->
                    val n = (args.asJsonObject["lines"]?.asJsonPrimitive?.asInt ?: 30).coerceIn(1, 120)
                    val logs = browserBridge.state.consoleLogs.takeLast(n)
                    txt(
                        if (logs.isEmpty()) "No console logs."
                        else
                            logs.joinToString("\n") {
                                "[${it.timestamp}] ${it.level} ${it.source}:${it.line} — ${it.message}"
                            }
                    )
                },
            ),
        )
    }

    private fun buildGitTools(policy: AutonomyPolicy): List<Tool> {
        val commitNeedsApproval = policy == AutonomyPolicy.ASK_MUTATIONS || policy == AutonomyPolicy.AUTO_WORKSPACE
        return listOf(
            Tool(
                name = "git_status",
                description = "Get active git branch and modified/untracked files.",
                execute = { _ ->
                    val summary = gitEngine.inspectSummary(workspaceRootProvider().absolutePath)
                    if (!summary.isGitRepo) txt("Not a git repository yet")
                    else
                        txt(
                            buildString {
                                    appendLine("Branch: ${summary.branch}")
                                    appendLine("Branches: ${summary.branches.joinToString(", ")}")
                                    if (summary.changes.isEmpty()) append("Working tree clean")
                                    else summary.changes.forEach { appendLine("${it.type}: ${it.file}") }
                                }
                                .trimEnd()
                        )
                },
            ),
            Tool(
                name = "git_diff",
                description = "Show unified diff of uncommitted workspace changes.",
                execute = { _ -> txt(gitEngine.getDiff(workspaceRootProvider().absolutePath)) },
            ),
            Tool(
                name = "git_log",
                description = "Show recent git commit history.",
                parameters = {
                    InputSchema.Obj(buildJsonObject { putJsonObject("maxCount") { put("type", "integer") } })
                },
                execute = { args ->
                    val n = (args.asJsonObject["maxCount"]?.asJsonPrimitive?.asInt ?: 10).coerceIn(1, 50)
                    txt(gitEngine.log(workspaceRootProvider().absolutePath, n))
                },
            ),
            Tool(
                name = "git_commit",
                description = "Stage all workspace changes (optional) and create a commit.",
                needsApproval = commitNeedsApproval,
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("message") { put("type", "string") }
                            putJsonObject("all") { put("type", "boolean") }
                        },
                        required = listOf("message"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val msg = obj["message"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing message")
                    val all = obj["all"]?.asJsonPrimitive?.asBoolean ?: true
                    val out = gitEngine.commit(workspaceRootProvider().absolutePath, msg, all)
                    onWorkspaceMutated()
                    txt(out)
                },
            ),
            Tool(
                name = "git_branch",
                description = "List, create, or checkout a git branch.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("action") {
                                put("type", "string")
                                put("description", "list | create | checkout")
                            }
                            putJsonObject("name") { put("type", "string") }
                        },
                        required = listOf("action"),
                    )
                },
                execute = { args ->
                    val obj = args.asJsonObject
                    val action = obj["action"]?.asJsonPrimitive?.asString ?: "list"
                    val name = obj["name"]?.asJsonPrimitive?.asString
                    val out =
                        when (action.lowercase()) {
                            "checkout" ->
                                if (name.isNullOrBlank()) "error: name required"
                                else
                                    gitEngine.checkout(
                                        workspaceRootProvider().absolutePath,
                                        name,
                                        createIfMissing = true,
                                    )
                            else -> gitEngine.branch(workspaceRootProvider().absolutePath, action, name)
                        }
                    onWorkspaceMutated()
                    txt(out)
                },
            ),
        )
    }

    private fun buildWebFetchTool(): Tool =
        Tool(
            name = "web_fetch",
            description = "Fetch text/JSON/HTML from an http(s) URL (strips HTML tags for readability).",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject { putJsonObject("url") { put("type", "string") } },
                    required = listOf("url"),
                )
            },
            execute = { args ->
                val rawUrl =
                    args.asJsonObject["url"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing url")
                val normalized = BrowserUrlPolicy.normalizeUserInput(rawUrl)
                if (!BrowserUrlPolicy.isAllowedNavigation(normalized) || normalized == "about:blank") {
                    return@Tool txt("ERROR: Blocked URL: $rawUrl")
                }
                withContext(Dispatchers.IO) {
                    runCatching {
                            val client = httpClient.newBuilder().callTimeout(25, TimeUnit.SECONDS).build()
                            val req = Request.Builder().url(normalized).get().build()
                            client.newCall(req).execute().use { resp ->
                                val body = resp.body.string().take(32_000)
                                val stripped =
                                    body
                                        .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                                        .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
                                        .replace(Regex("<[^>]+>"), " ")
                                        .replace(Regex("\\s{2,}"), " ")
                                txt("HTTP ${resp.code}\n${stripped.take(12_000)}")
                            }
                        }
                        .getOrElse { txt("ERROR fetching URL: ${it.message}") }
                }
            },
        )

    private fun buildTaskBoardTool(callbacks: Callbacks): Tool =
        Tool(
            name = "update_task_board",
            description = "Create or update the live visual Task Checklist on the user's Mission Timeline.",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject {
                        putJsonObject("title") { put("type", "string") }
                        putJsonObject("tasksJson") {
                            put("type", "string")
                            put(
                                "description",
                                "JSON array of objects [{\"id\":\"1\",\"title\":\"...\",\"state\":\"PENDING|IN_PROGRESS|COMPLETED|FAILED\"}]",
                            )
                        }
                    },
                    required = listOf("tasksJson"),
                )
            },
            execute = { args ->
                val obj = args.asJsonObject
                val title = obj["title"]?.asJsonPrimitive?.asString ?: "Execution Plan"
                val rawTasks =
                    obj["tasksJson"]?.let { el ->
                        when {
                            el.isJsonArray -> el.asJsonArray
                            el.isJsonPrimitive && el.asJsonPrimitive.isString ->
                                JsonParser.parseString(el.asString).asJsonArray
                            else -> null
                        }
                    } ?: return@Tool txt("ERROR: tasksJson must be a JSON array or serialized JSON string")

                val parsed =
                    rawTasks.mapIndexed { idx, item ->
                        val itemObj = item.asJsonObject
                        val tTitle =
                            itemObj["title"]?.asJsonPrimitive?.asString
                                ?: itemObj["description"]?.asJsonPrimitive?.asString
                                ?: "Task ${idx + 1}"
                        val stateStr =
                            (itemObj["state"] ?: itemObj["status"])?.asJsonPrimitive?.asString?.uppercase() ?: "PENDING"
                        val state = runCatching { TaskState.valueOf(stateStr) }.getOrDefault(TaskState.PENDING)
                        val id = itemObj["id"]?.asJsonPrimitive?.asString ?: "t-$idx"
                        TaskItem(id = id, title = tTitle, state = state)
                    }
                callbacks.onTaskBoardUpdated(title, parsed)
                txt(
                    "Updated task board '$title' (${parsed.count { it.state == TaskState.COMPLETED }}/${parsed.size} completed)"
                )
            },
        )

    private fun buildArtifactTool(callbacks: Callbacks): Tool =
        Tool(
            name = "publish_artifact",
            description =
                "Publish a structured Antigravity Artifact (IMPLEMENTATION_PLAN, ARCHITECTURE, WALKTHROUGH, or REPORT) card in the workspace & Artifacts tab.",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject {
                        putJsonObject("kind") {
                            put("type", "string")
                            put("description", "IMPLEMENTATION_PLAN | ARCHITECTURE | WALKTHROUGH | REPORT")
                        }
                        putJsonObject("title") { put("type", "string") }
                        putJsonObject("markdown") { put("type", "string") }
                    },
                    required = listOf("kind", "title", "markdown"),
                )
            },
            execute = { args ->
                val obj = args.asJsonObject
                val kindStr = obj["kind"]?.asJsonPrimitive?.asString?.uppercase() ?: "REPORT"
                val kind = runCatching { ArtifactKind.valueOf(kindStr) }.getOrDefault(ArtifactKind.REPORT)
                val title = obj["title"]?.asJsonPrimitive?.asString ?: kind.label
                val markdown = obj["markdown"]?.asJsonPrimitive?.asString ?: ""
                val saved = callbacks.onArtifactPublished(kind, title, markdown)
                txt("Published artifact '${saved.title}' (${saved.kind.name}, id=${saved.id})")
            },
        )

    private fun buildAskUserTool(callbacks: Callbacks): Tool =
        Tool(
            name = "ask_user",
            description =
                "Pause execution and ask the user an interactive question with optional quick choice buttons.",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject {
                        putJsonObject("question") { put("type", "string") }
                        putJsonObject("optionsCsv") {
                            put("type", "string")
                            put("description", "Optional comma-separated quick choices")
                        }
                    },
                    required = listOf("question"),
                )
            },
            execute = { args ->
                val obj = args.asJsonObject
                val q = obj["question"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing question")
                val opts =
                    obj["optionsCsv"]
                        ?.asJsonPrimitive
                        ?.asString
                        .orEmpty()
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                val reply = callbacks.onAskUser(q, opts)
                txt("User replied: $reply")
            },
        )

    private fun buildSubagentTool(callbacks: Callbacks): Tool =
        Tool(
            name = "spawn_subagent",
            description =
                "Dynamically delegate a focused sub-task to a specialized worker subagent (explorer, coder, verifier, or reviewer) and receive its verified report.",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject {
                        putJsonObject("role") {
                            put("type", "string")
                            put("description", "explorer | coder | verifier | reviewer")
                        }
                        putJsonObject("task") { put("type", "string") }
                        putJsonObject("context") { put("type", "string") }
                    },
                    required = listOf("role", "task"),
                )
            },
            execute = { args ->
                val obj = args.asJsonObject
                val role = obj["role"]?.asJsonPrimitive?.asString ?: "explorer"
                val task = obj["task"]?.asJsonPrimitive?.asString ?: return@Tool txt("ERROR: Missing task")
                val context = obj["context"]?.asJsonPrimitive?.asString.orEmpty()
                val out = callbacks.onSpawnSubagent(role, task, context)
                txt(out)
            },
        )

    private fun decodeJsJsonString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length >= 2) {
            return runCatching { JSONTokener(trimmed).nextValue()?.toString() ?: trimmed }.getOrDefault(trimmed)
        }
        return trimmed
    }

    private fun txt(value: String): List<UIMessagePart> = listOf(UIMessagePart.Text(value))
}
