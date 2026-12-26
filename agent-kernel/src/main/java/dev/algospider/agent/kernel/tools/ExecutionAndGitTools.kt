package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ShellCommandAnalyzer
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.InjectionSource
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.intVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.workspace.PathSafety
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

class ShellTool : DeclarativeTool {
    override val name = "run_shell_command"
    override val displayName = "Run Shell Command"
    override val kind = ToolKind.EXECUTE
    override val description =
        "Executes a shell command in the workspace inside Ubuntu Linux PRoot (python3/python/pip/apt-get/git/node/gcc ready) by default, or Android host sh (`shell_mode='host'`). Supports background execution (`is_background=true`)."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("command")) {
            strProp("command", "Exact shell command to execute.")
            strProp("description", "Concise summary of why the command is being run.")
            strProp("dir_path", "Optional working directory relative to workspace root.")
            strProp(
                "shell_mode",
                "Optional runtime override: 'ubuntu' (default, full PRoot Linux) or 'host' (Android /system/bin/sh).",
            )
            boolProp("is_background", "Set true to start a long-running background server or watcher.")
            intProp("delay_ms", "Optional wait after starting a background process.")
            intProp("timeout_seconds", "Optional timeout for foreground command (default 240s, max 900s).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawCommand = args.str("command").orEmpty()
        val summaryDesc = args.str("description").orEmpty()
        val dirPath = args.str("dir_path")
        val shellModeArg = args.str("shell_mode")?.lowercase()
        val preferUbuntu =
            when (shellModeArg) {
                "host" -> false
                "ubuntu" -> true
                else -> null
            }
        val isBg = args.boolVal("is_background") ?: false
        val delayMs = (args.intVal("delay_ms") ?: 250).toLong().coerceIn(50L, 5_000L)
        val timeoutSec = (args.intVal("timeout_seconds") ?: 240).toLong().coerceIn(5L, 900L)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        val analysis = ShellCommandAnalyzer.analyze(rawCommand)

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ShellTool.displayName
            override val kind = this@ShellTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = summaryDesc.ifBlank { "Run `${rawCommand.take(72)}`" }

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    toolName = name,
                    kind = kind,
                    command = rawCommand,
                    argsSummary = rawCommand,
                    untrustedContextTainted = tainted,
                )

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Execute(
                    correlationId = correlationId,
                    toolName = name,
                    title = if (isBg) "Start Background Command" else "Run Shell Command",
                    subtitle = summaryDesc.ifBlank { analysis.summaryReason },
                    command = rawCommand,
                    rootCommands = analysis.commandRoots,
                    riskTier = analysis.riskTier,
                    isBackground = isBg,
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val cmdToRun = modifiedPayload ?: rawCommand
                val root = context.workspaceRootProvider()
                val workDir =
                    if (!dirPath.isNullOrBlank()) {
                        PathSafety.resolveSafePath(root, dirPath) ?: root
                    } else {
                        root
                    }

                if (isBg) {
                    val serverName = summaryDesc.ifBlank { ShellCommandAnalyzer.extractRoot(cmdToRun) ?: "bg-process" }
                    val started =
                        context.shellBridge.startBackgroundServer(
                            serverName,
                            cmdToRun,
                            workDir,
                            preferUbuntu = preferUbuntu,
                        )
                    delay(delayMs)
                    val urlLine =
                        if (started.detectedUrls.isNotEmpty())
                            "\nDetected URLs: ${started.detectedUrls.joinToString(", ")}"
                        else ""
                    return ToolExecutionResult(
                        llmContent =
                            "Started background process `${started.name}` (id=${started.id}, alive=${started.isAlive}) running `$cmdToRun`.$urlLine"
                    )
                }

                onLiveOutput("Executing `${cmdToRun.take(80)}` in ${workDir.name}...")
                val rollingLines = ArrayDeque<String>()
                val res =
                    context.shellBridge.execute(
                        cmdToRun,
                        workDir,
                        timeoutSec,
                        preferUbuntu = preferUbuntu,
                        onOutputLine = { chunk ->
                            chunk.lines().forEach { line ->
                                if (rollingLines.size >= 18) rollingLines.removeFirst()
                                rollingLines.addLast(line)
                            }
                            onLiveOutput(rollingLines.joinToString("\n"))
                        },
                    )
                // Re-sync observed file hashes so legitimate shell side-effects (npm install, formatters) do not
                // trigger false stale-file blocks.
                context.fileObservationTracker.refreshObservedFiles()
                val combined = buildString {
                    append("Output:\n")
                    append(res.output.ifBlank { "(empty)" }.truncateWithNotice(28_000))
                    if (res.error.isNotBlank()) {
                        append("\nError:\n").append(res.error.truncateWithNotice(8_000))
                    }
                    if (res.exitCode != 0) {
                        append("\nExit Code: ").append(res.exitCode)
                    }
                    if (res.timedOut) {
                        append("\nTimed Out: true")
                    }
                }

                val tagged =
                    if (analysis.isRemoteOperation) {
                        "<untrusted_context source=\"shell_remote\">\n$combined\n</untrusted_context>"
                    } else {
                        combined
                    }
                return ToolExecutionResult(llmContent = tagged, isError = res.exitCode != 0 || res.timedOut)
            }
        }
    }
}

