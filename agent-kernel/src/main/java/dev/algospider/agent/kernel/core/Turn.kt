@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.core

import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.SYNTHETIC_THOUGHT_SIGNATURE
import dev.algospider.agent.kernel.scheduler.PendingToolCall
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.core.InvalidStreamException
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.handleMessageChunk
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
 * Consumes streaming [MessageChunk]s via `List<UIMessage>.handleMessageChunk`, emits incremental [GeminiEvent] deltas
 * (thoughts, text, usage), and extracts finalized tool calls or invalid-stream classifications
 * (`THINKING_ONLY_RESPONSE`, `NO_RESPONSE_TEXT`).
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

    private var emittedVisibleLen = 0
    private var emittedInlineThinkLen = 0

    fun consumeChunk(chunk: MessageChunk): List<GeminiEvent> {
        val prevAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT }
        val prevRawStructReasoning =
            prevAssistant
                ?.parts
                ?.filterIsInstance<UIMessagePart.Reasoning>()
                ?.joinToString("") { it.reasoning }
                .orEmpty()
        val prevReasoningLen = sanitizeForStreaming(prevRawStructReasoning, isFinal = false).length

        assembled = assembled.handleMessageChunk(chunk)
        chunk.usage?.let { lastUsage = it }

        val choice = chunk.choices.firstOrNull()
        choice?.finishReason?.let { finishReason = it }

        val updatedAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT } ?: return emptyList()

        val events = mutableListOf<GeminiEvent>()
        val fullRawText = updatedAssistant.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val (rawVisibleText, rawInlineThinkText) = splitInlineThinkSegments(fullRawText, isFinal = false)
        val visibleText = sanitizeForStreaming(rawVisibleText, isFinal = false)
        val inlineThinkText = sanitizeForStreaming(rawInlineThinkText, isFinal = false)

        val rawStructReasoning =
            updatedAssistant.parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning }
        val fullStructReasoning = sanitizeForStreaming(rawStructReasoning, isFinal = false)
        if (fullStructReasoning.length > prevReasoningLen) {
            val delta = fullStructReasoning.substring(prevReasoningLen)
            if (delta.isNotEmpty()) {
                reasoningText.append(delta)
                events.add(GeminiEvent.Thought(extractThoughtSubject(delta), delta))
            }
        }
        if (inlineThinkText.length > emittedInlineThinkLen) {
            val delta = inlineThinkText.substring(emittedInlineThinkLen)
            emittedInlineThinkLen = inlineThinkText.length
            if (delta.isNotEmpty()) {
                reasoningText.append(delta)
                events.add(GeminiEvent.Thought(extractThoughtSubject(delta), delta))
            }
        }
        if (visibleText.length > emittedVisibleLen) {
            val delta = visibleText.substring(emittedVisibleLen)
            emittedVisibleLen = visibleText.length
            if (delta.isNotEmpty()) {
                responseText.append(delta)
                events.add(GeminiEvent.Content(delta))
            }
        }

        chunk.usage?.let { events.add(GeminiEvent.UsageUpdate(it)) }
        return events
    }

    fun finalizeStream(): GeminiEvent {
        val lastAssistant = assembled.drop(1).lastOrNull { it.role == MessageRole.ASSISTANT }
        val fullRawText =
            lastAssistant?.parts?.filterIsInstance<UIMessagePart.Text>()?.joinToString("") { it.text }.orEmpty()
        val (rawVisibleText, rawInlineThinkText) = splitInlineThinkSegments(fullRawText, isFinal = true)
        val visibleText = sanitizeForStreaming(rawVisibleText, isFinal = true)
        val inlineThinkText = sanitizeForStreaming(rawInlineThinkText, isFinal = true)
        val rawStructReasoning =
            lastAssistant
                ?.parts
                ?.filterIsInstance<UIMessagePart.Reasoning>()
                ?.joinToString("") { it.reasoning }
                .orEmpty()
        val finalStructReasoning = sanitizeForStreaming(rawStructReasoning, isFinal = true)
        if (inlineThinkText.length > emittedInlineThinkLen) {
            val tail = inlineThinkText.substring(emittedInlineThinkLen)
            emittedInlineThinkLen = inlineThinkText.length
            reasoningText.append(tail)
        }
        if (visibleText.length > emittedVisibleLen) {
            val tail = visibleText.substring(emittedVisibleLen)
            emittedVisibleLen = visibleText.length
            responseText.append(tail)
        }
        if (finalStructReasoning.isEmpty() && inlineThinkText.isEmpty() && reasoningText.isNotEmpty()) {
            // Clear partial control tokens if all reasoning turned out to be harmony channel noise.
            reasoningText.setLength(0)
        }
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
            val parsedResult = ToolRegistry.parseArgsResult(tool.input)
            val truncatedByLength =
                finishReason.equals("MAX_TOKENS", ignoreCase = true) || finishReason.equals("length", ignoreCase = true)
            val effectiveParseError =
                parsedResult.parseError?.let { err ->
                    if (truncatedByLength) {
                        "$err (Output hit token limit mid-tool-call; break large writes/edits into smaller calls or use replace/apply_patch.)"
                    } else {
                        err
                    }
                }
            val callId = tool.toolCallId.ifBlank { "call_${promptId}_${UUID.randomUUID().toString().take(8)}" }
            pendingToolCalls.add(
                PendingToolCall(
                    callId = callId,
                    toolName = tool.toolName,
                    argsJson = tool.input,
                    parsedArgs = parsedResult.args,
                    thoughtSignature = resolvedSig,
                    parseError = effectiveParseError,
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

    private fun splitInlineThinkSegments(raw: String, isFinal: Boolean): Pair<String, String> {
        if (!raw.contains('<')) return raw to ""
        val visible = StringBuilder()
        val thought = StringBuilder()
        var idx = 0
        var inThink = false
        while (idx < raw.length) {
            if (!inThink) {
                val openIdx = raw.indexOf("<think>", idx, ignoreCase = true)
                if (openIdx < 0) {
                    val tail = raw.substring(idx)
                    if (!isFinal && looksLikePartialTagPrefix(tail, "<think>")) {
                        val cut = tail.lastIndexOf('<')
                        visible.append(tail.substring(0, cut))
                    } else {
                        visible.append(tail)
                    }
                    break
                }
                visible.append(raw.substring(idx, openIdx))
                idx = openIdx + 7
                inThink = true
            } else {
                val closeIdx = raw.indexOf("</think>", idx, ignoreCase = true)
                if (closeIdx < 0) {
                    val tail = raw.substring(idx)
                    if (!isFinal && looksLikePartialTagPrefix(tail, "</think>")) {
                        val cut = tail.lastIndexOf('<')
                        thought.append(tail.substring(0, cut))
                    } else {
                        thought.append(tail)
                    }
                    break
                }
                thought.append(raw.substring(idx, closeIdx))
                idx = closeIdx + 8
                inThink = false
            }
        }
        return visible.toString() to thought.toString()
    }

    private fun looksLikePartialTagPrefix(tail: String, tag: String): Boolean {
        val ltIdx = tail.lastIndexOf('<')
        if (ltIdx < 0) return false
        val suffix = tail.substring(ltIdx).lowercase()
        return suffix.length < tag.length && tag.startsWith(suffix)
    }

    private fun sanitizeForStreaming(raw: String, isFinal: Boolean): String {
        val sanitized = sanitizeModelControlArtifacts(raw)
        if (isFinal) return sanitized
        val partialIdx = sanitized.lastIndexOf("<|")
        if (partialIdx >= 0 && sanitized.indexOf("|>", partialIdx) < 0) {
            return sanitized.substring(0, partialIdx)
        }
        val rflIdx = sanitized.lastIndexOf("<rfl:")
        if (rflIdx >= 0 && sanitized.indexOf("</rfl:", rflIdx) < 0) {
            return sanitized.substring(0, rflIdx)
        }
        if (sanitized.endsWith("◀")) {
            return sanitized.dropLast(1)
        }
        return sanitized
    }

    companion object {
        private val CONTROL_TOKEN_SEGMENT_REGEX =
            Regex(
                """(?:◀\s*)?<\|(?:constrain|channel|message|start|end|call|return)\|>(?:\s*(?:assistant|user|system|analysis|commentary|final|xml|json)(?:\s+to=[^\s<]+)?)?""",
                RegexOption.IGNORE_CASE,
            )
        private val RFL_PARAM_BLOCK_REGEX =
            Regex("""<rfl:parameter\b[^>]*>[\s\S]*?(?:</rfl:parameter>|$)""", RegexOption.IGNORE_CASE)

        fun sanitizeModelControlArtifacts(raw: String): String {
            if (!raw.contains("<|") && !raw.contains("<rfl:", ignoreCase = true) && !raw.startsWith("◀")) {
                return raw
            }
            var cleaned = RFL_PARAM_BLOCK_REGEX.replace(raw, "")
            cleaned = CONTROL_TOKEN_SEGMENT_REGEX.replace(cleaned, "")
            cleaned = cleaned.replace(Regex("""^\s*◀\s*"""), "")
            return if (cleaned.isBlank()) "" else cleaned
        }
    }
}
