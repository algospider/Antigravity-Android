package dev.algospider.agent.kernel.agent

import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.TaskItem
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.core.ClientTurnEvent
import dev.algospider.agent.kernel.core.GeminiClient
import dev.algospider.agent.kernel.fs.TurnDiffSummary
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.scheduler.SchedulerEvent
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.InjectionSource
import dev.algospider.agent.kernel.services.TopicTransition
import dev.algospider.agent.kernel.tools.SubagentLiveEvent
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenUsage
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface AgentSessionEvent {
    val sessionId: String

    data class AgentStart(override val sessionId: String, val prompt: String) : AgentSessionEvent

    data class Thought(override val sessionId: String, val subject: String, val text: String) : AgentSessionEvent

    data class Content(override val sessionId: String, val text: String) : AgentSessionEvent

    data class ToolStatus(override val sessionId: String, val update: SchedulerEvent.StatusUpdate) : AgentSessionEvent

    data class ToolOutput(override val sessionId: String, val output: SchedulerEvent.LiveOutput) : AgentSessionEvent

    data class ElicitationRequested(
        override val sessionId: String,
        val details: ConfirmationUiDetails,
        val subagentName: String? = null,
    ) : AgentSessionEvent

    data class TopicUpdated(override val sessionId: String, val transition: TopicTransition) : AgentSessionEvent

    data class TodosUpdated(override val sessionId: String, val items: List<TaskItem>) : AgentSessionEvent

    data class SubagentProgress(override val sessionId: String, val event: SubagentLiveEvent) : AgentSessionEvent

    data class ArtifactEmitted(override val sessionId: String, val artifact: ArtifactRecord) : AgentSessionEvent

    data class ContextCompressed(
        override val sessionId: String,
        val beforeTokens: Int,
        val afterTokens: Int,
        val archivedTurnsCount: Int,
    ) : AgentSessionEvent

    data class UsageUpdated(
        override val sessionId: String,
        val totalUsage: TokenUsage,
        val estimatedContextTokens: Int,
        val contextLimit: Int,
    ) : AgentSessionEvent

    data class PlanApproved(override val sessionId: String, val planPath: String, val nextMode: ApprovalMode) :
        AgentSessionEvent

    data class LoopNotice(override val sessionId: String, val reason: String, val terminated: Boolean) :
        AgentSessionEvent

    data class SteeringInjected(override val sessionId: String, val text: String, val source: InjectionSource) :
        AgentSessionEvent

    data class RetryNotice(
        override val sessionId: String,
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val reason: String,
    ) : AgentSessionEvent

    data class AgentEnd(
        override val sessionId: String,
        val finalText: String,
        val turnsExecuted: Int,
        val verifiedFilesChanged: List<String>,
        val modelId: String,
        val turnDiff: TurnDiffSummary? = null,
    ) : AgentSessionEvent

    data class AgentError(override val sessionId: String, val message: String, val throwable: Throwable? = null) :
        AgentSessionEvent
}

/**
 * Unified event-driven session controller supporting streaming, live steering (`steer`), confirmation resolution,
 * explicit context compression (`compressNow`), and approval mode updates.
 */
