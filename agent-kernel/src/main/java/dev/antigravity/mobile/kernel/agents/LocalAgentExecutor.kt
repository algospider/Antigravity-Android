package dev.antigravity.mobile.kernel.agents

import dev.antigravity.mobile.kernel.context.HistoryPart
import dev.antigravity.mobile.kernel.context.HistoryTurn
import dev.antigravity.mobile.kernel.context.TurnRole
import dev.antigravity.mobile.kernel.core.GeminiChat
import dev.antigravity.mobile.kernel.core.GeminiEvent
import dev.antigravity.mobile.kernel.fs.FileObservationTracker
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyEvaluationRequest
import dev.antigravity.mobile.kernel.policy.ToolKind
import dev.antigravity.mobile.kernel.scheduler.PendingToolCall
import dev.antigravity.mobile.kernel.scheduler.Scheduler
import dev.antigravity.mobile.kernel.services.LoopDetectionService
import dev.antigravity.mobile.kernel.services.ModelRouterService
import dev.antigravity.mobile.kernel.tools.DeclarativeTool
import dev.antigravity.mobile.kernel.tools.SubagentLiveEvent
import dev.antigravity.mobile.kernel.tools.ToolExecutionContext
import dev.antigravity.mobile.kernel.tools.ToolExecutionResult
import dev.antigravity.mobile.kernel.tools.ToolInvocation
import dev.antigravity.mobile.kernel.tools.ToolRegistry
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.str
import dev.antigravity.mobile.kernel.tools.schemaObj
import dev.antigravity.mobile.kernel.tools.strProp
import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.llm.providers.Provider
import dev.antigravity.mobile.llm.providers.ProviderSetting
import java.util.UUID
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
 * Port of gemini-cli `LocalAgentExecutor` (`packages/core/src/agents/local-executor.ts`):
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

    data class SubagentOutcome(val terminateMode: TerminateMode, val reportText: String, val turnsExecuted: Int)

    suspend fun run(
        definition: LocalAgentDefinition,
        prompt: String,
        parentContext: ToolExecutionContext,
    ): SubagentOutcome {
        val instanceId = "${definition.name}_${UUID.randomUUID().toString().take(8)}"
        val blockedForSubagent = setOf("delegate_to_agent", "dispatch_parallel_agents")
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

        val childContext =
            parentContext.copy(
                messageBus = derivedBus,
                isSubagent = true,
                fileObservationTracker = FileObservationTracker(),
            )

        // Active elapsed clock that pauses cleanly during user confirmations.
        val activeElapsedMs = AtomicLong(0L)
        val waitingForUser = AtomicBoolean(false)
        val maxTimeMs = definition.maxTimeMinutes.toLong().coerceAtLeast(1L) * 60_000L

        val routedRouter = modelRouter.forSubagentOverride(definition.modelOverride)
        val chat = GeminiChat(providerResolver = providerResolver, modelRouter = routedRouter)
        val approvalMode = parentContext.policyEngine.approvalMode
        chat.systemInstruction = buildString {
            appendLine(definition.systemPrompt)
            appendLine()
            appendLine("Workspace root: ${parentContext.workspaceRootProvider().absolutePath}")
            appendLine("When done, ALWAYS call `complete_task` with your complete verified report.")
        }
        chat.tools = childRegistry.toProviderTools(approvalMode = approvalMode, includeSubagentTool = false)

        val scheduler =
            Scheduler(
                toolRegistry = childRegistry,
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
                        is dev.antigravity.mobile.kernel.scheduler.SchedulerEvent.StatusUpdate ->
                            parentContext.onSubagentEvent(
                                SubagentLiveEvent(
                                    definition.name,
                                    "Turn $turns: ${schedEv.displayTitle}",
                                    schedEv.summary,
                                    instanceId = instanceId,
                                )
                            )
                        is dev.antigravity.mobile.kernel.scheduler.SchedulerEvent.LiveOutput ->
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
            val injected = parentContext.injectionService.drainAndFormatForModel()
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

        val finalReport = submittedReport ?: lastAssistantText.ifBlank { "Subagent completed without explicit report." }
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
        return SubagentOutcome(terminateMode = mode, reportText = finalReport, turnsExecuted = turns)
    }
}
