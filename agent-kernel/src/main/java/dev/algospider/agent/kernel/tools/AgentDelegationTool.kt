package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.agents.LocalAgentExecutor
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.mcp.McpToolHints
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Delegates tasks (`delegate_to_agent`, aliased with `spawn_subagent` for compatibility) to specialized local or
 * workspace-defined subagents safely inside isolated registries and derived buses.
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
                "Exact subagent name (e.g. 'codebase_investigator', 'researcher', 'generalist', 'verifier', 'browser_qa', 'reviewer').",
            )
            strProp(
                "prompt",
                "Complete detailed query/task specification for the subagent, including context and expected output.",
            )
            boolProp(
                "wait_for_previous",
                "Optional: set false to run concurrently with other read-only subagent calls in the same turn.",
            )
            strProp(
                "isolation",
                "Optional: 'worktree' to isolate edits in an independent git worktree / shadow-copy branch, or 'none'.",
            )
            boolProp(
                "run_in_background",
                "Optional: set true to launch the subagent asynchronously and return immediately with a task id. A <background-result kind=\"subagent\"> notice is injected when it finishes; use check_subagent_task / cancel_subagent_task instead of polling.",
            )
            strProp("description", "Optional short label for the background task (3-6 words).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val requestedName = args.str("agent_name") ?: args.str("role") ?: "codebase_investigator"
        val prompt = args.str("prompt") ?: args.str("task").orEmpty()
        val isolation = args.str("isolation")
        val runInBackground = (args["run_in_background"] as? JsonPrimitive)?.booleanOrNull ?: false
        val description = args.str("description").orEmpty()
        val def = agentRegistry.getDefinition(requestedName, context.policyEngine.approvalMode)
        val waitPrev = (args["wait_for_previous"] as? JsonPrimitive)?.booleanOrNull ?: (def?.isReadOnly != true)
        val parallelSafe = runInBackground || ((def?.isReadOnly == true) && !waitPrev)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = "Subagent: $requestedName"
            override val kind = ToolKind.AGENT
            override val argsJson = args.toString()
            override val isParallelizable = parallelSafe
            override val waitForPrevious = if (runInBackground) false else waitPrev

            override fun getDisplayTitle() =
                if (runInBackground) "Background delegate to $requestedName" else "Delegate to $requestedName"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val activeDef =
                    agentRegistry.getDefinition(requestedName, context.policyEngine.approvalMode)
                        ?: return ToolExecutionResult(
                            "Unknown subagent '$requestedName'. Available: ${agentRegistry.getAllDefinitions().map { it.name }}",
                            isError = true,
                        )
                if (prompt.isBlank()) {
                    return ToolExecutionResult("Subagent prompt must not be empty.", isError = true)
                }
                if (runInBackground) {
                    val service =
                        context.backgroundSubagentService
                            ?: return ToolExecutionResult(
                                "Background subagent execution is not available in this runtime.",
                                isError = true,
                            )
                    val task =
                        service.launch(
                            definition = activeDef,
                            prompt = prompt,
                            description = description,
                            parentContext = context,
                            executor = executorFactory(),
                            isolationOverride = isolation,
                        )
                    context.onFocusChanged("Background: ${task.description.take(32)}")
                    return ToolExecutionResult(
                        "Subagent '${activeDef.name}' started in background as task ${task.id} (session ${task.sessionId}).\n" +
                            "Status: RUNNING. Do NOT sleep, poll, or proactively wait for it. Continue other work; when it finishes a <background-result kind=\"subagent\"> notification will arrive automatically.\n" +
                            "Use check_subagent_task(task_id=\"${task.id}\") for status or cancel_subagent_task(task_id=\"${task.id}\") to stop it."
                    )
                }
                if (!parallelSafe) {
                    context.onFocusChanged("Delegating to ${activeDef.displayName}")
                }
                val outcome = executorFactory().run(activeDef, prompt, context, isolationOverride = isolation)
                return ToolExecutionResult(
                    "Subagent '${activeDef.name}' finished (${outcome.terminateMode}, ${outcome.turnsExecuted} turns):\n\n${outcome.reportText}"
                )
            }
        }
    }
}