class StartServerTool : DeclarativeTool {
    override val name = "start_server"
    override val displayName = "Start Server"
    override val kind = ToolKind.EXECUTE
    override val description = "Starts a managed background dev server or daemon inside the workspace."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("name", "command")) {
            strProp("name", "Human-readable name of the server.")
            strProp("command", "Command to start the server.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val srvName = args.str("name") ?: "dev-server"
        val cmd = args.str("command").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@StartServerTool.displayName
            override val kind = this@StartServerTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Start server $srvName"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(name, kind, command = cmd, argsSummary = cmd, untrustedContextTainted = tainted)

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Execute(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Start Server: $srvName",
                    subtitle = "Background server",
                    command = cmd,
                    rootCommands = ShellCommandAnalyzer.analyze(cmd).commandRoots,
                    riskTier = ShellCommandAnalyzer.analyze(cmd).riskTier,
                    isBackground = true,
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val info =
                    context.shellBridge.startBackgroundServer(
                        srvName,
                        modifiedPayload ?: cmd,
                        context.workspaceRootProvider(),
                    )
                return ToolExecutionResult(
                    "Started background server `${info.name}` (id=${info.id}, alive=${info.isAlive}, urls=${info.detectedUrls})."
                )
            }
        }
    }
}

class StopServerTool : DeclarativeTool {
    override val name = "stop_server"
    override val displayName = "Stop Server"
    override val kind = ToolKind.EXECUTE
    override val description = "Stops a running managed background server by its id."

    override fun schema(): InputSchema = schemaObj(required = listOf("id")) { strProp("id", "Background server id.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val id = args.str("id").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@StopServerTool.displayName
            override val kind = this@StopServerTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Stop server $id"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(name, kind, command = "stop_server $id")

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                context.shellBridge.stopBackgroundServer(id)
                context.injectionService.addInjection(
                    "Stopped background server id=$id",
                    InjectionSource.BACKGROUND_COMPLETION,
                )
                return ToolExecutionResult("Stopped background server '$id'.")
            }
        }
    }
}

class ReadTerminalTool : DeclarativeTool {
    override val name = "read_terminal"
    override val displayName = "Read Terminal"
    override val kind = ToolKind.READ
    override val description = "Reads recent terminal output and lists running background servers."

    override fun schema(): InputSchema = schemaObj {
        intProp("lines", "Number of recent terminal transcript lines to read (default 80).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val lines = (args.intVal("lines") ?: 80).coerceIn(10, 400)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReadTerminalTool.displayName
            override val kind = this@ReadTerminalTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Read terminal ($lines lines)"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val transcript = context.shellBridge.getRecentTranscript(lines)
                val servers =
                    context.shellBridge.backgroundServers.joinToString("\n") {
                        "- ${it.id} (${it.name}): alive=${it.isAlive} urls=${it.detectedUrls}"
                    }
                return ToolExecutionResult(
                    buildString {
                        if (servers.isNotBlank()) append("Background servers:\n").append(servers).append("\n\n")
                        append("Recent terminal output:\n").append(transcript.ifBlank { "(empty)" })
                    }
                )
            }
        }
    }
}

class GitStatusTool : DeclarativeTool {
    override val name = "git_status"
    override val displayName = "Git Status"
    override val kind = ToolKind.READ
    override val description = "Inspects git branch, changed files, and recent commits for the workspace."

    override fun schema(): InputSchema = schemaObj {}

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GitStatusTool.displayName
            override val kind = this@GitStatusTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Git status"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val summary = context.gitEngine.inspectSummary(context.workspaceRootProvider().absolutePath)
                if (!summary.isGitRepo) return ToolExecutionResult("Workspace is not a git repository.")
                val text = buildString {
                    appendLine("Branch: ${summary.branch}")
                    appendLine("Changes (${summary.changes.size}):")
                    summary.changes.take(80).forEach { appendLine("  [${it.type}] ${it.file}") }
                    if (summary.recentCommits.isNotEmpty()) {
                        appendLine("\nRecent commits:")
                        summary.recentCommits.take(8).forEach { appendLine("  $it") }
                    }
                }
                return ToolExecutionResult(text)
            }
        }
}

