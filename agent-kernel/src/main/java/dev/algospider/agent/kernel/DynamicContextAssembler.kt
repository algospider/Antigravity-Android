package dev.algospider.agent.kernel

import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.prompts.PromptProvider
import dev.algospider.agent.mcp.McpDiscoveredPrompt
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File

object DynamicContextAssembler {
    val builtInSlashActions =
        listOf(
            SlashAction(
                command = "/plan",
                title = "Implementation Plan",
                description =
                    "Enter read-only Plan Mode, inspect the codebase, write a markdown plan & request approval",
                promptTemplate =
                    "Enter Plan Mode (`enter_plan_mode`), inspect all relevant files thoroughly, write a detailed implementation plan under plans/ (or publish_artifact), and call `exit_plan_mode` for approval.",
            ),
            SlashAction(
                command = "/fix",
                title = "Diagnose & Fix",
                description = "Reproduce failure, identify root cause, fix & verify with build/tests",
                promptTemplate =
                    "Inspect workspace git/files and terminal output, reproduce the failure systematically, apply the minimal root-cause fix using `replace`, and run verification tests/builds.",
            ),
            SlashAction(
                command = "/browser",
                title = "Live Browser Verify",
                description = "Start preview server, open embedded browser, inspect DOM and verify UI",
                promptTemplate =
                    "Start or connect to the preview server, open it in the embedded browser, inspect the rendered DOM & console, verify interactions, and publish a walkthrough artifact.",
            ),
            SlashAction(
                command = "/review",
                title = "Diff & Security Review",
                description = "Delegate or audit modified files and git diff for bugs, regressions, and edge cases",
                promptTemplate =
                    "Inspect `git_status`, `git_diff`, and related callers (or run the `reviewer` subagent) to produce a concrete engineering review report.",
            ),
            SlashAction(
                command = "/delegate",
                title = "Delegate to Subagent",
                description = "Run isolated investigation, build verification, or multi-file batch task in a subagent",
                promptTemplate =
                    "Use `delegate_to_agent` (`codebase_investigator`, `generalist`, `verifier`, or `reviewer`) to complete this task cleanly and report verified results.",
            ),
            SlashAction(
                command = "/compress",
                title = "Compress Context",
                description = "Archive older turns on disk and compact history into a structured <state_snapshot>",
                promptTemplate = "/compress",
            ),
            SlashAction(
                command = "/init",
                title = "Generate GEMINI.md",
                description = "Analyze workspace architecture and create/update root GEMINI.md project instructions",
                promptTemplate =
                    "Explore the repository structure, build files, modules, and conventions, then write a concise, high-signal root `GEMINI.md` file documenting build commands, architecture, and rules.",
            ),
            SlashAction(
                command = "/walkthrough",
                title = "Verification Walkthrough",
                description = "Run final build/test checks and emit a proof-backed walkthrough artifact",
                promptTemplate =
                    "Run build/test verification commands and publish a walkthrough artifact citing only verified symbols, diffs, and observed outputs.",
            ),
            SlashAction(
                command = "/verify",
                title = "RETRACE Diff Audit",
                description = "Run RETRACE build, diagnostics, caller & diff checks across changed files",
                promptTemplate =
                    "Inspect `git_status` and `git_diff`, trace callers of modified symbols via `find_references`, run `run_diagnostics` and project tests/lint via `run_shell_command`, and report verified PASS/FAIL findings.",
            ),
        )

    fun buildAllSlashActions(
        workspaceRoot: File,
        globalConfigDir: File? = null,
        mcpPrompts: List<McpDiscoveredPrompt> = emptyList(),
    ): List<SlashAction> {
        val byCmd = LinkedHashMap<String, SlashAction>()
        builtInSlashActions.forEach { byCmd[it.command] = it }

        val custom = WorkspaceDiscovery.discoverCustomCommands(workspaceRoot, globalConfigDir)
        val globalPrefix = globalConfigDir?.let { runCatching { it.canonicalPath }.getOrNull() }
        for (item in custom) {
            val cmd = "/" + item.command.trimStart('/')
            if (cmd in byCmd) continue
            val isGlobal =
                item.sourceKind.equals("Global", ignoreCase = true) ||
                    (globalPrefix != null && item.sourcePath.startsWith(globalPrefix))
            byCmd[cmd] =
                SlashAction(
                    command = cmd,
                    title = item.title,
                    description = item.description,
                    promptTemplate = item.promptTemplate,
                    source = if (isGlobal) SlashCommandSource.GLOBAL_COMMAND else SlashCommandSource.WORKSPACE_WORKFLOW,
                )
        }

        for (prompt in mcpPrompts) {
            val cmd = "/" + prompt.slashCommand.trimStart('/')
            if (cmd in byCmd) continue
            val argsNote =
                prompt.arguments
                    .joinToString(", ") { a -> if (a.required) "${a.name}*" else a.name }
                    .takeIf { it.isNotEmpty() }
            val desc = buildString {
                append("[MCP:${prompt.serverName}] ")
                append(prompt.description.ifBlank { prompt.name })
                if (argsNote != null) append(" (args: $argsNote)")
            }
            byCmd[cmd] =
                SlashAction(
                    command = cmd,
                    title = prompt.title?.takeIf { it.isNotBlank() } ?: prompt.name,
                    description = desc,
                    promptTemplate = "",
                    source = SlashCommandSource.MCP_PROMPT,
                    mcpServerId = prompt.serverId,
                    mcpPromptName = prompt.name,
                )
        }
        return byCmd.values.toList()
    }

