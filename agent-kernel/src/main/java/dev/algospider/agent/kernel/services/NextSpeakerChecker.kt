@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import kotlinx.serialization.json.jsonPrimitive

/**
 * Evaluates when a turn finishes without tool calls whether the model stopped mid-thought (e.g. "Next I will...",
 * incomplete statement) and should continue automatically (`model`), or genuinely handed control back to the user
 * (`user`).
 */
class NextSpeakerChecker(private val baseLlmClient: BaseLlmClient? = null) {
    enum class Speaker {
        USER,
        MODEL,
    }

    data class NextSpeakerResult(val nextSpeaker: Speaker, val reasoning: String)

    private val continuationCueRegex =
        Regex(
            """(next,\s*i will|now i will|let me now|i'll now|i will now|i will start by|let me first|first,?\s*(?:i(?:'ll| will)|let's|we need to)|proceeding to|next step:)[\s\S]{0,140}$""",
            RegexOption.IGNORE_CASE,
        )

    private val unexecutedActionPromiseRegex =
        Regex(
            """^(?:i(?:'ll| will)(?:\s+now|\s+first)?|let\s+(?:me|us))\s+(?:check|inspect|read|look\s+at|examine|search|open|run|test|investigate|start\s+by)\b[\s\S]{0,220}$""",
            RegexOption.IGNORE_CASE,
        )

    suspend fun checkNextSpeaker(
        turns: List<HistoryTurn>,
        providerSetting: ProviderSetting?,
        model: Model?,
        hasUnfinishedTodos: Boolean = false,
        useLlmClassifier: Boolean = true,
    ): NextSpeakerResult? {
        val lastTurn = turns.lastOrNull() ?: return null
        if (lastTurn.role == TurnRole.USER) {
            return NextSpeakerResult(Speaker.MODEL, "Last turn in history is a user message.")
        }
        val text = lastTurn.plainText().trim()
        if (text.isEmpty() && lastTurn.parts.none { it is HistoryPart.FunctionCall }) {
            return NextSpeakerResult(Speaker.MODEL, "Last model turn produced empty text.")
        }
        if (text.endsWith("?")) {
            return NextSpeakerResult(Speaker.USER, "Model ended with a question to the user.")
        }
        if (continuationCueRegex.containsMatchIn(text)) {
            return NextSpeakerResult(Speaker.MODEL, "Model explicitly stated an immediate next action.")
        }
        if (unexecutedActionPromiseRegex.containsMatchIn(text) && text.lines().size <= 4) {
            return NextSpeakerResult(Speaker.MODEL, "Model promised to inspect/act without invoking a tool.")
        }
        if (
            !useLlmClassifier ||
                !hasUnfinishedTodos ||
                baseLlmClient == null ||
                providerSetting == null ||
                model == null
        ) {
            return NextSpeakerResult(Speaker.USER, "Turn completed cleanly.")
        }

        val checkMessages =
            HistoryHardening.toPlainTextMessages(turns.takeLast(6), callArgsLimit = 140, resultLimit = 320) +
                UIMessage(
                    role = MessageRole.USER,
                    parts =
                        listOf(
                            UIMessagePart.Text(
                                """
                                Analyze whether the assistant just completed its response and is waiting for the user (`user`), OR stated an intention to take another immediate action right now (`model`).
                                Reply strictly in JSON:
                                {"reasoning":"...","next_speaker":"user"|"model"}
                                """
                                    .trimIndent()
                            )
                        ),
                )

        return try {
            val res =
                baseLlmClient.generateJsonObject(
                    providerSetting = providerSetting,
                    model = model,
                    messages = checkMessages,
                    temperature = 0.0f,
                    maxAttempts = 1,
                )
            val speaker =
                if (res["next_speaker"]?.jsonPrimitive?.content?.equals("model", ignoreCase = true) == true) {
                    Speaker.MODEL
                } else {
                    Speaker.USER
                }
            val why = res["reasoning"]?.jsonPrimitive?.content.orEmpty()
            NextSpeakerResult(speaker, why)
        } catch (_: Throwable) {
            null
        }
    }
}
