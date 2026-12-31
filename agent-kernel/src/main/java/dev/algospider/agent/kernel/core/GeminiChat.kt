@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.core

import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.llm.core.InvalidStreamException
import dev.algospider.agent.llm.core.LlmErrorClassifier
import dev.algospider.agent.llm.core.LlmFailureKind
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ModelRetryPolicy
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenEstimator
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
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
 * Manages structured conversation history (`HistoryTurn`), enforces `HistoryHardening` API invariants, executes
 * streaming requests with exponential retry, context-aware invalid-stream nudges, DeepSeek reasoning fallback, and
 * durable JSONL recording.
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

    @Volatile var promptCacheKey: String? = null

    @Volatile private var lastRequestTargetKey: String? = null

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
        var mediaTrimAttempts = 0
        var invalidStreamAttempts = 0
        var retryPolicy = ModelRetryPolicy(maxGeneralAttempts = maxOf(0, maxAttempts - 1))
        val hardIterationCap = maxOf(maxAttempts * 3, 12)

        for (loopIndex in 1..hardIterationCap) {
            val target = modelRouter.selectActiveTarget(approvalMode)
            val provider = providerResolver(target.providerSetting)
            emit(GeminiEvent.ModelInfo(target.model.modelId))

            val requestHistory = getHistory(curated = true)
            val currentTargetKey = "${target.providerSetting.id}:${target.model.modelId}"
            val sameModelTarget = lastRequestTargetKey == null || lastRequestTargetKey == currentTargetKey
            lastRequestTargetKey = currentTargetKey

            val requestMessages = buildList {
                if (systemInstruction.isNotBlank()) {
                    add(UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(systemInstruction))))
                }
                addAll(
                    HistoryHardening.toProviderMessages(
                        requestHistory,
                        includeReasoningContent = !target.reasoningFallbackNoThinking && sameModelTarget,
                    )
                )
                if (nudgeMessage.isNotBlank()) {
                    add(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(nudgeMessage))))
                }
            }

            val toolTokens = tools.sumOf { TokenEstimator.estimateTextTokens(it.name + it.description) + 64 }
            val requestTokens = TokenEstimator.estimateMessagesTokens(requestMessages, systemInstruction, toolTokens)
            val targetLimit = TokenLimits.tokenLimit(target.model.modelId)
            val estimatedInput = (requestTokens * 1.15).toInt()
            val headroom = (targetLimit * 0.01).toInt().coerceAtLeast(256)
            val remainingWindow = (targetLimit - estimatedInput - headroom).coerceAtLeast(2_048)
            val desiredOutputCap = TokenLimits.outputTokenLimit(target.model.modelId)
            val params =
                TextGenerationParams(
                    model = target.model,
                    maxTokens = minOf(desiredOutputCap, remainingWindow),
                    tools = tools,
                    reasoningLevel = if (target.reasoningFallbackNoThinking) ReasoningLevel.OFF else reasoningLevel,
                    promptCacheKey = promptCacheKey,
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
                        invalidStreamAttempts++
                        if (invalidStreamAttempts < maxAttempts) {
                            nudgeMessage =
                                if (
                                    outcome.errorType == InvalidStreamException.StreamErrorType.THINKING_ONLY_RESPONSE
                                ) {
                                    THINKING_ONLY_NUDGE_MESSAGE
                                } else {
                                    NO_RESPONSE_TEXT_NUDGE_MESSAGE
                                }
                            val retryDelay = 250L * invalidStreamAttempts
                            emit(GeminiEvent.Retry(invalidStreamAttempts, maxAttempts, retryDelay, outcome.message))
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
                    maxAttempts > 1 &&
                        (classified.kind == LlmFailureKind.MEDIA_LIMIT ||
                            classified.kind == LlmFailureKind.PAYLOAD_TOO_LARGE_413) &&
                        mediaTrimAttempts < 2 &&
                        stripOlderMediaFromHistory()
                ) {
                    mediaTrimAttempts++
                    emit(
                        GeminiEvent.Retry(
                            mediaTrimAttempts,
                            maxAttempts,
                            250L,
                            "Trimming older media attachments after ${classified.kind.name.lowercase()}",
                        )
                    )
                    delay(250L)
                    continue
                }

                if (
                    maxAttempts > 1 &&
                        (classified.kind == LlmFailureKind.CONTEXT_OVERFLOW ||
                            classified.kind == LlmFailureKind.PAYLOAD_TOO_LARGE_413) &&
                        !overflowRecovered &&
                        onContextOverflow != null
                ) {
                    if (runCatching { onContextOverflow.invoke() }.getOrDefault(false)) {
                        overflowRecovered = true
                        emit(GeminiEvent.Retry(1, maxAttempts, 250L, "Compacting history after context limit"))
                        delay(250L)
                        continue
                    }
                }

                val recovered = modelRouter.tryRecoverFromFailure(classified)
                val decision = retryPolicy.decide(classified, recoveredViaFallback = recovered)
                if (!decision.shouldRetry) {
                    val canExhaustionFallback =
                        classified.retryable ||
                            classified.kind == LlmFailureKind.RATE_LIMIT_429 ||
                            classified.kind == LlmFailureKind.SERVER_5XX ||
                            classified.kind == LlmFailureKind.NETWORK_TRANSIENT
                    val exhaustedFallback =
                        !recovered &&
                            canExhaustionFallback &&
                            modelRouter.tryRecoverFromFailure(classified.copy(needsFallback = true))
                    if (exhaustedFallback) {
                        retryPolicy = ModelRetryPolicy(maxGeneralAttempts = maxOf(1, maxAttempts - 1))
                        emit(
                            GeminiEvent.Retry(
                                1,
                                maxAttempts,
                                250L,
                                "Switching to fallback model after ${classified.kind.name.lowercase()}",
                            )
                        )
                        delay(250L)
                        continue
                    }
                    throw t
                }
                emit(GeminiEvent.Retry(decision.attemptNumber, maxAttempts, decision.delayMs, classified.userMessage))
                delay(decision.delayMs)
            }
        }

        if (!succeeded && lastError != null) {
            throw lastError
        }
    }

    @Synchronized
    private fun stripOlderMediaFromHistory(): Boolean {
        val indicesWithMedia =
            history.indices.filter { idx -> history[idx].parts.any { it is HistoryPart.InlineMedia } }
        if (indicesWithMedia.isEmpty()) return false
        val dropCount = maxOf(1, indicesWithMedia.size / 2)
        var changed = false
        for (i in 0 until dropCount) {
            val idx = indicesWithMedia[i]
            val turn = history[idx]
            val replaced =
                turn.parts.map { part ->
                    if (part is HistoryPart.InlineMedia) {
                        changed = true
                        val label = part.displayName?.takeIf { it.isNotBlank() } ?: part.mimeType
                        HistoryPart.Text("[Omitted earlier media attachment ($label) to fit provider payload limit]")
                    } else {
                        part
                    }
                }
            history[idx] = turn.copy(parts = replaced)
        }
        return changed
    }
}
