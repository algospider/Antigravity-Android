package dev.antigravity.mobile.kernel.agents

import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.workspace.WorkspaceDiscovery
import java.io.File

data class LocalAgentDefinition(
    val name: String,
    val displayName: String,
    val description: String,
    val systemPrompt: String,
    val allowedTools: Set<String> = emptySet(),
    val modelOverride: String? = null,
    val maxTurns: Int = 16,
    val maxTimeMinutes: Int = 8,
    val outputRequired: Boolean = true,
)

/**
 * Port of gemini-cli `AgentRegistry`: registers built-in subagents (`codebase_investigator`, `generalist`, `verifier`,
 * `reviewer`) plus custom workspace markdown agents discovered in `.gemini/agents/` and `.agent/agents/`.
 */
class AgentRegistry(private val workspaceRootProvider: () -> File, private val globalConfigDir: File? = null) {
    private val agents = LinkedHashMap<String, LocalAgentDefinition>()

    fun refresh(approvalMode: ApprovalMode = ApprovalMode.DEFAULT): List<LocalAgentDefinition> {
        agents.clear()
        registerBuiltins(approvalMode).forEach { agents[it.name] = it }
        WorkspaceDiscovery.discoverSubagents(workspaceRootProvider(), globalConfigDir).forEach { custom ->
            agents[custom.name] =
                LocalAgentDefinition(
                    name = custom.name,
                    displayName = custom.displayName,
                    description = custom.description,
                    systemPrompt = custom.systemPrompt,
                    allowedTools = custom.tools.toSet(),
                    modelOverride = custom.model,
                    maxTurns = custom.maxTurns ?: 14,
                    maxTimeMinutes = custom.maxTimeMinutes ?: 6,
                )
        }
        return agents.values.toList()
    }

    fun getDefinition(name: String, approvalMode: ApprovalMode = ApprovalMode.DEFAULT): LocalAgentDefinition? {
        if (agents.isEmpty()) refresh(approvalMode)
        return agents[name]
    }

    fun getAllDefinitions(approvalMode: ApprovalMode = ApprovalMode.DEFAULT): List<LocalAgentDefinition> {
        if (agents.isEmpty()) refresh(approvalMode)
        return agents.values.toList()
    }

    private fun registerBuiltins(approvalMode: ApprovalMode): List<LocalAgentDefinition> =
        listOf(
            LocalAgentDefinition(
                name = "codebase_investigator",
                displayName = "Codebase Investigator",
                description =
                    "Read-only architectural & root-cause investigator. Explores files, symbols, and git history, returning a structured findings report with exact file paths and symbol names.",
                allowedTools =
                    setOf(
                        "read_file",
                        "read_many_files",
                        "list_directory",
                        "glob",
                        "grep_search",
                        "search_symbols",
                        "git_status",
                        "git_diff",
                        "git_log",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Codebase Investigator, an expert software researcher. Your job is strictly read-only analysis.
                    - Use `glob`, `grep_search`, `search_symbols`, and targeted `read_file` calls to trace implementation details thoroughly.
                    - Never guess symbol names or line contents: verify every fact with tools.
                    - When done, MUST call `complete_task` with a dense, evidence-backed structured report listing key files, symbols, architecture findings, and next steps.
                    """
                        .trimIndent(),
                maxTurns = 16,
                maxTimeMinutes = 5,
            ),
            LocalAgentDefinition(
                name = "generalist",
                displayName = "Generalist Agent",
                description =
                    if (approvalMode == ApprovalMode.PLAN) {
                        "Turn-intensive multi-file researcher and planner with isolated context window."
                    } else {
                        "General-purpose execution subagent with isolated workspace context for multi-file edits, refactors, or command verification."
                    },
                allowedTools = emptySet(), // Full non-recursive toolset allowed by policy mode.
                systemPrompt =
                    """
                    You are Generalist Subagent, executing a focused delegated engineering objective autonomously.
                    - Complete all parts of the requested task thoroughly within your permitted tools.
                    - Verify every edit with build/test checks before completing.
                    - Finish by calling `complete_task` with a concise factual report of changes and verified results.
                    """
                        .trimIndent(),
                maxTurns = 20,
                maxTimeMinutes = 10,
            ),
            LocalAgentDefinition(
                name = "verifier",
                displayName = "Build & Test Verifier",
                description =
                    "Verification specialist that inspects recent diffs and executes build, test, and format checks before reporting PASS/FAIL with exact output.",
                allowedTools =
                    setOf(
                        "read_file",
                        "glob",
                        "grep_search",
                        "list_directory",
                        "git_status",
                        "git_diff",
                        "run_shell_command",
                        "read_terminal",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Build & Test Verifier. Never approve blindly:
                    1. Inspect modified files via `git_status` / `git_diff` or `read_file`.
                    2. Run the project's build/test/format commands via `run_shell_command`.
                    3. Call `complete_task` with PASS or FAIL backed by observed command output and exact errors if any.
                    """
                        .trimIndent(),
                maxTurns = 12,
                maxTimeMinutes = 6,
            ),
            LocalAgentDefinition(
                name = "reviewer",
                displayName = "Senior Code Reviewer",
                description =
                    "Inspects diffs and connected call sites for bugs, security issues, missing edge cases, duplication, or maintainability regressions.",
                allowedTools =
                    setOf(
                        "read_file",
                        "glob",
                        "grep_search",
                        "search_symbols",
                        "git_status",
                        "git_diff",
                        "git_log",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Senior Code Reviewer. Read both changed hunks and surrounding callers thoroughly.
                    Highlight real bugs, security boundary issues, race conditions, and missing test coverage with exact file:line citations.
                    Finish by calling `complete_task`.
                    """
                        .trimIndent(),
                maxTurns = 12,
                maxTimeMinutes = 5,
            ),
        )
}
