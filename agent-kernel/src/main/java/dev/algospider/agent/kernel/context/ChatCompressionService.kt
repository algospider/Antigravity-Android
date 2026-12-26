@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.context

import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.TokenEstimator
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Port of gemini-cli `ChatCompressionService`:
 * 1. `collapseOlderFunctionResponses`: preserves the last 3 turns & exempt retrieval tools, collapsing older verbose
 *    tool payloads.
 * 2. `findCompressSplitPoint`: splits cleanly at user turn boundaries preserving the newest `preserveFraction` (~30%)
 *    tokens.
 * 3. `compressHistory`: summarizes the evicted prefix via structured `<state_snapshot>` XML (preserving approved plan
 *    status, key knowledge, file trail, task state).
 */
class ChatCompressionService(private val baseLlmClient: BaseLlmClient) {
    enum class CompressionStatus {
        NOOP,
        COMPRESSED,
        FAILED_EMPTY_SUMMARY,
        FAILED_INFLATED_TOKEN_COUNT,
        ERROR,
    }

    data class CompressionResult(
        val status: CompressionStatus,
        val newHistory: List<HistoryTurn>,
        val originalTokenCount: Int,
        val newTokenCount: Int,
        val snapshotXml: String = "",
    )

    private val protectedRecentTurnCount = 3
    private val collapseMinChars = 2_400
    private val exemptCollapseTools =
        setOf("read_file", "glob", "grep_search", "list_directory", "read_many_files", "read_earlier")

    fun shouldCompress(turns: List<HistoryTurn>, modelId: String, thresholdRatio: Float = 0.50f): Boolean {
        val limit = TokenLimits.tokenLimit(modelId)
        val estimated = estimateTurnsTokens(turns)
        return estimated >= (limit * thresholdRatio).roundToInt()
    }

    fun collapseOlderFunctionResponses(turns: List<HistoryTurn>): List<HistoryTurn> {
        if (turns.size <= protectedRecentTurnCount * 2) return turns
        val boundaryIndices = turns.indices.filter { turns[it].role == TurnRole.USER && turns[it].isUserTurnBoundary }
        val cutoffIndex =
            if (boundaryIndices.size > protectedRecentTurnCount) {
                boundaryIndices[boundaryIndices.size - protectedRecentTurnCount]
            } else {
                (turns.size - protectedRecentTurnCount * 2).coerceAtLeast(0)
            }

        return turns.mapIndexed { idx, turn ->
            if (idx >= cutoffIndex) return@mapIndexed turn
            val updatedParts =
                turn.parts.map { part ->
                    if (
                        part is HistoryPart.FunctionResponse &&
                            !part.collapsedNotice &&
                            part.name !in exemptCollapseTools &&
                            part.responseText.length >= collapseMinChars
                    ) {
                        val firstLine = part.responseText.lineSequence().firstOrNull()?.take(180).orEmpty()
                        val summary =
                            "[Collapsed older tool response for '${part.name}' (${part.responseText.length} chars). Lead: $firstLine" +
                                (part.maskedOutputPath?.let { " | Disk path: $it" } ?: "") +
                                "]"
                        part.copy(responseText = summary, collapsedNotice = true)
                    } else {
                        part
                    }
                }
            turn.copy(parts = updatedParts)
        }
    }

