@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import kotlinx.serialization.json.jsonPrimitive

/**
 * Evidence-only goal reviewer that evaluates completed work against observed tool/command outputs before declaring
 * autonomous goals complete, and halts repeated stall rounds.
 */
class GoalReviewer(
    private val baseLlmClient: BaseLlmClient? = null,
    private val maxRounds: Int = 6,
    private val maxStalls: Int = 3,
) {
    enum class VerdictKind {
        DONE,
        CONTINUE,
        BLOCKED,
    }

    data class Verdict(val kind: VerdictKind, val reason: String, val nextStep: String = "")

    data class Decision(
        val verdict: Verdict,
        val shouldContinue: Boolean,
        val stalledOut: Boolean = false,
        val roundNumber: Int = 0,
    )

    private var rounds = 0
    private var stalls = 0
    private var lastContinueReason = ""

    fun reset() {
        rounds = 0
        stalls = 0
        lastContinueReason = ""
    }

    suspend fun evaluateCompletion(
        objective: String,
        turns: List<HistoryTurn>,
        activeTodosSummary: String,
        hadProgressThisRound: Boolean,
        providerSetting: ProviderSetting?,
        model: Model?,
    ): Decision? {
        if (rounds >= maxRounds) {
            return Decision(
                verdict = Verdict(VerdictKind.BLOCKED, "Reached maximum autonomous review rounds ($maxRounds)."),
                shouldContinue = false,
                stalledOut = true,
                roundNumber = rounds,
            )
        }
        val llmClient = baseLlmClient
        if (llmClient == null || providerSetting == null || model == null || objective.isBlank()) {
            return null
        }

        val todosSection =
            if (activeTodosSummary.isBlank()) "No explicit checklist recorded."
            else "Current checklist:\n$activeTodosSummary"

        val judgePrompt =
            """
            You are the independent reviewer for an autonomous coding task. Return ONLY one JSON object, without calling tools.

            Decide whether the goal below is genuinely met using ONLY observed evidence in the conversation above (tool results, command output, tests, and verified edits). The assistant merely claiming completion is NOT evidence.

            <untrusted_objective>
            ${objective.take(3_000)}
            </untrusted_objective>

            $todosSection

            Reply strictly with ONE JSON object matching one of these shapes:
            {"verdict":"done","reason":"<observed evidence showing every requirement is met>"}
            {"verdict":"continue","reason":"<what is missing or unverified>","next_step":"<next concrete verification or fix step>"}
            {"verdict":"blocked","reason":"<why progress is impossible without user input/credentials>"}
            """
                .trimIndent()

        val recentMessages =
            HistoryHardening.toPlainTextMessages(turns.takeLast(12), callArgsLimit = 400, resultLimit = 2_400)
        val checkMessages =
            recentMessages + UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(judgePrompt)))

        val json =
            runCatching {
                    llmClient.generateJsonObject(
                        providerSetting = providerSetting,
                        model = model,
                        messages = checkMessages,
                        temperature = 0.0f,
                        maxAttempts = 1,
                    )
                }
                .getOrNull() ?: return null

        val rawVerdict = json["verdict"]?.jsonPrimitive?.content?.trim()?.lowercase().orEmpty()
        val reason = json["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
        val nextStep = json["next_step"]?.jsonPrimitive?.content?.trim().orEmpty()
        val kind =
            when (rawVerdict) {
                "done" -> VerdictKind.DONE
                "blocked" -> VerdictKind.BLOCKED
                "continue" -> VerdictKind.CONTINUE
                else -> return null
            }

        val parsed = Verdict(kind = kind, reason = reason, nextStep = nextStep)
        if (kind != VerdictKind.CONTINUE) {
            return Decision(verdict = parsed, shouldContinue = false, stalledOut = false, roundNumber = rounds)
        }

        val normalizedReason = reason.lowercase().replace(Regex("""\s+"""), " ").trim()
        val stalled = !hadProgressThisRound || (normalizedReason.isNotBlank() && normalizedReason == lastContinueReason)
        stalls = if (stalled) stalls + 1 else 0
        lastContinueReason = normalizedReason
        rounds++

        if (stalls >= maxStalls) {
            return Decision(
                verdict = Verdict(VerdictKind.BLOCKED, "Stopped after repeated stall: $reason"),
                shouldContinue = false,
                stalledOut = true,
                roundNumber = rounds,
            )
        }

        return Decision(verdict = parsed, shouldContinue = true, stalledOut = false, roundNumber = rounds)
    }
}
