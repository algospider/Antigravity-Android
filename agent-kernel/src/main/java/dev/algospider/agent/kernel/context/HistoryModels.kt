@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.context

import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val SYNTHETIC_THOUGHT_SIGNATURE = "skip_thought_signature_validator"
const val INTERRUPTED_RESPONSE_PLACEHOLDER = "[The previous response was interrupted before it completed.]"
const val LOST_TOOL_RESPONSE_SENTINEL = "The tool execution result was lost due to context management truncation."
const val CONTINUATION_SENTINEL = "[Continuing from previous AI thoughts...]"
const val SYNTHETIC_BINARY_ACK_TEXT = "Binary content received. Proceeding with analysis."

@Serializable
enum class TurnRole {
    USER,
    MODEL,
}

@Serializable
sealed interface HistoryPart {
    @Serializable data class Text(val text: String, val thought: Boolean = false) : HistoryPart

    @Serializable data class ThoughtSignature(val signature: String) : HistoryPart

    @Serializable
    data class FunctionCall(
        val id: String,
        val name: String,
        val argsJson: String,
        val thoughtSignature: String? = null,
    ) : HistoryPart

    @Serializable
    data class FunctionResponse(
        val id: String,
        val name: String,
        val responseText: String,
        val isError: Boolean = false,
        val maskedOutputPath: String? = null,
        val collapsedNotice: Boolean = false,
    ) : HistoryPart

    @Serializable
    data class InlineMedia(val mimeType: String, val base64OrUri: String, val displayName: String? = null) : HistoryPart
}

@Serializable
data class HistoryTurn(
    val id: String = UUID.randomUUID().toString(),
    val role: TurnRole,
    val parts: List<HistoryPart>,
    val reasoningText: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val topicTitle: String? = null,
    val isUserTurnBoundary: Boolean = false,
    val isCompactedSummary: Boolean = false,
) {
    fun plainText(): String =
        parts.filterIsInstance<HistoryPart.Text>().filter { !it.thought }.joinToString("\n") { it.text }
}

/**
 * Guarantees strict API invariants and repairs dangling tool calls before any turn hits Gemini / Claude / OpenAI /
 * DeepSeek:
 * 1. Non-empty turns only (interruptions or empty thoughts become clean placeholders when adjacent to tool calls).
 * 2. Every MODEL `FunctionCall` is paired with a subsequent USER `FunctionResponse` (repairing lost/dangling calls).
 * 3. Every orphan `FunctionResponse` without a matching `FunctionCall` is dropped cleanly.
 * 4. First `FunctionCall` in a MODEL turn carries a `thoughtSignature` (synthetic validator sentinel if missing).
 * 5. Role alternation (USER -> MODEL -> USER -> ..., coalescing adjacent same-role turns) and terminal USER turn.
 */
object HistoryHardening {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun hardenHistory(history: List<HistoryTurn>): List<HistoryTurn> {
        if (history.isEmpty()) return emptyList()

        // Pass 0: strip pure-thought/empty text parts while preserving meaningful text, calls, responses, media.
        val stripped =
            history.mapNotNull { turn ->
                val kept =
                    turn.parts.filter { part ->
                        when (part) {
                            is HistoryPart.Text -> !part.thought && part.text.isNotEmpty()
                            is HistoryPart.ThoughtSignature -> false
                            else -> true
                        }
                    }
                if (kept.isEmpty()) {
                    null
                } else {
                    turn.copy(parts = kept)
                }
            }

        if (stripped.isEmpty()) return emptyList()

        // Pass 1: coalesce consecutive same-role turns unless separating model calls & user responses.
        val coalesced = coalesce(stripped)

        // Pass 2: pair functionCall & functionResponse and ensure thoughtSignature on model tool calls.
        val paired = pairToolsAndEnforceSignatures(coalesced)

        // Pass 3: enforce strict start with USER, alternation, and terminal content.
        return enforceAlternation(paired)
    }

