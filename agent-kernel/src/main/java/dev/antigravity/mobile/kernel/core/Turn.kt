@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel.core

import dev.antigravity.mobile.kernel.context.HistoryPart
import dev.antigravity.mobile.kernel.context.SYNTHETIC_THOUGHT_SIGNATURE
import dev.antigravity.mobile.kernel.scheduler.PendingToolCall
import dev.antigravity.mobile.kernel.tools.ToolRegistry
import dev.antigravity.mobile.llm.core.InvalidStreamException
import dev.antigravity.mobile.llm.core.MessageRole
import dev.antigravity.mobile.llm.core.TokenUsage
import dev.antigravity.mobile.llm.models.MessageChunk
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.models.UIMessagePart
import dev.antigravity.mobile.llm.models.handleMessageChunk
import java.util.UUID
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

sealed interface GeminiEvent {
    data class Content(val text: String) : GeminiEvent

    data class Thought(val subject: String, val text: String) : GeminiEvent

    data class ToolCallRequest(val calls: List<PendingToolCall>) : GeminiEvent

    data class Citation(val text: String) : GeminiEvent

    data class UsageUpdate(val usage: TokenUsage) : GeminiEvent

    data class ModelInfo(val modelId: String) : GeminiEvent

    data class LoopDetected(val reason: String) : GeminiEvent

    data class ContextWindowWillOverflow(val estimatedTokens: Int, val limitTokens: Int) : GeminiEvent

    data class Retry(val attempt: Int, val maxAttempts: Int, val delayMs: Long, val reason: String) : GeminiEvent

    data class InvalidStream(val errorType: InvalidStreamException.StreamErrorType, val message: String) : GeminiEvent

    data class Finished(
        val assistantText: String,
        val reasoningText: String,
        val pendingCalls: List<PendingToolCall>,
        val finishReason: String?,
        val usage: TokenUsage?,
    ) : GeminiEvent
}

/**
 * Port of gemini-cli `Turn`: consumes streaming [MessageChunk]s via `List<UIMessage>.handleMessageChunk`, emits
 * incremental [GeminiEvent] deltas (thoughts, text, usage), and extracts finalized tool calls or invalid-stream
 * classifications (`THINKING_ONLY_RESPONSE`, `NO_RESPONSE_TEXT`).
 */
class Turn(private val promptId: String) {
    private var assembled: List<UIMessage> = listOf(UIMessage.user(""))
    val pendingToolCalls = mutableListOf<PendingToolCall>()
    val responseText = StringBuilder()
    val reasoningText = StringBuilder()
    var lastUsage: TokenUsage? = null
        private set

    var finishReason: String? = null
        private set

    fun consumeChunk(chunk: MessageChunk): List<GeminiEvent> {
        val prevAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT }
        val prevTextLen = prevAssistant?.parts?.filterIsInstance<UIMessagePart.Text>()?.sumOf { it.text.length } ?: 0
        val prevReasoningLen =
            prevAssistant?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.sumOf { it.reasoning.length } ?: 0

        assembled = assembled.handleMessageChunk(chunk)
        chunk.usage?.let { lastUsage = it }

        val choice = chunk.choices.firstOrNull()
        choice?.finishReason?.let { finishReason = it }

        val updatedAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT } ?: return emptyList()

        val events = mutableListOf<GeminiEvent>()
        val fullText = updatedAssistant.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (fullText.length > prevTextLen) {
            val delta = fullText.substring(prevTextLen)
            responseText.append(delta)
            events.add(GeminiEvent.Content(delta))
        }

        val fullReasoning =
            updatedAssistant.parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning }
        if (fullReasoning.length > prevReasoningLen) {
            val delta = fullReasoning.substring(prevReasoningLen)
            reasoningText.append(delta)
            events.add(GeminiEvent.Thought(extractThoughtSubject(delta), delta))
        }

        chunk.usage?.let { events.add(GeminiEvent.UsageUpdate(it)) }
        return events
    }

    fun finalizeStream(): GeminiEvent {
        val lastAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT }
        val rawTools = lastAssistant?.parts?.filterIsInstance<UIMessagePart.Tool>().orEmpty()
        pendingToolCalls.clear()
        var seenFirst = false
        for (tool in rawTools) {
            val sigFromMeta = tool.metadata?.get("thoughtSignature")?.jsonPrimitive?.contentOrNull
            val resolvedSig =
                when {
                    !sigFromMeta.isNullOrBlank() -> sigFromMeta
                    !seenFirst -> SYNTHETIC_THOUGHT_SIGNATURE
                    else -> null
                }
            seenFirst = true
            val callId = tool.toolCallId.ifBlank { "call_${promptId}_${UUID.randomUUID().toString().take(8)}" }
            pendingToolCalls.add(
                PendingToolCall(
                    callId = callId,
                    toolName = tool.toolName,
                    argsJson = tool.input,
                    parsedArgs = ToolRegistry.parseArgsObject(tool.input),
                    thoughtSignature = resolvedSig,
                )
            )
        }

        val finalText = responseText.toString()
        val finalReasoning = reasoningText.toString()
        if (pendingToolCalls.isEmpty() && finalText.isBlank()) {
            return if (finalReasoning.isNotBlank()) {
                GeminiEvent.InvalidStream(
                    InvalidStreamException.StreamErrorType.THINKING_ONLY_RESPONSE,
                    "Model emitted internal reasoning only with no final response or tool calls.",
                )
            } else {
                GeminiEvent.InvalidStream(
                    InvalidStreamException.StreamErrorType.NO_RESPONSE_TEXT,
                    "Model completed stream with empty output and no tool calls.",
                )
            }
        }

        return GeminiEvent.Finished(
            assistantText = finalText,
            reasoningText = finalReasoning,
            pendingCalls = pendingToolCalls.toList(),
            finishReason = finishReason,
            usage = lastUsage,
        )
    }

    fun toModelHistoryParts(): List<HistoryPart> = buildList {
        val txt = responseText.toString()
        if (txt.isNotBlank()) add(HistoryPart.Text(txt))
        pendingToolCalls.forEach { call ->
            add(
                HistoryPart.FunctionCall(
                    id = call.callId,
                    name = call.toolName,
                    argsJson = call.argsJson,
                    thoughtSignature = call.thoughtSignature,
                )
            )
        }
    }

    private fun extractThoughtSubject(chunk: String): String {
        val match = Regex("""\*\*([^*]{2,64})\*\*""").find(chunk)
        return match?.groupValues?.getOrNull(1)?.trim() ?: "Thinking"
    }
}
