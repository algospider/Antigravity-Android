package dev.algospider.agent.kernel.agents

import dev.algospider.agent.kernel.MissionWorktreeRecord
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.kernel.core.GeminiChat
import dev.algospider.agent.kernel.core.GeminiEvent
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.scheduler.PendingToolCall
import dev.algospider.agent.kernel.scheduler.Scheduler
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.LoopDetectionService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.tools.DeclarativeTool
import dev.algospider.agent.kernel.tools.SubagentLiveEvent
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.ToolExecutionResult
import dev.algospider.agent.kernel.tools.ToolInvocation
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.kernel.tools.schemaObj
import dev.algospider.agent.kernel.tools.strProp
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.workspace.GitWorktreeInfo
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonObject

private class CompleteTaskTool(private val onCompleted: (String) -> Unit) : DeclarativeTool {
    override val name = "complete_task"
    override val displayName = "Complete Task"
    override val kind = ToolKind.THINK
    override val isParallelizable = false
    override val description =
        "MUST be called by the subagent when finished to submit its final structured report/result back to the coordinator."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("report")) {
            strProp("report", "Final comprehensive findings, changes made, verified command outputs, or answers.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val report = args.str("report") ?: args.str("result") ?: args.toString()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CompleteTaskTool.displayName
            override val kind = this@CompleteTaskTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Submit final subagent report"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                onCompleted(report)
                return ToolExecutionResult("Result submitted cleanly via complete_task.")
            }
        }
    }
}

/**
 * Executes an isolated subagent session cleanly:
 * 1. Derives an isolated child [MessageBus] enforcing tool allowlist.
 * 2. Builds an isolated [ToolRegistry] omitting `delegate_to_agent` (preventing nested agent recursion) and adding
 *    `complete_task`.
 * 3. Runs a bounded turn loop with active confirmation-pause deadline timer & loop detector.
 * 4. Executes a 1-turn recovery warning (`executeFinalWarningTurn`) if limits expire before `complete_task`.
 */