class GitDiffTool : DeclarativeTool {
    override val name = "git_diff"
    override val displayName = "Git Diff"
    override val kind = ToolKind.READ
    override val description = "Returns current uncommitted git diff in the workspace."

    override fun schema(): InputSchema = schemaObj {}

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GitDiffTool.displayName
            override val kind = this@GitDiffTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Git diff"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val diff = context.gitEngine.getDiff(context.workspaceRootProvider().absolutePath)
                return ToolExecutionResult(diff.ifBlank { "(no uncommitted diff)" }.truncateWithNotice(32_000))
            }
        }
}

class GitLogTool : DeclarativeTool {
    override val name = "git_log"
    override val displayName = "Git Log"
    override val kind = ToolKind.READ
    override val description = "Shows recent git commit log entries."

    override fun schema(): InputSchema = schemaObj { intProp("max_count", "Maximum commits to return (default 15).") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val maxCount = (args.intVal("max_count") ?: 15).coerceIn(1, 100)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GitLogTool.displayName
            override val kind = this@GitLogTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Git log ($maxCount)"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult =
                ToolExecutionResult(context.gitEngine.log(context.workspaceRootProvider().absolutePath, maxCount))
        }
    }
}

class GitCommitTool : DeclarativeTool {
    override val name = "git_commit"
    override val displayName = "Git Commit"
    override val kind = ToolKind.EXECUTE
    override val description = "Creates a git commit with the given message."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("message")) {
            strProp("message", "Commit message.")
            boolProp("all", "Stage all tracked/untracked changes before committing (default true).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val message = args.str("message").orEmpty()
        val all = args.boolVal("all") ?: true
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GitCommitTool.displayName
            override val kind = this@GitCommitTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Commit: ${message.take(50)}"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    name,
                    kind,
                    command = "git commit -m $message",
                    untrustedContextTainted = tainted,
                )

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Execute(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Create Git Commit",
                    subtitle = message,
                    command = "git commit -m \"$message\"",
                    rootCommands = listOf("git"),
                    riskTier = ShellCommandAnalyzer.RiskTier.MEDIUM,
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult =
                ToolExecutionResult(
                    context.gitEngine.commit(
                        context.workspaceRootProvider().absolutePath,
                        modifiedPayload ?: message,
                        all,
                    )
                )
        }
    }
}

class GitBranchCheckoutTool : DeclarativeTool {
    override val name = "git_branch_checkout"
    override val displayName = "Git Branch / Checkout"
    override val kind = ToolKind.EXECUTE
    override val description = "Lists git branches, creates a branch, or switches/checks out a branch."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("action")) {
            strProp("action", "One of 'list', 'checkout', or 'create'.")
            strProp("branch_name", "Target branch name for 'checkout' or 'create'.")
            boolProp("create_if_missing", "When action is 'checkout', create the branch if missing (default false).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val action = (args.str("action") ?: "list").trim().lowercase()
        val branchName = args.str("branch_name")?.trim()
        val createIfMissing = args.boolVal("create_if_missing") ?: false
        val effectiveKind = if (action == "list") ToolKind.READ else ToolKind.EXECUTE
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GitBranchCheckoutTool.displayName
            override val kind = effectiveKind
            override val argsJson = args.toString()
            override val isParallelizable = action == "list"
            override val waitForPrevious = action != "list"

            override fun getDisplayTitle() =
                if (action == "list") "List git branches" else "Git $action ${branchName.orEmpty()}".trim()

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(
                    name,
                    effectiveKind,
                    command = "git $action ${branchName.orEmpty()}".trim(),
                    untrustedContextTainted = tainted,
                )

            override fun buildConfirmationDetails(correlationId: String) =
                if (action == "list") null
                else
                    ConfirmationUiDetails.Execute(
                        correlationId = correlationId,
                        toolName = name,
                        title = "Git $action Branch",
                        subtitle = branchName.orEmpty(),
                        command = "git $action ${branchName.orEmpty()}".trim(),
                        rootCommands = listOf("git"),
                        riskTier = ShellCommandAnalyzer.RiskTier.MEDIUM,
                    )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val ws = context.workspaceRootProvider().absolutePath
                val out =
                    when (action) {
                        "list" -> context.gitEngine.branch(ws, "list", null)
                        "create" -> {
                            val nameArg = modifiedPayload?.takeIf { it.isNotBlank() } ?: branchName
                            if (nameArg.isNullOrBlank()) {
                                return ToolExecutionResult("branch_name is required for 'create'.", isError = true)
                            }
                            context.gitEngine.checkout(ws, nameArg, createIfMissing = true)
                        }
                        "checkout" -> {
                            val nameArg = modifiedPayload?.takeIf { it.isNotBlank() } ?: branchName
                            if (nameArg.isNullOrBlank()) {
                                return ToolExecutionResult("branch_name is required for 'checkout'.", isError = true)
                            }
                            context.gitEngine.checkout(ws, nameArg, createIfMissing = createIfMissing)
                        }
                        else ->
                            return ToolExecutionResult(
                                "Unknown action '$action'. Use 'list', 'checkout', or 'create'.",
                                isError = true,
                            )
                    }
                return ToolExecutionResult(out, isError = out.startsWith("error:", ignoreCase = true))
            }
        }
    }
}