/**
 * Concurrent multi-subagent fan-out tool (aliases `dispatch_parallel_subagents`): executes up to 6 independent subagent
 * briefs simultaneously under isolated observers and aggregates every structured report.
 */
class ParallelAgentsTool(
    private val agentRegistry: AgentRegistry,
    private val executorFactory: () -> LocalAgentExecutor,
) : DeclarativeTool {
    override val name = "dispatch_parallel_agents"
    override val displayName = "Dispatch Parallel Subagents"
    override val kind = ToolKind.AGENT
    override val isParallelizable = false

    override val description: String
        get() {
            val names = agentRegistry.getAllDefinitions().joinToString(", ") { it.name }
            return "Runs 1 to 6 independent subagent tasks concurrently in parallel and returns all reports together. Available agents: $names."
        }

    override fun schema(): InputSchema =
        schemaObj(required = listOf("tasks")) {
            putJsonObject("tasks") {
                put("type", "array")
                put(
                    "description",
                    "List of 1..6 subagent tasks executed concurrently: [{\"agent_name\":\"...\",\"prompt\":\"...\",\"isolation\":\"worktree|none\"}].",
                )
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        strProp(
                            "agent_name",
                            "Subagent role name (e.g. 'codebase_investigator', 'researcher', 'reviewer', 'browser_qa').",
                        )
                        strProp("prompt", "Complete self-contained task prompt and expected output.")
                        strProp(
                            "isolation",
                            "Optional: 'worktree' or 'none'. Writable parallel tasks auto-enable 'worktree' isolation.",
                        )
                    }
                }
            }
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawTasks = parseTaskSpecs(args)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ParallelAgentsTool.displayName
            override val kind = this@ParallelAgentsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Parallel subagents (${rawTasks.size.coerceAtLeast(1)})"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (rawTasks.isEmpty()) {
                    return ToolExecutionResult(
                        "Provide a non-empty `tasks` array of {agent_name, prompt} items.",
                        isError = true,
                    )
                }
                val mode = context.policyEngine.approvalMode
                val resolved =
                    rawTasks.take(6).map { spec ->
                        val def =
                            agentRegistry.getDefinition(spec.agentName, mode)
                                ?: return ToolExecutionResult(
                                    "Unknown or disabled subagent '${spec.agentName}'. Available: ${agentRegistry.getAllDefinitions(mode).map { it.name }}",
                                    isError = true,
                                )
                        if (spec.prompt.isBlank()) {
                            return ToolExecutionResult(
                                "Subagent task prompt for '${spec.agentName}' must not be blank.",
                                isError = true,
                            )
                        }
                        Triple(def, spec.prompt, spec.isolation)
                    }

                val writableParallelCount = resolved.count { !it.first.isReadOnly }
                context.onFocusChanged("Running ${resolved.size} parallel subagents")
                val outcomes = coroutineScope {
                    resolved
                        .mapIndexed { idx, (def, subPrompt, explicitIso) ->
                            async {
                                onLiveOutput("Started [${idx + 1}/${resolved.size}] ${def.name}")
                                // Enforce CAID-aligned worktree isolation automatically when 2+ writable agents run
                                // concurrently.
                                val effectiveIsolation =
                                    explicitIso
                                        ?: if (writableParallelCount > 1 && !def.isReadOnly) "worktree" else null
                                val outcome =
                                    executorFactory()
                                        .run(def, subPrompt, context, isolationOverride = effectiveIsolation)
                                Triple(idx + 1, def, outcome)
                            }
                        }
                        .awaitAll()
                }
                val combined =
                    outcomes.joinToString("\n\n---\n\n") { (idx, def, outcome) ->
                        "### [${idx}/${outcomes.size}] ${def.name} (${outcome.terminateMode}, ${outcome.turnsExecuted} turns)\n${outcome.reportText}"
                    }
                val allErrored = outcomes.all { it.third.terminateMode == LocalAgentExecutor.TerminateMode.ERROR }
                return ToolExecutionResult(combined, isError = allErrored)
            }
        }
    }

    private data class ParallelTaskSpec(val agentName: String, val prompt: String, val isolation: String?)

    private fun parseTaskSpecs(args: JsonObject): List<ParallelTaskSpec> {
        val rawEl = args["tasks"] ?: return emptyList()
        val array =
            when (rawEl) {
                is JsonArray -> rawEl
                is JsonPrimitive ->
                    runCatching { ToolRegistry.json.parseToJsonElement(rawEl.content) as? JsonArray }.getOrNull()
                else -> null
            } ?: return emptyList()
        return array.mapNotNull { item ->
            runCatching {
                    val obj = item.jsonObject
                    val agent = obj.str("agent_name") ?: obj.str("role") ?: "codebase_investigator"
                    val prompt = obj.str("prompt") ?: obj.str("task").orEmpty()
                    val iso = obj.str("isolation")
                    ParallelTaskSpec(agent, prompt, iso)
                }
                .getOrNull()
        }
    }
}

