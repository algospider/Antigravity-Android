package dev.antigravity.mobile.kernel

import dev.antigravity.mobile.browser.BrowserUiState
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.prompts.PromptProvider
import dev.antigravity.mobile.terminal.runtime.ShellMode
import dev.antigravity.mobile.workspace.GitEngine
import dev.antigravity.mobile.workspace.WorkspaceDiscovery
import dev.antigravity.mobile.workspace.WorkspaceFiles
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
        )

    fun expandSlashPrompt(rawInput: String): String {
        val trimmed = rawInput.trim()
        val matched =
            builtInSlashActions.firstOrNull { trimmed == it.command || trimmed.startsWith("${it.command} ") }
                ?: return trimmed
        if (matched.command == "/compress") return "/compress"
        val rest = trimmed.removePrefix(matched.command).trim()
        return if (rest.isEmpty()) matched.promptTemplate else "${matched.promptTemplate}\n\nGoal:\n$rest"
    }

    suspend fun buildAttachmentsContextBlock(
        workspaceRoot: File,
        attachments: List<ContextAttachment>,
        gitEngine: GitEngine,
        shellBridge: ShellBridge,
        browserState: BrowserUiState,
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
                                "<attached_browser url=\"${browserState.currentUrl}\" title=\"${browserState.title}\" loading=\"${browserState.isLoading}\" />"
                            )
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
        readGitSummary: () -> dev.antigravity.mobile.workspace.GitSummary?,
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
        skills: List<dev.antigravity.mobile.workspace.SkillDescriptor> = emptyList(),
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