    /**
     * Converts hardened [HistoryTurn]s into provider-neutral [UIMessage]s where each `UIMessagePart.Tool` combines its
     * invocation (`FunctionCall`) AND execution result (`FunctionResponse`), matching how `GoogleProvider`,
     * `ClaudeProvider`, and `ChatCompletionsAPI` expect executed tools inside assistant messages.
     */
    fun toProviderMessages(turns: List<HistoryTurn>, includeReasoningContent: Boolean = true): List<UIMessage> {
        val hardened = hardenHistory(turns)
        val out = mutableListOf<UIMessage>()
        var i = 0
        while (i < hardened.size) {
            val turn = hardened[i]
            if (turn.role == TurnRole.USER) {
                val userParts =
                    turn.parts.mapNotNull { part ->
                        when (part) {
                            is HistoryPart.Text -> UIMessagePart.Text(part.text)
                            is HistoryPart.InlineMedia -> toUiMediaPart(part)
                            is HistoryPart.FunctionResponse ->
                                UIMessagePart.Text("[Tool ${part.name}]: ${part.responseText}")
                            else -> null
                        }
                    }
                if (userParts.isNotEmpty()) {
                    out.add(UIMessage(role = MessageRole.USER, parts = userParts))
                }
                i++
                continue
            }

            // MODEL turn: gather any immediately following USER turn containing FunctionResponses so executed
            // `UIMessagePart.Tool` objects stay paired for Google/Claude/OpenAI serialization.
            val nextTurn = hardened.getOrNull(i + 1)
            val responseById = mutableMapOf<String, HistoryPart.FunctionResponse>()
            val extraUserMediaOrText = mutableListOf<HistoryPart>()
            val consumedNextTurn =
                if (
                    nextTurn != null &&
                        nextTurn.role == TurnRole.USER &&
                        nextTurn.parts.any { it is HistoryPart.FunctionResponse }
                ) {
                    nextTurn.parts.forEach { p ->
                        when (p) {
                            is HistoryPart.FunctionResponse -> responseById[p.id] = p
                            else -> extraUserMediaOrText.add(p)
                        }
                    }
                    true
                } else {
                    false
                }

            val assistantParts = mutableListOf<UIMessagePart>()
            if (includeReasoningContent && turn.reasoningText.isNotBlank()) {
                assistantParts.add(UIMessagePart.Reasoning(turn.reasoningText))
            }
            for (part in turn.parts) {
                when (part) {
                    is HistoryPart.Text -> assistantParts.add(UIMessagePart.Text(part.text))
                    is HistoryPart.FunctionCall -> {
                        val resp = responseById[part.id]
                        val sig = part.thoughtSignature ?: SYNTHETIC_THOUGHT_SIGNATURE
                        val meta = buildJsonObject {
                            put("thoughtSignature", sig)
                            put("apiCallId", part.id)
                        }
                        val outParts =
                            if (resp != null) {
                                listOf(UIMessagePart.Text(resp.responseText))
                            } else {
                                listOf(UIMessagePart.Text(LOST_TOOL_RESPONSE_SENTINEL))
                            }
                        assistantParts.add(
                            UIMessagePart.Tool(
                                toolCallId = part.id,
                                toolName = part.name,
                                input = part.argsJson,
                                output = outParts,
                                metadata = meta,
                            )
                        )
                    }
                    is HistoryPart.InlineMedia -> toUiMediaPart(part)?.let { assistantParts.add(it) }
                    else -> Unit
                }
            }
            if (assistantParts.isNotEmpty()) {
                out.add(UIMessage(role = MessageRole.ASSISTANT, parts = assistantParts))
            }
            if (extraUserMediaOrText.isNotEmpty()) {
                val trailingParts =
                    extraUserMediaOrText.mapNotNull { part ->
                        when (part) {
                            is HistoryPart.Text -> UIMessagePart.Text(part.text)
                            is HistoryPart.InlineMedia -> toUiMediaPart(part)
                            else -> null
                        }
                    }
                if (trailingParts.isNotEmpty()) {
                    out.add(UIMessage(role = MessageRole.USER, parts = trailingParts))
                }
            }
            i += if (consumedNextTurn) 2 else 1
        }
        return out
    }