    fun expandSlashPrompt(rawInput: String): String {
        val trimmed = rawInput.trim()
        val matched =
            builtInSlashActions.firstOrNull { trimmed == it.command || trimmed.startsWith("${it.command} ") }
                ?: return trimmed
        if (matched.command == "/compress") return "/compress"
        val rest = trimmed.removePrefix(matched.command).trim()
        return if (rest.isEmpty()) matched.promptTemplate else "${matched.promptTemplate}\n\nGoal:\n$rest"
    }

    suspend fun expandSlashCommand(
        rawInput: String,
        workspaceRoot: File,
        globalConfigDir: File? = null,
        mcpBridge: McpBridge? = null,
    ): String {
        val trimmed = rawInput.trim()
        val mcpPrompts = mcpBridge?.getDiscoveredPrompts().orEmpty()
        val actions = buildAllSlashActions(workspaceRoot, globalConfigDir, mcpPrompts)
        val matched =
            actions.firstOrNull { trimmed == it.command || trimmed.startsWith("${it.command} ") }
                ?: return expandAtFileMentions(trimmed, workspaceRoot)
        if (matched.command == "/compress") return "/compress"
        val rest = trimmed.removePrefix(matched.command).trim()

        if (
            matched.source == SlashCommandSource.MCP_PROMPT &&
                matched.mcpServerId != null &&
                matched.mcpPromptName != null &&
                mcpBridge != null
        ) {
            val schemaArgs =
                mcpPrompts
                    .firstOrNull { it.serverId == matched.mcpServerId && it.name == matched.mcpPromptName }
                    ?.arguments
                    .orEmpty()
            val argMap = parsePromptArguments(rest, schemaArgs.map { it.name })
            val rendered = mcpBridge.getPrompt(matched.mcpServerId, matched.mcpPromptName, argMap).getOrNull()
            if (!rendered.isNullOrBlank()) {
                return expandAtFileMentions(rendered, workspaceRoot)
            }
        }

        val expandedTemplate =
            if (matched.promptTemplate.contains("{{args}}")) {
                matched.promptTemplate.replace("{{args}}", rest)
            } else if (rest.isEmpty()) {
                matched.promptTemplate
            } else {
                "${matched.promptTemplate}\n\nGoal:\n$rest"
            }
        return expandAtFileMentions(expandedTemplate, workspaceRoot)
    }

    private val atFileRegex = Regex("""@\{([^}\n]+)\}""")

    private fun expandAtFileMentions(text: String, workspaceRoot: File): String {
        if (!text.contains("@{")) return text
        val canonicalRoot = runCatching { workspaceRoot.canonicalFile }.getOrElse { workspaceRoot.absoluteFile }
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
        return atFileRegex.replace(text) { m ->
            val rel = m.groupValues[1].trim()
            if (rel.isEmpty()) return@replace m.value
            val resolved = runCatching { File(canonicalRoot, rel).canonicalFile }.getOrNull() ?: return@replace m.value
            val inRoot = resolved.path == canonicalRoot.path || resolved.path.startsWith(rootPrefix)
            if (!inRoot || !resolved.exists() || !resolved.isFile) {
                return@replace "<attached_file path=\"$rel\">(not found in workspace)</attached_file>"
            }
            val snippet = WorkspaceFiles.readFileSlice(canonicalRoot, rel, 1, 260) ?: "(unable to read $rel)"
            "\n<attached_file path=\"$rel\">\n$snippet\n</attached_file>\n"
        }
    }

