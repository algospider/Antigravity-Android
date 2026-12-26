@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.core

import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.llm.core.InvalidStreamException
import dev.algospider.agent.llm.core.LlmErrorClassifier
import dev.algospider.agent.llm.core.LlmFailureKind
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenEstimator
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val THINKING_ONLY_NUDGE_MESSAGE =
    "You stopped after internal reasoning without producing a visible response or tool call. " +
        "Continue immediately: call the next required tool or provide a direct, concise answer."

private const val NO_RESPONSE_TEXT_NUDGE_MESSAGE =
    "Your previous turn produced an empty response. Proceed now with either a tool call or a concrete user response."

/**
 * Port of gemini-cli `GeminiChat`: manages structured conversation history (`HistoryTurn`), enforces `HistoryHardening`
 * API invariants, executes streaming requests with exponential retry, context-aware invalid-stream nudges, DeepSeek
 * reasoning fallback, and durable JSONL recording.
 */
class GeminiChat(
    private val providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
    private val modelRouter: ModelRouterService,
    private val recordingService: ChatRecordingService? = null,
    initialHistory: List<HistoryTurn> = emptyList(),
) {
    private val history = initialHistory.toMutableList()

    @Volatile var systemInstruction: String = ""

    @Volatile var tools: List<Tool> = emptyList()

    @Volatile var reasoningLevel: ReasoningLevel = ReasoningLevel.MEDIUM

    @Synchronized
    fun getHistory(curated: Boolean = true): List<HistoryTurn> =
        if (curated) HistoryHardening.hardenHistory(history) else history.toList()

    @Synchronized
    fun replaceHistory(newHistory: List<HistoryTurn>, recordCompaction: Boolean = false) {
        history.clear()
        history.addAll(newHistory)
        if (recordCompaction) {
            recordingService?.recordCompaction(newHistory)
        }
    }

    @Synchronized
    fun appendTurn(turn: HistoryTurn) {
        history.add(turn)
        recordingService?.recordTurn(turn)
    }

    fun estimateContextTokens(): Int {
        val currentTurns = getHistory(curated = false)
        val providerMsgs =
            HistoryHardening.toProviderMessages(
                currentTurns,
                includeReasoningContent = !modelRouter.isReasoningReplayDisabled(),
            )
        val toolTokens = tools.sumOf { TokenEstimator.estimateTextTokens(it.name + it.description) + 64 }
        return TokenEstimator.estimateMessagesTokens(providerMsgs, systemInstruction, toolTokens)
    }

    fun sendMessageStream(
        promptId: String,
        userTurn: HistoryTurn?,
        approvalMode: ApprovalMode,
        maxAttempts: Int = 3,
        onContextOverflow: (suspend () -> Boolean)? = null,
    ): Flow<GeminiEvent> = flow {
        if (userTurn != null) {
            appendTurn(userTurn)
        }

        val currentTargetInitial = modelRouter.selectActiveTarget(approvalMode)
        val estimated = estimateContextTokens()
        val limit = TokenLimits.tokenLimit(currentTargetInitial.model.modelId)
        if (estimated >= (limit * 0.92).toInt()) {
            emit(GeminiEvent.ContextWindowWillOverflow(estimated, limit))
        }

        var nudgeMessage = ""
        var lastError: Throwable? = null
        var succeeded = false
        var overflowRecovered = false

        for (attempt in 1..maxAttempts) {
            val target = modelRouter.selectActiveTarget(approvalMode)
            val provider = providerResolver(target.providerSetting)
            emit(GeminiEvent.ModelInfo(target.model.modelId))

            val requestHistory = getHistory(curated = true)
            val requestMessages = buildList {
                if (systemInstruction.isNotBlank()) {
                    add(UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(systemInstruction))))
                }
                addAll(
                    HistoryHardening.toProviderMessages(
                        requestHistory,
                        includeReasoningContent = !target.reasoningFallbackNoThinking,
                    )
                )
                if (nudgeMessage.isNotBlank()) {
                    add(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(nudgeMessage))))
                }
            }

            val params =
                TextGenerationParams(
                    model = target.model,
                    tools = tools,
                    reasoningLevel = if (target.reasoningFallbackNoThinking) ReasoningLevel.OFF else reasoningLevel,
                )

            val turn = Turn(promptId)

            try {
                provider.streamText(target.providerSetting, requestMessages, params).collect { chunk ->
                    for (ev in turn.consumeChunk(chunk)) {
                        emit(ev)
                    }
                }

                when (val outcome = turn.finalizeStream()) {
                    is GeminiEvent.InvalidStream -> {
                        if (attempt < maxAttempts) {
                            nudgeMessage =
                                if (
                                    outcome.errorType == InvalidStreamException.StreamErrorType.THINKING_ONLY_RESPONSE
                                ) {
                                    THINKING_ONLY_NUDGE_MESSAGE
                                } else {
                                    NO_RESPONSE_TEXT_NUDGE_MESSAGE
                                }
                            val retryDelay = 250L * attempt
                            emit(GeminiEvent.Retry(attempt, maxAttempts, retryDelay, outcome.message))
                            delay(retryDelay)
                            continue
                        }
                        emit(outcome)
                        return@flow
                    }

                    is GeminiEvent.Finished -> {
                        val modelParts = turn.toModelHistoryParts()
                        if (modelParts.isNotEmpty()) {
                            appendTurn(
                                HistoryTurn(
                                    role = TurnRole.MODEL,
                                    parts = modelParts,
                                    reasoningText = outcome.reasoningText,
                                )
                            )
                        }
                        if (outcome.pendingCalls.isNotEmpty()) {
                            emit(GeminiEvent.ToolCallRequest(outcome.pendingCalls))
                        }
                        emit(outcome)
                        succeeded = true
                        return@flow
                    }

                    else -> return@flow
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                val classified = LlmErrorClassifier.classify(t)
                if (classified.kind == LlmFailureKind.CANCELLED) throw t

                if (
                    classified.kind == LlmFailureKind.CONTEXT_OVERFLOW &&
                        !overflowRecovered &&
                        onContextOverflow != null
                ) {
                    if (runCatching { onContextOverflow.invoke() }.getOrDefault(false)) {
                        overflowRecovered = true
                        emit(GeminiEvent.Retry(attempt, maxAttempts, 250L, "Compacting history after context limit"))
                        delay(250L)
                        continue
                    }
                }

                val recovered = modelRouter.tryRecoverFromFailure(classified)
                if ((!classified.retryable && !recovered) || attempt >= maxAttempts) {
                    throw t
                }
                val delayMs = parseRetryDelayMs(classified.rawMessage, attempt)
                emit(GeminiEvent.Retry(attempt, maxAttempts, delayMs, classified.userMessage))
                delay(delayMs)
            }
        }

        if (!succeeded && lastError != null) {
            throw lastError
        }
    }

    private fun parseRetryDelayMs(rawMessage: String, attempt: Int): Long {
        val match =
            Regex(
                    """retry[-_\s]*(?:after|in)\s*[:=]?\s*(\d+(?:\.\d+)?)\s*(ms|s|sec|seconds?)?""",
                    RegexOption.IGNORE_CASE,
                )
                .find(rawMessage)
        if (match != null) {
            val amount = match.groupValues[1].toDoubleOrNull()
            val unit = match.groupValues[2].lowercase()
            if (amount != null && amount > 0.0) {
                val ms = if (unit == "ms") amount.toLong() else (amount * 1000.0).toLong()
                return ms.coerceIn(500L, 12_000L)
            }
        }
        return min(8_000L, 600L * (1L shl (attempt - 1)))
    }
}