    /**
     * Repairs an interrupted history restored from disk by supplying synthetic tool responses for any dangling
     * [HistoryPart.FunctionCall] lacking a following response.
     */
    fun repairInterruptedHistory(history: List<HistoryTurn>): List<HistoryTurn> {
        if (history.isEmpty()) return emptyList()
        val out = history.toMutableList()
        val last = out.last()
        val calls = last.parts.filterIsInstance<HistoryPart.FunctionCall>()
        if (last.role == TurnRole.MODEL && calls.isNotEmpty()) {
            out.add(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        calls.map { call ->
                            HistoryPart.FunctionResponse(
                                id = call.id,
                                name = call.name,
                                responseText = LOST_TOOL_RESPONSE_SENTINEL,
                                isError = true,
                            )
                        },
                )
            )
            out.add(
                HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text(INTERRUPTED_RESPONSE_PLACEHOLDER)))
            )
        }
        return out
    }

    private fun coalesce(turns: List<HistoryTurn>): List<HistoryTurn> {
        val result = mutableListOf<HistoryTurn>()
        for (turn in turns) {
            val prev = result.lastOrNull()
            if (prev != null && prev.role == turn.role && !turn.isUserTurnBoundary) {
                result[result.lastIndex] =
                    prev.copy(
                        parts = prev.parts + turn.parts,
                        reasoningText =
                            listOf(prev.reasoningText, turn.reasoningText).filter { it.isNotBlank() }.joinToString("\n"),
                    )
            } else {
                result.add(turn)
            }
        }
        return result
    }

    private fun pairToolsAndEnforceSignatures(turns: List<HistoryTurn>): List<HistoryTurn> {
        val out = mutableListOf<HistoryTurn>()
        var idx = 0
        while (idx < turns.size) {
            val current = turns[idx]
            if (current.role == TurnRole.USER) {
                // Drop orphan functionResponses in a user turn that didn't immediately follow a model turn with
                // matching calls.
                val filtered = current.parts.filter { it !is HistoryPart.FunctionResponse }
                if (filtered.isNotEmpty()) {
                    out.add(current.copy(parts = filtered))
                }
                idx++
                continue
            }

            // MODEL turn
            val calls = current.parts.filterIsInstance<HistoryPart.FunctionCall>()
            val signedParts =
                if (calls.isNotEmpty()) {
                    var seenFirstCall = false
                    current.parts.map { part ->
                        if (part is HistoryPart.FunctionCall) {
                            if (!seenFirstCall) {
                                seenFirstCall = true
                                if (part.thoughtSignature.isNullOrBlank()) {
                                    part.copy(thoughtSignature = SYNTHETIC_THOUGHT_SIGNATURE)
                                } else {
                                    part
                                }
                            } else {
                                part
                            }
                        } else {
                            part
                        }
                    }
                } else {
                    current.parts
                }
            out.add(current.copy(parts = signedParts))

            if (calls.isEmpty()) {
                idx++
                continue
            }

            val next = turns.getOrNull(idx + 1)
            val expectedIds = calls.map { it.id }.toSet()
            val responseParts =
                if (next != null && next.role == TurnRole.USER) {
                    next.parts.filterIsInstance<HistoryPart.FunctionResponse>().filter { it.id in expectedIds }
                } else {
                    emptyList()
                }
            val answeredIds = responseParts.map { it.id }.toSet()
            val repairedResponses =
                calls.mapNotNull { call ->
                    responseParts.firstOrNull { it.id == call.id }
                        ?: HistoryPart.FunctionResponse(
                            id = call.id,
                            name = call.name,
                            responseText = LOST_TOOL_RESPONSE_SENTINEL,
                            isError = true,
                        )
                }
            val otherUserParts =
                if (next != null && next.role == TurnRole.USER) {
                    next.parts.filter { it !is HistoryPart.FunctionResponse }
                } else {
                    emptyList()
                }

            out.add(
                HistoryTurn(
                    id = next?.id ?: UUID.randomUUID().toString(),
                    role = TurnRole.USER,
                    parts = repairedResponses + otherUserParts,
                    timestampMs = next?.timestampMs ?: System.currentTimeMillis(),
                    isUserTurnBoundary = next?.isUserTurnBoundary ?: false,
                )
            )
            idx += if (next != null && next.role == TurnRole.USER) 2 else 1
        }
        return out
    }

    private fun enforceAlternation(turns: List<HistoryTurn>): List<HistoryTurn> {
        if (turns.isEmpty()) return emptyList()
        val list = turns.toMutableList()
        if (list.first().role != TurnRole.USER) {
            list.add(
                0,
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text(CONTINUATION_SENTINEL)),
                    isUserTurnBoundary = true,
                ),
            )
        }
        val normalized = mutableListOf<HistoryTurn>()
        for (turn in list) {
            val prev = normalized.lastOrNull()
            if (prev != null && prev.role == turn.role) {
                normalized[normalized.lastIndex] = prev.copy(parts = prev.parts + turn.parts)
            } else {
                normalized.add(turn)
            }
        }
        return normalized
    }

    private fun toUiMediaPart(part: HistoryPart.InlineMedia): UIMessagePart? {
        val mime = part.mimeType.lowercase()
        return when {
            mime.startsWith("image/") -> UIMessagePart.Image(url = part.base64OrUri)
            mime.startsWith("audio/") -> UIMessagePart.Audio(url = part.base64OrUri)
            mime.startsWith("video/") -> UIMessagePart.Video(url = part.base64OrUri)
            mime == "application/pdf" || !part.displayName.isNullOrBlank() ->
                UIMessagePart.Document(
                    url = part.base64OrUri,
                    fileName = part.displayName ?: "attachment.pdf",
                    mime = part.mimeType,
                )
            else -> null
        }
    }

    /**
     * Converts recent turns into tool-free plain-text [UIMessage]s for auxiliary passes (`tools = emptyList()`) so
     * strict OpenAI/Anthropic endpoints never reject orphan `tool_use` / `tool_calls` blocks without tool schemas.
     */
    fun toPlainTextMessages(
        turns: List<HistoryTurn>,
        callArgsLimit: Int = 200,
        resultLimit: Int = 600,
    ): List<UIMessage> {
        val out = mutableListOf<UIMessage>()
        for (turn in turns) {
            val text =
                turn.parts
                    .mapNotNull { part ->
                        when (part) {
                            is HistoryPart.Text -> if (part.thought) null else part.text
                            is HistoryPart.FunctionCall ->
                                "[ToolCall ${part.name}(${part.argsJson.take(callArgsLimit)})]"
                            is HistoryPart.FunctionResponse ->
                                "[ToolResult ${part.name}: ${part.responseText.take(resultLimit)}]"
                            else -> null
                        }
                    }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                    .trim()
            if (text.isBlank()) continue
            val role = if (turn.role == TurnRole.MODEL) MessageRole.ASSISTANT else MessageRole.USER
            val prev = out.lastOrNull()
            if (prev != null && prev.role == role) {
                val mergedText =
                    (prev.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text } + "\n" + text)
                        .trim()
                out[out.lastIndex] = UIMessage(role = role, parts = listOf(UIMessagePart.Text(mergedText)))
            } else {
                out.add(UIMessage(role = role, parts = listOf(UIMessagePart.Text(text))))
            }
        }
        if (out.firstOrNull()?.role == MessageRole.ASSISTANT) {
            out.add(0, UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(CONTINUATION_SENTINEL))))
        }
        return out
    }
}