/** Inspects background subagent tasks launched with `delegate_to_agent(run_in_background=true)`. */
class CheckSubagentTaskTool : DeclarativeTool {
    override val name = "check_subagent_task"
    override val displayName = "Check Background Subagent Task"
    override val kind = ToolKind.AGENT
    override val isParallelizable = true
    override val description =
        "Checks the status/report of a background subagent task by task_id. Omit task_id to list all background tasks. Do not poll in a loop; continue other work and rely on completion notices."

    override fun schema(): InputSchema =
        schemaObj(required = emptyList()) {
            strProp("task_id", "Optional background task id (e.g. 'bg_ab12cd34'). Omit to list all tasks.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val taskId = args.str("task_id")?.trim().orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CheckSubagentTaskTool.displayName
            override val kind = this@CheckSubagentTaskTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = if (taskId.isBlank()) "List background tasks" else "Check task $taskId"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val service =
                    context.backgroundSubagentService
                        ?: return ToolExecutionResult(
                            "Background subagents are not available in this runtime.",
                            isError = true,
                        )
                if (taskId.isBlank()) {
                    val tasks = service.list()
                    if (tasks.isEmpty()) return ToolExecutionResult("No background subagent tasks have been launched.")
                    return ToolExecutionResult(tasks.joinToString("\n\n") { service.formatStatus(it) })
                }
                val task =
                    service.get(taskId)
                        ?: return ToolExecutionResult(
                            "Unknown background task '$taskId'. Known tasks: ${service.list().joinToString(", ") { it.id }.ifBlank { "(none)" }}",
                            isError = true,
                        )
                return ToolExecutionResult(service.formatStatus(task))
            }
        }
    }
}

/** Cancels a running background subagent task. */
class CancelSubagentTaskTool : DeclarativeTool {
    override val name = "cancel_subagent_task"
    override val displayName = "Cancel Background Subagent Task"
    override val kind = ToolKind.AGENT
    override val isParallelizable = false
    override val description = "Cancels a running background subagent task by task_id."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("task_id")) {
            strProp("task_id", "Background task id returned by delegate_to_agent(run_in_background=true).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val taskId = args.str("task_id")?.trim().orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CancelSubagentTaskTool.displayName
            override val kind = this@CancelSubagentTaskTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Cancel background task $taskId"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (taskId.isBlank()) return ToolExecutionResult("task_id must not be blank.", isError = true)
                val service =
                    context.backgroundSubagentService
                        ?: return ToolExecutionResult(
                            "Background subagents are not available in this runtime.",
                            isError = true,
                        )
                val task =
                    service.cancel(taskId)
                        ?: return ToolExecutionResult(
                            "Unknown background task '$taskId'. Known tasks: ${service.list().joinToString(", ") { it.id }.ifBlank { "(none)" }}",
                            isError = true,
                        )
                return ToolExecutionResult("Task ${task.id} (${task.agentName}) is now ${task.status}.")
            }
        }
    }
}

