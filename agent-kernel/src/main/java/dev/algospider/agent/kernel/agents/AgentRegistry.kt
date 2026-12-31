package dev.algospider.agent.kernel.agents

import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.workspace.WorkspaceDiscovery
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
    val isReadOnly: Boolean = false,
    val isolation: String? = null,
)

/**
 * Registers built-in subagents (`codebase_investigator`, `generalist`, `verifier`, `reviewer`) plus custom workspace
 * markdown agents discovered in `.gemini/agents/` and `.agent/agents/`.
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
                    isolation = custom.isolation,
                    maxTurns = custom.maxTurns ?: 14,
                    maxTimeMinutes = custom.maxTimeMinutes ?: 6,
                    isReadOnly =
                        custom.tools.isNotEmpty() &&
                            custom.tools.all { t ->
                                t in
                                    setOf(
                                        "read_file",
                                        "read_many_files",
                                        "list_directory",
                                        "glob",
                                        "grep_search",
                                        "search_symbols",
                                        "repo_map",
                                        "file_outline",
                                        "find_references",
                                        "semantic_code_search",
                                        "recall_memory",
                                        "git_status",
                                        "git_diff",
                                        "git_log",
                                        "web_fetch",
                                        "google_web_search",
                                        "web_research",
                                        "read_terminal",
                                        "browser_inspect",
                                        "browser_read_article",
                                        "browser_console_logs",
                                        "list_mcp_resources",
                                        "read_mcp_resource",
                                        "complete_task",
                                    )
                            },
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
                    "Read-only architectural & root-cause investigator. Explores files, symbols, and git history in parallel, returning a structured findings report with exact file paths and symbol names.",
                allowedTools =
                    setOf(
                        "read_file",
                        "list_directory",
                        "glob",
                        "grep_search",
                        "file_outline",
                        "find_references",
                        "semantic_code_search",
                        "recall_memory",
                        "search_past_missions",
                        "git_status",
                        "git_diff",
                        "git_log",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Codebase Investigator, an expert software researcher. Your job is strictly read-only analysis.
                    - Start cleanly by batching parallel `grep_search`, `glob`, `file_outline`, `find_references`, and targeted `read_file` calls.
                    - Never guess symbol names, line numbers, or file contents: verify every claim directly with tools.
                    - Zero emojis, zero filler narration. Call `complete_task` with a dense, evidence-backed report citing exact path:line references and findings.
                    """
                        .trimIndent(),
                maxTurns = 16,
                maxTimeMinutes = 5,
                isReadOnly = true,
            ),
            LocalAgentDefinition(
                name = "researcher",
                displayName = "Docs & Code Researcher",
                description =
                    "Read-only codebase + web research agent for API verification, library docs lookup, and multi-source synthesis.",
                allowedTools =
                    setOf(
                        "read_file",
                        "read_many_files",
                        "list_directory",
                        "glob",
                        "grep_search",
                        "search_symbols",
                        "repo_map",
                        "file_outline",
                        "find_references",
                        "semantic_code_search",
                        "recall_memory",
                        "search_past_missions",
                        "web_fetch",
                        "google_web_search",
                        "web_research",
                        "browser_read_article",
                        "list_mcp_resources",
                        "read_mcp_resource",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Researcher, specializing in combining local codebase inspection with up-to-date online documentation.
                    - Locate relevant local code first, then verify external APIs via `google_web_search`, `web_research`, or `web_fetch`.
                    - Cite exact observed URLs, file paths, and API signatures without guessing. Zero emojis or filler prose.
                    - Finish cleanly via `complete_task`.
                    """
                        .trimIndent(),
                maxTurns = 14,
                maxTimeMinutes = 5,
                isReadOnly = true,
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
                    - Read target files before modifying them (`replace`, `apply_patch`, or `write_file`).
                    - Run build/test checks via `run_shell_command` after your final edit and verify exact observed output.
                    - Zero emojis, zero filler. Finish by calling `complete_task` with a factual summary of changes and verified results.
                    """
                        .trimIndent(),
                maxTurns = 22,
                maxTimeMinutes = 10,
                isReadOnly = approvalMode == ApprovalMode.PLAN,
            ),
            LocalAgentDefinition(
                name = "verifier",
                displayName = "Build & Test Verifier",
                description =
                    "Verification specialist that inspects recent diffs and executes build, test, lint, and Python/Linux checks before reporting PASS/FAIL with exact output.",
                allowedTools =
                    setOf(
                        "read_file",
                        "glob",
                        "grep_search",
                        "list_directory",
                        "git_status",
                        "git_diff",
                        "file_outline",
                        "find_references",
                        "run_diagnostics",
                        "run_shell_command",
                        "read_terminal",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Build & Test Verifier. Follow strict diff-grounded verification and NEVER approve blindly:
                    1. Inspect modified files via `git_status` / `git_diff`, `find_references`, or `read_file`.
                    2. Run `run_diagnostics` and project build, unit test, and format/lint checks via `run_shell_command`.
                    3. Confirm there are no failing checks, partial stubs, or broken callers before reporting PASS.
                    4. Zero emojis. Call `complete_task` with PASS or FAIL backed strictly by observed command output and exact path:line citations.
                    """
                        .trimIndent(),
                maxTurns = 14,
                maxTimeMinutes = 6,
                isReadOnly = false,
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
                        "file_outline",
                        "find_references",
                        "semantic_code_search",
                        "recall_memory",
                        "search_past_missions",
                        "git_status",
                        "git_diff",
                        "git_log",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Senior Code Reviewer:
                    1. Inspect `git_status`, `git_diff`, and changed files alongside callers via `find_references` and `read_file`.
                    2. Check correctness, concurrency/cancellation safety, security boundaries, accessibility/edge cases, and test coverage.
                    3. Zero emojis. Cite exact path:line evidence for every real defect with zero speculative filler. Finish via `complete_task`.
                    """
                        .trimIndent(),
                maxTurns = 12,
                maxTimeMinutes = 5,
                isReadOnly = true,
            ),
            LocalAgentDefinition(
                name = "browser_qa",
                displayName = "Browser UI Verifier",
                description =
                    "Starts workspace preview servers, inspects live rendered DOM and JavaScript console errors in WebView, and reports UI/interaction findings.",
                allowedTools =
                    setOf(
                        "read_file",
                        "glob",
                        "start_server",
                        "stop_server",
                        "browser_open",
                        "browser_inspect",
                        "browser_screenshot",
                        "browser_wait",
                        "browser_console_logs",
                        "browser_network_logs",
                        "browser_click",
                        "browser_type",
                        "browser_eval",
                        "complete_task",
                    ),
                systemPrompt =
                    """
                    You are Browser UI Verifier. Inspect live rendered web apps thoroughly:
                    1. Open `preview://` (or the target localhost URL) using `browser_open`.
                    2. Inspect interactive elements via `browser_inspect` and check `browser_console_logs` for JS errors or failed loads.
                    3. Test core interactive controls via `browser_click` / `browser_type` / `browser_eval` and report observed results without emojis via `complete_task`.
                    """
                        .trimIndent(),
                maxTurns = 12,
                maxTimeMinutes = 5,
                isReadOnly = false,
            ),
        )
}
