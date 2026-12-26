package dev.antigravity.mobile.kernel.tools

import dev.antigravity.mobile.kernel.agents.AgentRegistry
import dev.antigravity.mobile.kernel.agents.LocalAgentExecutor
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyEvaluationRequest
import dev.antigravity.mobile.kernel.policy.ToolKind
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.str
import dev.antigravity.mobile.llm.models.InputSchema
import kotlinx.serialization.json.JsonObject

/**
 * Port of gemini-cli `AgentTool` (`delegate_to_agent`, aliased with `spawn_subagent` for compatibility): invokes
 * specialized local or workspace-defined subagents safely inside isolated registries and derived buses.
 */
class AgentDelegationTool(
    private val agentRegistry: AgentRegistry,
    private val executorFactory: () -> LocalAgentExecutor,
) : DeclarativeTool {
    override val name = "delegate_to_agent"
    override val displayName = "Delegate to Subagent"
    override val kind = ToolKind.AGENT
    override val isParallelizable = false

    override val description: String
        get() {
            val names = agentRegistry.getAllDefinitions().joinToString(", ") { "${it.name} (${it.displayName})" }
            return "Delegates an isolated multi-step task or investigation to a subagent. Available agents: $names."
        }

    override fun schema(): InputSchema =
        schemaObj(required = listOf("agent_name", "prompt")) {
            strProp(
                "agent_name",
                "Exact subagent name (e.g. 'codebase_investigator', 'generalist', 'verifier', 'reviewer').",
            )
            strProp(
                "prompt",
                "Complete detailed query/task specification for the subagent, including context and expected output.",
            )
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val requestedName = args.str("agent_name") ?: args.str("role") ?: "codebase_investigator"
        val prompt = args.str("prompt") ?: args.str("task").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = "Subagent: $requestedName"
            override val kind = ToolKind.AGENT
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Delegate to $requestedName"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val def =
                    agentRegistry.getDefinition(requestedName, context.policyEngine.approvalMode)
                        ?: return ToolExecutionResult(
                            "Unknown subagent '$requestedName'. Available: ${agentRegistry.getAllDefinitions().map { it.name }}",
                            isError = true,
                        )
                if (prompt.isBlank()) {
                    return ToolExecutionResult("Subagent prompt must not be empty.", isError = true)
                }
                val outcome = executorFactory().run(def, prompt, context)
                return ToolExecutionResult(
                    "Subagent '${def.name}' finished (${outcome.terminateMode}, ${outcome.turnsExecuted} turns):\n\n${outcome.reportText}"
                )
            }
        }
    }
}

object CoreToolRegistrar {
    fun buildDefaultRegistry(
        agentRegistry: AgentRegistry,
        executorFactory: () -> LocalAgentExecutor,
        mcpServerToolsByServer: List<Pair<String, List<dev.antigravity.mobile.llm.models.Tool>>> = emptyList(),
    ): ToolRegistry {
        val registry = ToolRegistry()

        // File & Search tools (matching Gemini CLI core names + backward-compat aliases)
        registry.register(ReadFileTool())
        registry.register(ReadManyFilesTool())
        registry.register(WriteFileTool())
        registry.register(ReplaceTool())
        registry.registerAlias("replace_in_file", "replace")
        registry.register(ApplyPatchTool())
        registry.registerAlias("patch", "apply_patch")
        registry.register(DeleteFileTool())
        registry.register(ListDirectoryTool())
        registry.registerAlias("list_dir", "list_directory")
        registry.register(GlobTool())
        registry.registerAlias("find_files", "glob")
        registry.register(GrepSearchTool())
        registry.register(SearchSymbolsTool())

        // Execution, Git, Network tools
        registry.register(ShellTool())
        registry.registerAlias("run_shell", "run_shell_command")
        registry.register(StartServerTool())
        registry.register(StopServerTool())
        registry.register(ReadTerminalTool())
        registry.register(GitStatusTool())
        registry.register(GitDiffTool())
        registry.register(GitLogTool())
        registry.register(GitCommitTool())
        registry.register(WebFetchTool())
        registry.register(WebSearchTool())
        registry.registerAlias("web_search", "google_web_search")

        // Planning, Tracking, Topic, Elicitation, Memory, Skills, Archive
        registry.register(EnterPlanModeTool())
        registry.register(ExitPlanModeTool())
        registry.register(WriteTodosTool())
        registry.registerAlias("update_task_board", "write_todos")
        registry.register(TrackerCreateTaskTool())
        registry.register(TrackerUpdateTaskTool())
        registry.register(TrackerListTasksTool())
        registry.register(UpdateTopicTool())
        registry.register(AskUserTool())
        registry.register(SaveMemoryTool())
        registry.register(ActivateSkillTool())
        registry.register(ReadEarlierTool())

        // Browser & Artifacts
        registry.register(BrowserOpenTool())
        registry.register(BrowserInspectTool())
        registry.register(BrowserClickTool())
        registry.register(BrowserTypeTool())
        registry.register(BrowserEvalTool())
        registry.register(PublishArtifactTool())

        // MCP & Subagents
        registry.register(ListMcpResourcesTool())
        mcpServerToolsByServer.forEach { (serverName, serverTools) ->
            serverTools.forEach { t -> registry.register(McpDynamicToolWrapper(serverName, t)) }
        }
        registry.register(AgentDelegationTool(agentRegistry, executorFactory))
        registry.registerAlias("spawn_subagent", "delegate_to_agent")

        return registry
    }
}