    private fun parsePromptArguments(rawArgs: String, expectedNames: List<String>): Map<String, String> {
        if (rawArgs.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val tokenRegex = Regex("""(\w+)=("([^"]*)"|'([^']*)'|(\S+))""")
        var leftover = rawArgs
        tokenRegex.findAll(rawArgs).forEach { m ->
            val key = m.groupValues[1]
            val value = m.groupValues[3].ifEmpty { m.groupValues[4].ifEmpty { m.groupValues[5] } }
            out[key] = value
        }
        leftover = tokenRegex.replace(leftover, "").trim()
        if (leftover.isNotEmpty() && expectedNames.isNotEmpty()) {
            val remainingNames = expectedNames.filterNot { it in out }
            if (remainingNames.size == 1) {
                out[remainingNames.first()] = leftover
            } else if (remainingNames.isNotEmpty()) {
                val words = leftover.split(Regex("\\s+"))
                remainingNames.zip(words).forEach { (k, v) -> out[k] = v }
            }
        }
        return out
    }

    suspend fun buildAttachmentsContextBlock(
        workspaceRoot: File,
        attachments: List<ContextAttachment>,
        gitEngine: GitEngine,
        shellBridge: ShellBridge,
        browserState: BrowserUiState,
        mcpBridge: McpBridge? = null,
        checkpointService: CheckpointService? = null,
    ): String {
        if (attachments.isEmpty()) return ""
        return buildString {
                for (att in attachments) {
                    when (att.kind) {
                        ContextAttachmentKind.FILE -> {
                            val rel = att.refPath ?: att.label
                            val content = WorkspaceFiles.readFileSlice(workspaceRoot, rel, 1, 220)
                            appendLine("<attached_file path=\"$rel\">")
                            appendLine(content ?: "(unable to read $rel)")
                            appendLine("</attached_file>")
                        }
                        ContextAttachmentKind.TERMINAL -> {
                            val tail = shellBridge.getRecentTranscript(80)
                            appendLine("<attached_terminal>")
                            appendLine(tail.ifBlank { "(empty terminal output)" })
                            appendLine("</attached_terminal>")
                        }
                        ContextAttachmentKind.BROWSER -> {
                            appendLine(
                                "<attached_browser url=\"${browserState.currentUrl}\" title=\"${browserState.title}\" loading=\"${browserState.isLoading}\">"
                            )
                            val reader = browserState.readerPage
                            if (reader != null && reader.markdown.isNotBlank()) {
                                appendLine("<extracted_markdown>")
                                appendLine(reader.markdown.take(6_000))
                                appendLine("</extracted_markdown>")
                            }
                            val report = browserState.searchReport
                            if (report != null && report.hits.isNotEmpty() && browserState.showSearchResults) {
                                appendLine("<search_results query=\"${report.query}\" engine=\"${report.engineKey}\">")
                                report.hits.take(6).forEachIndexed { idx, h ->
                                    appendLine("[${idx + 1}] ${h.title} — ${h.url}")
                                }
                                appendLine("</search_results>")
                            }
                            appendLine("</attached_browser>")
                        }
                        ContextAttachmentKind.CHANGES -> {
                            val summary = gitEngine.inspectSummary(workspaceRoot.absolutePath)
                            appendLine("<attached_git_changes branch=\"${summary.branch}\">")
                            summary.changes.take(40).forEach { appendLine("${it.type}: ${it.file}") }
                            if (summary.diffText.isNotBlank()) {
                                appendLine(summary.diffText.take(4000))
                            }
                            appendLine("</attached_git_changes>")
                        }
                        ContextAttachmentKind.MCP_RESOURCE -> {
                            val rawRef = att.refPath.orEmpty()
                            val sepIdx = rawRef.indexOf('|')
                            val (srv, uri) =
                                if (sepIdx > 0) {
                                    rawRef.substring(0, sepIdx) to rawRef.substring(sepIdx + 1)
                                } else {
                                    val found =
                                        mcpBridge
                                            ?.getDiscoveredResources()
                                            ?.firstOrNull { it.uri == rawRef }
                                            ?.serverId
                                            .orEmpty()
                                    found to rawRef
                                }
                            val body =
                                if (srv.isNotBlank() && uri.isNotBlank() && mcpBridge != null) {
                                    mcpBridge.readResource(srv, uri).getOrElse { "Error: ${it.message}" }
                                } else {
                                    "(MCP resource unavailable: $rawRef)"
                                }
                            appendLine("<attached_mcp_resource server=\"$srv\" uri=\"$uri\">")
                            appendLine(body.take(8000))
                            appendLine("</attached_mcp_resource>")
                        }
                        ContextAttachmentKind.CHECKPOINT -> {
                            val cpId = att.refPath ?: att.label
                            val cp = checkpointService?.listCheckpoints()?.firstOrNull { it.id == cpId }
                            appendLine("<attached_checkpoint id=\"$cpId\" label=\"${cp?.label ?: att.label}\">")
                            if (cp != null) {
                                appendLine("trackedFiles=${cp.files.size}, auto=${cp.isAuto}")
                                cp.files.take(30).forEach { appendLine("- ${it.relativePath}") }
                            } else {
                                appendLine("(checkpoint metadata unavailable)")
                            }
                            appendLine("</attached_checkpoint>")
                        }
                    }
                }
            }
            .trim()
    }

    private val ansiRegex = Regex("""\u001B\[[0-9;]*[A-Za-z]""")

    fun buildPromptWithContext(
        userText: String,
        attachments: List<ContextAttachment>,
        readFile: (String) -> String?,
        readTerminal: () -> String,
        readBrowserState: () -> String,
        readGitSummary: () -> dev.algospider.agent.workspace.GitSummary?,
    ): String {
        val expanded = expandSlashPrompt(userText)
        if (attachments.isEmpty()) return expanded
        val ctx = buildString {
            appendLine("<attached_context>")
            for (att in attachments) {
                when (att.kind) {
                    ContextAttachmentKind.FILE -> {
                        val rel = att.refPath ?: att.label
                        appendLine("<file path=\"$rel\">")
                        appendLine(readFile(rel) ?: "(unable to read $rel)")
                        appendLine("</file>")
                    }
                    ContextAttachmentKind.TERMINAL -> {
                        appendLine("<terminal>")
                        appendLine(ansiRegex.replace(readTerminal(), ""))
                        appendLine("</terminal>")
                    }
                    ContextAttachmentKind.BROWSER -> {
                        val b = readBrowserState()
                        if (b.isNotBlank()) appendLine("<browser>$b</browser>")
                    }
                    ContextAttachmentKind.CHANGES -> {
                        val g = readGitSummary()
                        if (g != null) {
                            appendLine("<git branch=\"${g.branch}\">")
                            g.changes.take(40).forEach { appendLine("${it.type}: ${it.file}") }
                            appendLine("</git>")
                        }
                    }
                    ContextAttachmentKind.MCP_RESOURCE -> {
                        appendLine("<mcp_resource ref=\"${att.refPath ?: att.label}\" />")
                    }
                    ContextAttachmentKind.CHECKPOINT -> {
                        appendLine("<checkpoint id=\"${att.refPath ?: att.label}\" label=\"${att.label}\" />")
                    }
                }
            }
            append("</attached_context>")
        }
        return "$ctx\n\n$expanded"
    }

    /** Kept for external callers & tests; internally delegates to [buildAttachmentsContextBlock] + raw user prompt. */
    suspend fun buildPromptWithContext(
        userText: String,
        attachments: List<ContextAttachment>,
        workspaceRoot: File,
        gitEngine: GitEngine,
        shellBridge: ShellBridge,
        browserState: BrowserUiState,
    ): String {
        val expanded = expandSlashPrompt(userText)
        val attBlock =
            buildAttachmentsContextBlock(
                workspaceRoot = workspaceRoot,
                attachments = attachments,
                gitEngine = gitEngine,
                shellBridge = shellBridge,
                browserState = browserState,
            )
        return if (attBlock.isBlank()) expanded else "$attBlock\n\n$expanded"
    }

    fun buildSystemPrompt(
        workspaceRoot: File,
        mode: AgentMode,
        autonomyPolicy: AutonomyPolicy,
        shellMode: ShellMode,
        skills: List<dev.algospider.agent.workspace.SkillDescriptor> = emptyList(),
        instructionFiles: List<Pair<String, String>> = emptyList(),
    ): String {
        val mappedMode =
            if (mode == AgentMode.PLANNING && autonomyPolicy == AutonomyPolicy.ASK_MUTATIONS) {
                ApprovalMode.PLAN
            } else {
                autonomyPolicy.toApprovalMode(mode)
            }
        val extraMemory = buildString {
            instructionFiles.forEach { (p, content) -> appendLine("### $p\n$content") }
            WorkspaceDiscovery.discoverProjectMemory(workspaceRoot).forEach {
                appendLine("### [${it.scope}] ${it.filePath}\n${it.content}")
            }
        }
        val skillsXml =
            if (skills.isEmpty()) ""
            else
                skills.joinToString("\n", "<available_skills>\n", "\n</available_skills>") {
                    "<skill name=\"${it.name}\">${it.description}</skill>"
                }
        return PromptProvider.getCoreSystemPrompt(
            PromptProvider.SystemPromptConfig(
                interactive = true,
                approvalMode = mappedMode,
                memoryMarkdown = extraMemory,
                skillsXml = skillsXml,
                shellEnvironmentLabel = "Android ${shellMode.name}",
                workspacePath = workspaceRoot.absolutePath,
                isGitRepo = File(workspaceRoot, ".git").exists(),
            )
        )
    }
}