    /**
     * Port of `findCompressSplitPoint`: finds the first clean index to keep (preserving trailing fraction). Never
     * splits inside a model functionCall / user functionResponse pair.
     */
    fun findCompressSplitPoint(turns: List<HistoryTurn>, preserveFraction: Double = 0.30): Int {
        if (turns.size < 4) return 0
        val tokenCounts = turns.map { estimateTurnTokens(it) }
        val total = tokenCounts.sum().coerceAtLeast(1)
        val keepTarget = ceil(total * preserveFraction).toInt()

        var keptTokens = 0
        var candidateSplit = turns.size
        for (i in turns.indices.reversed()) {
            keptTokens += tokenCounts[i]
            val turn = turns[i]
            val isCleanUserStart = turn.role == TurnRole.USER && turn.parts.none { it is HistoryPart.FunctionResponse }
            if (isCleanUserStart) {
                candidateSplit = i
                if (keptTokens >= keepTarget && i > 0) {
                    return i
                }
            }
        }
        if (candidateSplit in 1 until turns.size) return candidateSplit

        // Inside long single-turn tool loops (no clean USER boundary after index 0), split cleanly before a
        // MODEL turn whose predecessor is USER so FunctionCall/FunctionResponse pairs are never orphaned.
        keptTokens = 0
        var modelCandidateSplit = 0
        for (i in turns.indices.reversed()) {
            keptTokens += tokenCounts[i]
            val turn = turns[i]
            val isSafeModelStep = i >= 2 && turn.role == TurnRole.MODEL && turns[i - 1].role == TurnRole.USER
            if (isSafeModelStep) {
                modelCandidateSplit = i
                if (keptTokens >= keepTarget) {
                    return i
                }
            }
        }
        return if (modelCandidateSplit in 2 until turns.size) modelCandidateSplit else 0
    }