object CoreToolRegistrar {
    fun buildDefaultRegistry(
        agentRegistry: AgentRegistry,
        executorFactory: () -> LocalAgentExecutor,
        mcpServerToolsByServer: List<Pair<String, List<dev.algospider.agent.llm.models.Tool>>> = emptyList(),
        mcpToolHints: Map<String, McpToolHints> = emptyMap(),
    ): ToolRegistry {
        val registry = ToolRegistry()

        // File & Search tools and backward-compat aliases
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
        registry.register(RepoMapTool())
        registry.register(FileOutlineTool())
        registry.register(FindReferencesTool())
        registry.register(SemanticCodeSearchTool())
        registry.registerAlias("code_search", "semantic_code_search")

        // Execution, Git, Diagnostics, Network tools
        registry.register(ShellTool())
        registry.registerAlias("run_shell", "run_shell_command")
        registry.register(RunDiagnosticsTool())
        registry.register(StartServerTool())
        registry.register(StopServerTool())
        registry.register(ReadTerminalTool())
        registry.register(GitStatusTool())
        registry.register(GitDiffTool())
        registry.register(GitLogTool())
        registry.register(GitCommitTool())
        registry.register(GitBranchCheckoutTool())
        registry.register(WebFetchTool())
        registry.register(WebSearchTool())
        registry.registerAlias("web_search", "google_web_search")
        registry.register(WebResearchTool())
        registry.registerAlias("research_web", "web_research")

        // Planning, Tracking, Focus, Topic, Elicitation, Memory, Checkpoints, Skills, Archive
        registry.register(EnterPlanModeTool())
        registry.register(ExitPlanModeTool())
        registry.register(WriteTodosTool())
        registry.registerAlias("update_task_board", "write_todos")
        registry.registerAlias("update_steps", "write_todos")
        registry.registerAlias("update_todos", "write_todos")
        registry.register(UpdateFocusTool())
        registry.register(TrackerCreateTaskTool())
        registry.register(TrackerUpdateTaskTool())
        registry.register(TrackerListTasksTool())
        registry.register(UpdateTopicTool())
        registry.register(AskUserTool())
        registry.register(SaveMemoryTool())
        registry.register(RecallMemoryTool())
        registry.register(SearchPastMissionsTool())
        registry.register(ActivateSkillTool())
        registry.register(ReadEarlierTool())
        registry.register(CheckpointSaveTool())
        registry.register(CheckpointListTool())
        registry.register(CheckpointRestoreTool())

        // Browser & Artifacts
        registry.register(BrowserOpenTool())
        registry.register(BrowserInspectTool())
        registry.register(BrowserReadArticleTool())
        registry.registerAlias("browser_read", "browser_read_article")
        registry.register(BrowserClickTool())
        registry.register(BrowserTypeTool())
        registry.register(BrowserEvalTool())
        registry.register(BrowserConsoleLogsTool())
        registry.register(BrowserScreenshotTool())
        registry.register(BrowserWaitTool())
        registry.register(BrowserNetworkLogsTool())
        registry.register(PublishArtifactTool())

        // MCP & Subagents
        registry.register(ListMcpResourcesTool())
        registry.register(ReadMcpResourceTool())
        mcpServerToolsByServer.forEach { (serverName, serverTools) ->
            serverTools.forEach { t ->
                val hints = mcpToolHints[t.name] ?: McpToolHints()
                registry.register(McpDynamicToolWrapper(serverName, t, hints))
            }
        }
        registry.register(AgentDelegationTool(agentRegistry, executorFactory))
        registry.registerAlias("spawn_subagent", "delegate_to_agent")
        registry.register(ParallelAgentsTool(agentRegistry, executorFactory))
        registry.registerAlias("dispatch_parallel_subagents", "dispatch_parallel_agents")
        registry.register(CheckSubagentTaskTool())
        registry.register(CancelSubagentTaskTool())

        return registry
    }
}