class AgentSession(
    val sessionId: String,
    val client: GeminiClient,
    val policyEngine: PolicyEngine,
    val messageBus: MessageBus,
    val injectionService: InjectionService,
) {
    private val _events = MutableSharedFlow<AgentSessionEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<AgentSessionEvent> = _events.asSharedFlow()

    fun setApprovalMode(mode: ApprovalMode) {
        policyEngine.setApprovalMode(mode)
    }

    suspend fun steer(text: String, source: InjectionSource = InjectionSource.USER_STEERING) {
        injectionService.addInjection(text, source)
        _events.emit(AgentSessionEvent.SteeringInjected(sessionId, text, source))
    }

    suspend fun compressNow(force: Boolean = true): ChatCompressionService.CompressionResult {
        val result = client.compressHistoryNow(force = force)
        if (result.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
            _events.emit(
                AgentSessionEvent.ContextCompressed(
                    sessionId = sessionId,
                    beforeTokens = result.originalTokenCount,
                    afterTokens = result.newTokenCount,
                    archivedTurnsCount = 0,
                )
            )
        }
        return result
    }

    fun submitConfirmation(correlationId: String, decision: ConfirmationDecision): Boolean =
        messageBus.submitDecision(correlationId, decision)

    suspend fun runPrompt(
        prompt: String,
        attachmentsSummary: String = "",
        mediaParts: List<HistoryPart.InlineMedia> = emptyList(),
        activeTodosSummary: String = "",
        resumedInterruptionNotice: String = "",
        developerContextBlock: String = "",
        reasoningLevel: ReasoningLevel = ReasoningLevel.MEDIUM,
        enableTopicNarration: Boolean = true,
        excludedTools: Set<String> = emptySet(),
        customSystemPromptOverride: String? = null,
        enableAutonomousGoalReview: Boolean = false,
        toolContext: ToolExecutionContext,
        onEvent: suspend (AgentSessionEvent) -> Unit = {},
    ) {
        suspend fun emitEvent(ev: AgentSessionEvent) {
            onEvent(ev)
            _events.emit(ev)
        }

        emitEvent(AgentSessionEvent.AgentStart(sessionId, prompt))
        try {
            client
                .runTurnLoop(
                    rawUserPrompt = prompt,
                    attachmentsSummary = attachmentsSummary,
                    mediaParts = mediaParts,
                    activeTodosSummary = activeTodosSummary,
                    resumedInterruptionNotice = resumedInterruptionNotice,
                    developerContextBlock = developerContextBlock,
                    reasoningLevel = reasoningLevel,
                    enableTopicNarration = enableTopicNarration,
                    excludedTools = excludedTools,
                    customSystemPromptOverride = customSystemPromptOverride,
                    enableAutonomousGoalReview = enableAutonomousGoalReview,
                    toolContext = toolContext,
                )
                .collect { ev ->
                    val sessionEv =
                        when (ev) {
                            is ClientTurnEvent.ContentDelta -> AgentSessionEvent.Content(sessionId, ev.text)
                            is ClientTurnEvent.ThoughtDelta -> AgentSessionEvent.Thought(sessionId, ev.subject, ev.text)
                            is ClientTurnEvent.ToolStatus -> AgentSessionEvent.ToolStatus(sessionId, ev.update)
                            is ClientTurnEvent.ToolLiveOutput -> AgentSessionEvent.ToolOutput(sessionId, ev.output)
                            is ClientTurnEvent.ConfirmationRequested ->
                                AgentSessionEvent.ElicitationRequested(sessionId, ev.details, ev.subagentName)
                            is ClientTurnEvent.ContextCompressed ->
                                AgentSessionEvent.ContextCompressed(
                                    sessionId,
                                    ev.beforeTokens,
                                    ev.afterTokens,
                                    ev.archivedTurnsCount,
                                )
                            is ClientTurnEvent.UsageUpdated ->
                                AgentSessionEvent.UsageUpdated(
                                    sessionId,
                                    ev.turnUsage,
                                    ev.estimatedContextTokens,
                                    ev.contextLimit,
                                )
                            is ClientTurnEvent.LoopRecoveryTriggered ->
                                AgentSessionEvent.LoopNotice(sessionId, ev.reason, ev.terminated)
                            is ClientTurnEvent.RetryScheduled ->
                                AgentSessionEvent.RetryNotice(
                                    sessionId,
                                    ev.attempt,
                                    ev.maxAttempts,
                                    ev.delayMs,
                                    ev.reason,
                                )
                            is ClientTurnEvent.NextSpeakerContinue -> null
                            is ClientTurnEvent.TurnCompleted ->
                                AgentSessionEvent.AgentEnd(
                                    sessionId = sessionId,
                                    finalText = ev.finalText,
                                    turnsExecuted = ev.turnsExecuted,
                                    verifiedFilesChanged = ev.verifiedFilesChanged,
                                    modelId = ev.modelId,
                                    turnDiff = ev.turnDiff,
                                )
                        }
                    if (sessionEv != null) {
                        emitEvent(sessionEv)
                    }
                }
        } catch (t: Throwable) {
            emitEvent(AgentSessionEvent.AgentError(sessionId, t.message ?: "Agent session failed", t))
            throw t
        }
    }
}