class LocalAgentExecutor(
    private val providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
    private val parentToolRegistry: ToolRegistry,
    private val modelRouter: ModelRouterService,
) {
    enum class TerminateMode {
        GOAL,
        MAX_TURNS,
        TIMEOUT,
        ERROR,
    }

    data class SubagentOutcome(
        val terminateMode: TerminateMode,
        val reportText: String,
        val turnsExecuted: Int,
        val worktreeRecord: MissionWorktreeRecord? = null,
    )

    suspend fun run(
        definition: LocalAgentDefinition,
        prompt: String,
        parentContext: ToolExecutionContext,
        isolationOverride: String? = null,
    ): SubagentOutcome {
        val instanceId = "${definition.name}_${UUID.randomUUID().toString().take(8)}"
        val blockedForSubagent =
            setOf("delegate_to_agent", "dispatch_parallel_agents", "check_subagent_task", "cancel_subagent_task")
        val allowSet =
            definition.allowedTools.takeIf { it.isNotEmpty() }?.minus(blockedForSubagent)?.plus("complete_task")
                ?: parentToolRegistry.getAllToolNames().filter { it !in blockedForSubagent }.toSet() + "complete_task"

        val derivedBus = parentContext.messageBus.derive(definition.name, allowSet)
        val childRegistry = ToolRegistry()
        for (name in parentToolRegistry.getAllToolNames()) {
            if (name in blockedForSubagent || name !in allowSet) continue
            parentToolRegistry.getTool(name)?.let { childRegistry.register(it) }
        }

        var submittedReport: String? = null
        childRegistry.register(CompleteTaskTool { report -> submittedReport = report })

        val useWorktree =
            !definition.isReadOnly &&
                (isolationOverride?.equals("worktree", ignoreCase = true) == true ||
                    (isolationOverride == null && definition.isolation?.equals("worktree", ignoreCase = true) == true))
        val mainRootPath = parentContext.workspaceRootProvider().canonicalPath
        var worktreeInfo: GitWorktreeInfo? = null
        var worktreeDir: File? = null
        if (useWorktree) {
            try {
                val safeSlug = definition.name.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-')
                val branchName = "ag/${safeSlug.ifEmpty { "worker" }}-${instanceId.takeLast(8)}"
                val wtDir = File(parentContext.worktreesDirProvider(), instanceId)
                worktreeInfo = parentContext.gitEngine.createIsolatedWorktree(mainRootPath, branchName, wtDir)
                worktreeDir = wtDir
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                return SubagentOutcome(
                    terminateMode = TerminateMode.ERROR,
                    reportText = "Failed to provision isolated worktree for '${definition.name}': ${t.message}",
                    turnsExecuted = 0,
                )
            }
        }

        val childInjectionService = InjectionService()
        val childContext =
            if (worktreeDir != null) {
                parentContext.copy(
                    workspaceRootProvider = { worktreeDir },
                    messageBus = derivedBus,
                    injectionService = childInjectionService,
                    isSubagent = true,
                    fileObservationTracker = FileObservationTracker(),
                )
            } else {
                parentContext.copy(
                    messageBus = derivedBus,
                    injectionService = childInjectionService,
                    isSubagent = true,
                    fileObservationTracker = parentContext.fileObservationTracker.forkSnapshot(),
                )
            }

        // Active elapsed clock that pauses cleanly during user confirmations.
        val activeElapsedMs = AtomicLong(0L)
        val waitingForUser = AtomicBoolean(false)
        val maxTimeMs = definition.maxTimeMinutes.toLong().coerceAtLeast(1L) * 60_000L

        val routedRouter = modelRouter.forSubagentOverride(definition.modelOverride)
        val chat =
            GeminiChat(providerResolver = providerResolver, modelRouter = routedRouter).apply {
                promptCacheKey = instanceId
            }
        val approvalMode = parentContext.policyEngine.approvalMode
        chat.systemInstruction = buildString {
            appendLine(definition.systemPrompt)
            appendLine()
            appendLine("Workspace root: ${childContext.workspaceRootProvider().absolutePath}")
            appendLine("When done, ALWAYS call `complete_task` with your complete verified report.")
        }
        chat.tools = childRegistry.toProviderTools(approvalMode = approvalMode, includeSubagentTool = false)

        val scheduler =
            Scheduler(
                toolRegistry = childRegistry,
                hookSystem = childContext.hookSystem,
                onConfirmationWaitChanged = { waiting -> waitingForUser.set(waiting) },
            )
        val loopDetector = LoopDetectionService()

        var nextTurnInput: HistoryTurn? =
            HistoryTurn(role = TurnRole.USER, parts = listOf(HistoryPart.Text(prompt)), isUserTurnBoundary = true)
        var lastAssistantText = ""
        var turns = 0
        var tokenContinuations = 0

        parentContext.onSubagentEvent(
            SubagentLiveEvent(
                definition.name,
                "Started (${definition.maxTurns} max turns)",
                prompt.take(120),
                instanceId = instanceId,
            )
        )

        while (turns < definition.maxTurns && activeElapsedMs.get() < maxTimeMs && submittedReport == null) {
            turns++
            val turnStart = System.currentTimeMillis()
            val pendingCalls = mutableListOf<PendingToolCall>()
            val promptId = "${instanceId}_$turns"
            var invalidStream = false
            var finishReason: String? = null

            chat.sendMessageStream(promptId, nextTurnInput, approvalMode).collect { ev ->
                when (ev) {
                    is GeminiEvent.Content -> {
                        val loop = loopDetector.recordStreamTextDeltaAndCheck(ev.text)
                        if (loop.detected) throw IllegalStateException(loop.reason)
                    }
                    is GeminiEvent.ToolCallRequest -> pendingCalls.addAll(ev.calls)
                    is GeminiEvent.Finished -> {
                        lastAssistantText = ev.assistantText
                        finishReason = ev.finishReason
                    }
                    is GeminiEvent.InvalidStream -> invalidStream = true
                    else -> Unit
                }
            }
            if (!waitingForUser.get()) {
                activeElapsedMs.addAndGet(System.currentTimeMillis() - turnStart)
            }
            loopDetector.resetContentTracking()

            if (invalidStream && pendingCalls.isEmpty()) break
            if (pendingCalls.isEmpty()) {
                if (submittedReport != null) break
                val truncated =
                    finishReason.equals("MAX_TOKENS", ignoreCase = true) ||
                        finishReason.equals("length", ignoreCase = true)
                if (truncated && tokenContinuations < 2 && lastAssistantText.isNotBlank()) {
                    tokenContinuations++
                    nextTurnInput =
                        HistoryTurn(
                            role = TurnRole.USER,
                            parts =
                                listOf(
                                    HistoryPart.Text(
                                        "Continue seamlessly and finish calling `complete_task(report=...)` with your complete findings."
                                    )
                                ),
                        )
                    continue
                }
                nextTurnInput =
                    HistoryTurn(
                        role = TurnRole.USER,
                        parts =
                            listOf(
                                HistoryPart.Text(
                                    "You stopped without calling `complete_task`. Either execute the next required tool or call `complete_task(report=...)` now with your findings."
                                )
                            ),
                    )
                continue
            }

            parentContext.onSubagentEvent(
                SubagentLiveEvent(
                    definition.name,
                    "Turn $turns/${definition.maxTurns}",
                    pendingCalls.joinToString(", ") { it.toolName },
                    instanceId = instanceId,
                )
            )

            val execStart = System.currentTimeMillis()
            val outcomes =
                scheduler.scheduleAll(pendingCalls, childContext, parentContext.untrustedContextTainted) { schedEv ->
                    when (schedEv) {
                        is dev.algospider.agent.kernel.scheduler.SchedulerEvent.StatusUpdate ->
                            parentContext.onSubagentEvent(
                                SubagentLiveEvent(
                                    definition.name,
                                    "Turn $turns: ${schedEv.displayTitle}",
                                    schedEv.summary,
                                    instanceId = instanceId,
                                )
                            )
                        is dev.algospider.agent.kernel.scheduler.SchedulerEvent.LiveOutput ->
                            parentContext.onSubagentEvent(
                                SubagentLiveEvent(
                                    definition.name,
                                    "Turn $turns: ${schedEv.toolName}",
                                    schedEv.chunk.takeLast(140),
                                    instanceId = instanceId,
                                )
                            )
                    }
                }
            if (!waitingForUser.get()) {
                activeElapsedMs.addAndGet(System.currentTimeMillis() - execStart)
            }

            for (o in outcomes) {
                val loop =
                    loopDetector.recordToolCallAndCheck(o.toolName, o.argsJson, o.result.isError, o.result.llmContent)
                if (loop.detected) {
                    val rec =
                        HistoryTurn(
                            role = TurnRole.USER,
                            parts =
                                outcomes.map {
                                    HistoryPart.FunctionResponse(
                                        it.callId,
                                        it.toolName,
                                        it.result.llmContent,
                                        it.result.isError,
                                    )
                                } + HistoryPart.Text(loopDetector.consumeRecoveryPrompt(loop.reason)),
                        )
                    nextTurnInput = rec
                    break
                }
            }

            if (submittedReport != null) break

            val responseParts =
                outcomes.map { o ->
                    HistoryPart.FunctionResponse(
                        id = o.callId,
                        name = o.toolName,
                        responseText = o.result.llmContent,
                        isError = o.result.isError,
                    )
                }
            val injected = childContext.injectionService.drainAndFormatForModel()
            nextTurnInput =
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = responseParts + (if (injected != null) listOf(HistoryPart.Text(injected)) else emptyList()),
                )
        }

        // Grace recovery turn if budget ran out without calling complete_task.
        if (submittedReport == null) {
            val gracePrompt =
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(
                            HistoryPart.Text(
                                "[FINAL GRACE TURN] Time/turn limit reached. Immediately call `complete_task` summarizing everything confirmed so far."
                            )
                        ),
                    isUserTurnBoundary = true,
                )
            val graceCalls = mutableListOf<PendingToolCall>()
            runCatching {
                chat.sendMessageStream("${instanceId}_grace", gracePrompt, approvalMode, maxAttempts = 1).collect { ev
                    ->
                    if (ev is GeminiEvent.ToolCallRequest) graceCalls.addAll(ev.calls)
                    if (ev is GeminiEvent.Finished && ev.assistantText.isNotBlank())
                        lastAssistantText = ev.assistantText
                }
                val completeOnly = graceCalls.filter { it.toolName == "complete_task" }
                if (completeOnly.isNotEmpty()) {
                    scheduler.scheduleAll(completeOnly, childContext, parentContext.untrustedContextTainted) {}
                }
            }
        }

        val rawReport = submittedReport ?: lastAssistantText.ifBlank { "Subagent completed without explicit report." }
        var createdWorktreeRecord: MissionWorktreeRecord? = null
        val wtDirSnapshot = worktreeDir
        val wtInfoSnapshot = worktreeInfo
        val finalReport =
            if (wtDirSnapshot != null && wtInfoSnapshot != null) {
                val diff =
                    runCatching { parentContext.gitEngine.inspectIsolatedDiff(mainRootPath, wtDirSnapshot) }.getOrNull()
                if (diff == null || diff.changes.isEmpty()) {
                    runCatching { parentContext.gitEngine.removeWorktree(mainRootPath, wtDirSnapshot, force = true) }
                    rawReport
                } else {
                    val rec =
                        MissionWorktreeRecord(
                            id = instanceId,
                            runId = instanceId,
                            branchName = wtInfoSnapshot.branch,
                            worktreePath = wtDirSnapshot.absolutePath,
                            agentRole = definition.name,
                            isShadowCopy = wtInfoSnapshot.isShadowCopy,
                            changedFiles = diff.changes.map { "${it.type} ${it.file}" },
                        )
                    createdWorktreeRecord = rec
                    parentContext.onWorktreeCreated(rec)
                    buildString {
                        appendLine(rawReport)
                        appendLine()
                        appendLine("[Isolated Worktree Ready]")
                        appendLine(
                            "- Branch: ${rec.branchName} (${if (rec.isShadowCopy) "shadow-copy" else "git-worktree"})"
                        )
                        appendLine("- Path: ${rec.worktreePath}")
                        append("- Changed (${rec.changedFiles.size}): ${rec.changedFiles.take(16).joinToString(", ")}")
                    }
                }
            } else {
                rawReport
            }
        val mode =
            when {
                submittedReport != null -> TerminateMode.GOAL
                activeElapsedMs.get() >= maxTimeMs -> TerminateMode.TIMEOUT
                else -> TerminateMode.MAX_TURNS
            }
        parentContext.onSubagentEvent(
            SubagentLiveEvent(
                definition.name,
                "Completed ($mode)",
                finalReport.take(140),
                isTerminal = true,
                instanceId = instanceId,
            )
        )
        return SubagentOutcome(
            terminateMode = mode,
            reportText = finalReport,
            turnsExecuted = turns,
            worktreeRecord = createdWorktreeRecord,
        )
    }
}