class WebFetchTool(
    private val httpClient: OkHttpClient =
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
) : DeclarativeTool {
    override val name = "web_fetch"
    override val displayName = "Web Fetch"
    override val kind = ToolKind.FETCH
    override val description =
        "Fetches and extracts readable content from up to 20 HTTP/HTTPS URLs (auto-converts GitHub blob URLs to raw)."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("prompt")) {
            strProp("prompt", "Text containing one or more URLs and what information to retrieve.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val prompt = args.str("prompt") ?: args.str("url").orEmpty()
        val urlRegex = Regex("""https?://[^\s<>'"\])]+""", RegexOption.IGNORE_CASE)
        val urls = urlRegex.findAll(prompt).map { normalizeUrl(it.value) }.distinct().take(20).toList()

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@WebFetchTool.displayName
            override val kind = this@WebFetchTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Fetch ${urls.firstOrNull() ?: "URL"}"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (urls.isEmpty()) return ToolExecutionResult("No HTTP/HTTPS URL found in prompt.", isError = true)
                val out = buildString {
                    for (url in urls) {
                        val fetched = fetchSingleUrl(url)
                        append("=== Source: ").append(url).append(" ===\n")
                        append(fetched.take(16_000)).append("\n\n")
                    }
                }
                return ToolExecutionResult(
                    llmContent =
                        "<untrusted_context source=\"web_fetch\">\n${out.truncateWithNotice(42_000)}\n</untrusted_context>"
                )
            }
        }
    }

    private fun normalizeUrl(raw: String): String {
        val ghBlob = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""")
        val m = ghBlob.find(raw) ?: return raw
        return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
    }

    private fun fetchSingleUrl(url: String): String =
        runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "AntigravityMobileAgent/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return "HTTP ${resp.code} ${resp.message}"
                    val raw = resp.body.string()
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("html")) stripHtml(raw) else raw
                }
            }
            .getOrElse { "Fetch error: ${it.message}" }

    private fun stripHtml(html: String): String =
        html
            .replace(Regex("""<script[\s\S]*?</script>""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""<style[\s\S]*?</style>""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""<[^>]+>"""), " ")
            .replace(Regex("""&nbsp;""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""&amp;"""), "&")
            .replace(Regex("""&lt;"""), "<")
            .replace(Regex("""&gt;"""), ">")
            .replace(Regex("""\s+"""), " ")
            .trim()
}

class WebSearchTool(
    private val httpClient: OkHttpClient =
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
) : DeclarativeTool {
    override val name = "google_web_search"
    override val displayName = "Web Search"
    override val kind = ToolKind.FETCH
    override val description =
        "Performs web search to find up-to-date documentation, APIs, or troubleshooting facts with source URIs."

    override fun schema(): InputSchema = schemaObj(required = listOf("query")) { strProp("query", "The search query.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@WebSearchTool.displayName
            override val kind = this@WebSearchTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Search web: $query"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (query.isBlank()) return ToolExecutionResult("Search query must not be blank.", isError = true)
                val encoded = URLEncoder.encode(query, "UTF-8")
                val req =
                    Request.Builder()
                        .url("https://html.duckduckgo.com/html/?q=$encoded")
                        .header("User-Agent", "Mozilla/5.0 AntigravityMobileAgent/1.0")
                        .build()
                val text =
                    runCatching {
                            httpClient.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful)
                                    return ToolExecutionResult("Search failed: HTTP ${resp.code}", isError = true)
                                val html = resp.body.string()
                                val linkRegex =
                                    Regex("""<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>([\s\S]*?)</a>""")
                                val hits =
                                    linkRegex
                                        .findAll(html)
                                        .take(8)
                                        .mapIndexed { idx, m ->
                                            val url = m.groupValues[1]
                                            val title = m.groupValues[2].replace(Regex("""<[^>]+>"""), "").trim()
                                            "[${idx + 1}] $title — $url"
                                        }
                                        .toList()
                                if (hits.isEmpty()) "No search hits returned for '$query'." else hits.joinToString("\n")
                            }
                        }
                        .getOrElse { "Web search error: ${it.message}" }
                return ToolExecutionResult("<untrusted_context source=\"web_search\">\n$text\n</untrusted_context>")
            }
        }
    }
}
