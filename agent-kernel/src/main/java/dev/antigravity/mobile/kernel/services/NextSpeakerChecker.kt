@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel.services

import dev.antigravity.mobile.kernel.context.HistoryHardening
import dev.antigravity.mobile.kernel.context.HistoryPart
import dev.antigravity.mobile.kernel.context.HistoryTurn
import dev.antigravity.mobile.kernel.context.TurnRole
import dev.antigravity.mobile.llm.core.BaseLlmClient
import dev.antigravity.mobile.llm.core.MessageRole
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.models.UIMessagePart
import dev.antigravity.mobile.llm.providers.Model
import dev.antigravity.mobile.llm.providers.ProviderSetting
import kotlinx.serialization.json.jsonPrimitive

/**
 * Port of gemini-cli `nextSpeakerChecker.ts`: evaluates when a turn finished without tool calls whether the model
 * stopped mid-thought (e.g. "Next I will...", incomplete statement) and should continue automatically (`model`), or
 * genuinely handed control back to the user (`user`).
 */
class NextSpeakerChecker(private val baseLlmClient: BaseLlmClient? = null) {
    enum class Speaker {
        USER,
        MODEL,
    }

    data class NextSpeakerResult(val nextSpeaker: Speaker, val reasoning: String)

    private val continuationCueRegex =
        Regex(
            """(next,\s*i will|now i will|let me now|i'll now|i will now|proceeding to|next step:)[\s\S]{0,120}$""",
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
            HistoryHardening.toProviderMessages(turns.takeLast(6), includeReasoningContent = false) +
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