    suspend fun compressHistory(
        turns: List<HistoryTurn>,
        providerSetting: ProviderSetting,
        model: Model,
        compressionSystemPrompt: String,
        approvedPlanPath: String? = null,
        archiveBeforeCompress: ((List<HistoryTurn>) -> Unit)? = null,
        force: Boolean = false,
        thresholdRatio: Float = 0.50f,
    ): CompressionResult {
        val collapsed = collapseOlderFunctionResponses(turns)
        val originalTokens = estimateTurnsTokens(collapsed)
        if (!force && !shouldCompress(collapsed, model.modelId, thresholdRatio)) {
            return CompressionResult(
                status = CompressionStatus.NOOP,
                newHistory = collapsed,
                originalTokenCount = originalTokens,
                newTokenCount = originalTokens,
            )
        }

        val splitIndex = findCompressSplitPoint(collapsed, preserveFraction = 0.30)
        if (splitIndex <= 0) {
            return CompressionResult(
                status = CompressionStatus.NOOP,
                newHistory = collapsed,
                originalTokenCount = originalTokens,
                newTokenCount = originalTokens,
            )
        }

        val toCompress = collapsed.subList(0, splitIndex)
        val toKeep = collapsed.subList(splitIndex, collapsed.size)
        archiveBeforeCompress?.invoke(toCompress)

        // Enforce reverse token budget truncation for history fed into the compression summarizer.
        val budgetedSource = truncateOldestToBudget(toCompress, maxTokens = 96_000)
        val transcript = formatTurnsForSummarizer(budgetedSource, approvedPlanPath)

        val messages =
            listOf(
                UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(compressionSystemPrompt))),
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(transcript))),
            )

        return try {
            val reply =
                baseLlmClient.generateTextWithRetry(
                    providerSetting = providerSetting,
                    model = model,
                    messages = messages,
                    temperature = 0.2f,
                    maxAttempts = 3,
                )
            val summaryRaw =
                reply.choices
                    .firstOrNull()
                    ?.message
                    ?.parts
                    ?.filterIsInstance<UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text }
                    .orEmpty()
                    .trim()

            if (summaryRaw.isBlank()) {
                return CompressionResult(
                    status = CompressionStatus.FAILED_EMPTY_SUMMARY,
                    newHistory = collapsed,
                    originalTokenCount = originalTokens,
                    newTokenCount = originalTokens,
                )
            }

            val snapshotXml = extractOrWrapSnapshot(summaryRaw)
            val summaryTurn =
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(
                            HistoryPart.Text(
                                "[Compressed Earlier Conversation State Snapshot — use `read_earlier` if you need verbatim older turns]\n$snapshotXml"
                            )
                        ),
                    isUserTurnBoundary = true,
                    isCompactedSummary = true,
                )
            val summaryAckTurn =
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.Text("Understood. Continuing cleanly from the state snapshot.")),
                )

            val prefixTurns =
                if (toKeep.firstOrNull()?.role == TurnRole.MODEL) {
                    listOf(summaryTurn)
                } else {
                    listOf(summaryTurn, summaryAckTurn)
                }
            val compressedHistory = HistoryHardening.hardenHistory(prefixTurns + toKeep)
            val newTokens = estimateTurnsTokens(compressedHistory)

            if (!force && newTokens >= originalTokens) {
                return CompressionResult(
                    status = CompressionStatus.FAILED_INFLATED_TOKEN_COUNT,
                    newHistory = collapsed,
                    originalTokenCount = originalTokens,
                    newTokenCount = newTokens,
                )
            }

            CompressionResult(
                status = CompressionStatus.COMPRESSED,
                newHistory = compressedHistory,
                originalTokenCount = originalTokens,
                newTokenCount = newTokens,
                snapshotXml = snapshotXml,
            )
        } catch (_: Throwable) {
            CompressionResult(
                status = CompressionStatus.ERROR,
                newHistory = collapsed,
                originalTokenCount = originalTokens,
                newTokenCount = originalTokens,
            )
        }
    }

    private fun truncateOldestToBudget(turns: List<HistoryTurn>, maxTokens: Int): List<HistoryTurn> {
        var total = 0
        val kept = ArrayDeque<HistoryTurn>()
        for (i in turns.indices.reversed()) {
            val t = turns[i]
            val cost = estimateTurnTokens(t)
            if (kept.isNotEmpty() && total + cost > maxTokens) break
            kept.addFirst(t)
            total += cost
        }
        return kept.toList()
    }

    private fun formatTurnsForSummarizer(turns: List<HistoryTurn>, approvedPlanPath: String?): String = buildString {
        if (!approvedPlanPath.isNullOrBlank()) {
            append("Approved Plan File: ").append(approvedPlanPath).append("\n\n")
        }
        turns.forEachIndexed { idx, turn ->
            append("[Turn ").append(idx + 1).append(" | ").append(turn.role.name).append("]\n")
            turn.parts.forEach { part ->
                when (part) {
                    is HistoryPart.Text -> if (!part.thought) append(part.text).append('\n')
                    is HistoryPart.FunctionCall ->
                        append("-> ToolCall ")
                            .append(part.name)
                            .append('(')
                            .append(part.argsJson.take(400))
                            .append(")\n")
                    is HistoryPart.FunctionResponse ->
                        append("<- ToolResult ")
                            .append(part.name)
                            .append(": ")
                            .append(part.responseText.take(1200))
                            .append('\n')
                    is HistoryPart.InlineMedia ->
                        append("[Media: ")
                            .append(part.mimeType)
                            .append(" ")
                            .append(part.displayName.orEmpty())
                            .append("]\n")
                    is HistoryPart.ThoughtSignature -> Unit
                }
            }
            append('\n')
        }
        append("\nFirst think privately if needed, then produce the complete <state_snapshot>...</state_snapshot> XML.")
    }

    private fun extractOrWrapSnapshot(raw: String): String {
        val match = Regex("""<state_snapshot>[\s\S]*?</state_snapshot>""", RegexOption.IGNORE_CASE).find(raw)
        if (match != null) return match.value
        return "<state_snapshot>\n<overall_goal>$raw</overall_goal>\n</state_snapshot>"
    }

    companion object {
        fun estimateTurnTokens(turn: HistoryTurn): Int =
            6 +
                turn.parts.sumOf { part ->
                    when (part) {
                        is HistoryPart.Text -> TokenEstimator.estimateTextTokens(part.text)
                        is HistoryPart.FunctionCall ->
                            TokenEstimator.estimateTextTokens(part.name) +
                                TokenEstimator.estimateTextTokens(part.argsJson) +
                                24
                        is HistoryPart.FunctionResponse ->
                            TokenEstimator.estimateTextTokens(part.name) +
                                TokenEstimator.estimateTextTokens(part.responseText) +
                                16
                        is HistoryPart.InlineMedia -> 512
                        is HistoryPart.ThoughtSignature -> 0
                    }
                }

        fun estimateTurnsTokens(turns: List<HistoryTurn>): Int = turns.sumOf { estimateTurnTokens(it) }
    }
}
