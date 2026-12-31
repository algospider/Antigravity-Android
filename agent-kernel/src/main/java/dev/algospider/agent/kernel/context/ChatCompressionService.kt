@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.context

import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.LlmErrorClassifier
import dev.algospider.agent.llm.core.LlmFailureKind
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
 * Context history compaction service:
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
        val updateMode: Boolean = false,
        val nudged: Boolean = false,
    )

    private val protectedRecentTurnCount = 3
    private val protectedTailTurns = 10
    private val collapseMinChars = 2_400
    private val retrievalCollapseMinChars = 4_000
    private val callArgsCollapseMinChars = 3_600
    private val exemptCollapseTools =
        setOf("read_file", "glob", "grep_search", "list_directory", "read_many_files", "read_earlier")
    private val largeWriteArgTools = setOf("write_file", "write_to_file", "replace", "edit_file", "apply_patch")

    fun shouldCompress(turns: List<HistoryTurn>, modelId: String, thresholdRatio: Float = 0.50f): Boolean {
        val limit = TokenLimits.tokenLimit(modelId)
        val estimated = estimateTurnsTokens(turns)
        return estimated >= (limit * thresholdRatio).roundToInt()
    }

    fun collapseOlderFunctionResponses(turns: List<HistoryTurn>): List<HistoryTurn> {
        if (turns.size <= protectedRecentTurnCount * 2) return turns
        val boundaryIndices = turns.indices.filter { turns[it].role == TurnRole.USER && turns[it].isUserTurnBoundary }
        val boundaryCutoff =
            if (boundaryIndices.size > protectedRecentTurnCount) {
                boundaryIndices[boundaryIndices.size - protectedRecentTurnCount]
            } else {
                0
            }
        // In single-turn autonomous runs with dozens of tool loops, never keep > protectedTailTurns verbatim.
        val rawTailCutoff = (turns.size - protectedTailTurns).coerceAtLeast(0)
        val deepRetrievalCutoff = (turns.size - (protectedTailTurns + 6)).coerceAtLeast(0)
        val cutoffIndex = maxOf(boundaryCutoff, rawTailCutoff)

        return turns.mapIndexed { idx, turn ->
            if (idx >= cutoffIndex) return@mapIndexed turn
            val updatedParts =
                turn.parts.map { part ->
                    when {
                        part is HistoryPart.FunctionResponse &&
                            !part.collapsedNotice &&
                            (part.name !in exemptCollapseTools ||
                                (idx < deepRetrievalCutoff && part.responseText.length >= retrievalCollapseMinChars)) &&
                            part.responseText.length >= collapseMinChars -> {
                            val firstLine = part.responseText.lineSequence().firstOrNull()?.take(180).orEmpty()
                            val retrievalNote =
                                if (part.name in exemptCollapseTools) " | Call `${part.name}` again if needed" else ""
                            val summary =
                                "[Collapsed older tool response for '${part.name}' (${part.responseText.length} chars). Lead: $firstLine" +
                                    (part.maskedOutputPath?.let { " | Disk path: $it" } ?: "") +
                                    retrievalNote +
                                    "]"
                            part.copy(responseText = summary, collapsedNotice = true)
                        }
                        part is HistoryPart.FunctionCall &&
                            part.name in largeWriteArgTools &&
                            part.argsJson.length >= callArgsCollapseMinChars -> {
                            part.copy(argsJson = buildCollapsedWriteArgsJson(part.argsJson))
                        }
                        else -> part
                    }
                }
            turn.copy(parts = updatedParts)
        }
    }

    private fun buildCollapsedWriteArgsJson(argsJson: String): String {
        val pathMatch = Regex(""""(?:file_path|path|filePath|target_file)"\s*:\s*"([^"]{1,300})"""").find(argsJson)
        val escapedPath =
            (pathMatch?.groupValues?.getOrNull(1) ?: "unknown").replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"file_path":"$escapedPath","collapsed_args_chars":${argsJson.length},"note":"Previous file edit args collapsed; read file on disk for latest contents."}"""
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
        val hasCompactedPrefix = turns.firstOrNull()?.isCompactedSummary == true
        val maxBoundaryKeepBudget = ceil(total * maxOf(preserveFraction, 0.55)).toInt()

        var keptTokens = 0
        var fallbackCleanSplit = turns.size
        for (i in turns.indices.reversed()) {
            keptTokens += tokenCounts[i]
            val turn = turns[i]
            val isCleanUserStart = turn.role == TurnRole.USER && turn.parts.none { it is HistoryPart.FunctionResponse }
            if (isCleanUserStart && i > 0) {
                val reCompressingOnlyOldSnapshot = hasCompactedPrefix && i <= 2
                val tailCount = turns.size - i
                val keepsExcessiveSingleLoop = keptTokens > maxBoundaryKeepBudget && tailCount >= 10
                fallbackCleanSplit = i
                if (!reCompressingOnlyOldSnapshot && !keepsExcessiveSingleLoop && keptTokens >= keepTarget) {
                    return i
                }
            }
        }
        if (
            fallbackCleanSplit in 1 until turns.size &&
                !(hasCompactedPrefix && fallbackCleanSplit <= 2) &&
                !(tokenCounts.subList(fallbackCleanSplit, turns.size).sum() > maxBoundaryKeepBudget &&
                    (turns.size - fallbackCleanSplit) >= 10)
        ) {
            return fallbackCleanSplit
        }

        // Inside long single-turn tool loops (no suitable USER boundary), split cleanly before a
        // MODEL turn whose predecessor is USER so FunctionCall/FunctionResponse pairs are never orphaned.
        keptTokens = 0
        var modelCandidateSplit = 0
        for (i in turns.indices.reversed()) {
            keptTokens += tokenCounts[i]
            val turn = turns[i]
            val isSafeModelStep =
                i >= 2 &&
                    turn.role == TurnRole.MODEL &&
                    turns[i - 1].role == TurnRole.USER &&
                    !turns[i - 1].isCompactedSummary
            if (isSafeModelStep) {
                modelCandidateSplit = i
                if (keptTokens >= keepTarget) {
                    return i
                }
            }
        }
        return when {
            modelCandidateSplit in 2 until turns.size -> modelCandidateSplit
            fallbackCleanSplit in 1 until turns.size && !(hasCompactedPrefix && fallbackCleanSplit <= 2) ->
                fallbackCleanSplit
            else -> 0
        }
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
        val preCollapseTokens = estimateTurnsTokens(turns)
        val collapsed = collapseOlderFunctionResponses(turns)
        val collapsedTokens = estimateTurnsTokens(collapsed)
        if (!force && !shouldCompress(collapsed, model.modelId, thresholdRatio)) {
            if (preCollapseTokens - collapsedTokens >= 8_000) {
                return CompressionResult(
                    status = CompressionStatus.COMPRESSED,
                    newHistory = collapsed,
                    originalTokenCount = preCollapseTokens,
                    newTokenCount = collapsedTokens,
                )
            }
            return CompressionResult(
                status = CompressionStatus.NOOP,
                newHistory = collapsed,
                originalTokenCount = collapsedTokens,
                newTokenCount = collapsedTokens,
            )
        }

        val splitIndex = findCompressSplitPoint(collapsed, preserveFraction = 0.30)
        if (splitIndex <= 0) {
            return CompressionResult(
                status = CompressionStatus.NOOP,
                newHistory = collapsed,
                originalTokenCount = preCollapseTokens,
                newTokenCount = collapsedTokens,
            )
        }

        val previousSnapshot = findPreviousSnapshot(collapsed)
        val isUpdate = previousSnapshot != null
        val toCompress = collapsed.subList(0, splitIndex)
        if (!force && splitIndex <= 2 && toCompress.firstOrNull()?.isCompactedSummary == true) {
            return CompressionResult(
                status = CompressionStatus.NOOP,
                newHistory = collapsed,
                originalTokenCount = preCollapseTokens,
                newTokenCount = collapsedTokens,
            )
        }
        // A new checkpoint replaces any previous compacted summary even if the split kept it in the tail.
        val toKeep = collapsed.subList(splitIndex, collapsed.size).filterNot { it.isCompactedSummary }
        archiveBeforeCompress?.invoke(toCompress)

        // Graduated overflow shrinking: clip outputs -> drop outputs -> user-only -> omitted-summary with progressively
        // tighter token budgets if the summarizer hits context/payload limits.
        val modelWindowBudget = (TokenLimits.tokenLimit(model.modelId) * 0.65).toInt().coerceIn(4_000, 96_000)
        val systemPrompt =
            if (isUpdate && !compressionSystemPrompt.contains("CHECKPOINT UPDATE MODE")) {
                "$compressionSystemPrompt\n\n$CHECKPOINT_UPDATE_PROMPT"
            } else {
                compressionSystemPrompt
            }

        val stages =
            listOf(
                1.00 to TranscriptShrinkLevel.FULL,
                0.85 to TranscriptShrinkLevel.OUTPUTS_CLIPPED,
                0.70 to TranscriptShrinkLevel.OUTPUTS_REMOVED,
                0.50 to TranscriptShrinkLevel.USER_ONLY,
                0.35 to TranscriptShrinkLevel.OMITTED,
            )

        return try {
            var reply: dev.algospider.agent.llm.models.MessageChunk? = null
            var messages: List<UIMessage> = emptyList()
            for ((idx, stage) in stages.withIndex()) {
                val (scale, level) = stage
                val stageBudget = (modelWindowBudget * scale).toInt().coerceAtLeast(1_500)
                val budgetedSource = truncateOldestToBudget(toCompress, maxTokens = stageBudget)
                val transcript = formatTurnsForSummarizer(budgetedSource, approvedPlanPath, previousSnapshot, level)
                val stageMessages =
                    listOf(
                        UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(systemPrompt))),
                        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(transcript))),
                    )
                try {
                    reply =
                        baseLlmClient.generateTextWithRetry(
                            providerSetting = providerSetting,
                            model = model,
                            messages = stageMessages,
                            temperature = null,
                            topP = null,
                            maxAttempts = 3,
                        )
                    messages = stageMessages
                    break
                } catch (t: Throwable) {
                    val kind = LlmErrorClassifier.classify(t).kind
                    val isOverflowOrPayload =
                        kind == LlmFailureKind.CONTEXT_OVERFLOW || kind == LlmFailureKind.PAYLOAD_TOO_LARGE_413
                    if (!isOverflowOrPayload || idx == stages.lastIndex) {
                        throw t
                    }
                }
            }
            val finalReply =
                reply
                    ?: return CompressionResult(
                        status = CompressionStatus.FAILED_EMPTY_SUMMARY,
                        newHistory = collapsed,
                        originalTokenCount = preCollapseTokens,
                        newTokenCount = collapsedTokens,
                        updateMode = isUpdate,
                    )
            var summaryRaw = extractReplyText(finalReply)
            var snapshotTag = extractSnapshotTag(summaryRaw)
            var nudged = false
            if (!isCompleteSnapshot(snapshotTag)) {
                nudged = true
                val retryMessages =
                    messages +
                        listOf(
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = listOf(UIMessagePart.Text(summaryRaw.ifBlank { "(empty response)" })),
                            ),
                            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(SNAPSHOT_NUDGE))),
                        )
                val retryReply =
                    baseLlmClient.generateTextWithRetry(
                        providerSetting = providerSetting,
                        model = model,
                        messages = retryMessages,
                        temperature = null,
                        topP = null,
                        maxAttempts = 3,
                    )
                val retryRaw = extractReplyText(retryReply)
                val retryTag = extractSnapshotTag(retryRaw)
                if (retryRaw.isNotBlank()) summaryRaw = retryRaw
                snapshotTag = retryTag ?: extractSnapshotTag(summaryRaw)
            }

            if (summaryRaw.isBlank()) {
                return CompressionResult(
                    status = CompressionStatus.FAILED_EMPTY_SUMMARY,
                    newHistory = collapsed,
                    originalTokenCount = preCollapseTokens,
                    newTokenCount = collapsedTokens,
                    updateMode = isUpdate,
                    nudged = nudged,
                )
            }

            val snapshotXml = snapshotTag ?: wrapSnapshot(escapeCheckpoint(summaryRaw))
            val safeSnapshotXml = sanitizeCheckpointWrapper(snapshotXml)
            val summaryTurn =
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(
                            HistoryPart.Text(
                                "[Compressed Earlier Conversation State Snapshot — use `read_earlier` if you need verbatim older turns]\n$safeSnapshotXml"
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

            if (!force && newTokens >= preCollapseTokens) {
                return CompressionResult(
                    status = CompressionStatus.FAILED_INFLATED_TOKEN_COUNT,
                    newHistory = collapsed,
                    originalTokenCount = preCollapseTokens,
                    newTokenCount = newTokens,
                )
            }

            CompressionResult(
                status = CompressionStatus.COMPRESSED,
                newHistory = compressedHistory,
                originalTokenCount = preCollapseTokens,
                newTokenCount = newTokens,
                snapshotXml = snapshotXml,
                updateMode = isUpdate,
                nudged = nudged,
            )
        } catch (_: Throwable) {
            CompressionResult(
                status = CompressionStatus.ERROR,
                newHistory = collapsed,
                originalTokenCount = preCollapseTokens,
                newTokenCount = collapsedTokens,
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

    /** Extracts the latest previous compaction snapshot so the next compaction can update it incrementally. */
    fun findPreviousSnapshot(turns: List<HistoryTurn>): String? =
        turns.asReversed().firstOrNull { it.isCompactedSummary }?.plainText()?.let { extractSnapshotTag(it) }

    private fun extractReplyText(reply: dev.algospider.agent.llm.models.MessageChunk): String =
        reply.choices
            .firstOrNull()
            ?.message
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text }
            .orEmpty()
            .trim()

    private enum class TranscriptShrinkLevel {
        FULL,
        OUTPUTS_CLIPPED,
        OUTPUTS_REMOVED,
        USER_ONLY,
        OMITTED,
    }

    private fun formatTurnsForSummarizer(
        turns: List<HistoryTurn>,
        approvedPlanPath: String?,
        previousSnapshot: String? = null,
        shrinkLevel: TranscriptShrinkLevel = TranscriptShrinkLevel.FULL,
    ): String = buildString {
        if (!approvedPlanPath.isNullOrBlank()) {
            append("Approved Plan File: ").append(approvedPlanPath).append("\n\n")
        }
        if (previousSnapshot != null) {
            append(
                "### PREVIOUS CHECKPOINT (update this; preserve still-valid facts unless newer history contradicts them)\n"
            )
            append(previousSnapshot).append("\n\n")
            append("### NEWER CONVERSATION\n")
        }
        if (shrinkLevel == TranscriptShrinkLevel.OMITTED) {
            val firstGoal =
                turns
                    .firstOrNull { it.role == TurnRole.USER && !it.isCompactedSummary }
                    ?.plainText()
                    ?.take(400)
                    .orEmpty()
            val lastUser =
                turns
                    .lastOrNull { it.role == TurnRole.USER && !it.isCompactedSummary }
                    ?.plainText()
                    ?.take(400)
                    .orEmpty()
            append("[").append(turns.size).append(" earlier turns omitted due to strict summarizer context budget]\n")
            if (firstGoal.isNotBlank()) append("Initial request: ").append(firstGoal).append('\n')
            if (lastUser.isNotBlank() && lastUser != firstGoal)
                append("Latest user input: ").append(lastUser).append('\n')
            append(
                "\nFirst think privately if needed, then produce the complete updated <state_snapshot>...</state_snapshot> XML."
            )
            return@buildString
        }
        var rendered = 0
        var omittedNonUser = 0
        turns.forEach { turn ->
            if (previousSnapshot != null && turn.isCompactedSummary) return@forEach
            if (shrinkLevel == TranscriptShrinkLevel.USER_ONLY && turn.role != TurnRole.USER) {
                omittedNonUser++
                return@forEach
            }
            rendered++
            append("[Turn ").append(rendered).append(" | ").append(turn.role.name).append("]\n")
            turn.parts.forEach { part ->
                when (part) {
                    is HistoryPart.Text ->
                        if (!part.thought) {
                            val clipped =
                                if (
                                    shrinkLevel == TranscriptShrinkLevel.OUTPUTS_CLIPPED ||
                                        shrinkLevel == TranscriptShrinkLevel.OUTPUTS_REMOVED
                                ) {
                                    part.text.take(2_000)
                                } else {
                                    part.text
                                }
                            append(escapeCheckpoint(clipped)).append('\n')
                        }
                    is HistoryPart.FunctionCall -> {
                        if (shrinkLevel == TranscriptShrinkLevel.OUTPUTS_REMOVED) {
                            append("-> ToolCall ").append(part.name).append("(...)\n")
                        } else {
                            val argsLimit = if (shrinkLevel == TranscriptShrinkLevel.OUTPUTS_CLIPPED) 180 else 400
                            append("-> ToolCall ")
                                .append(part.name)
                                .append('(')
                                .append(escapeCheckpoint(part.argsJson.take(argsLimit)))
                                .append(")\n")
                        }
                    }
                    is HistoryPart.FunctionResponse -> {
                        if (shrinkLevel == TranscriptShrinkLevel.OUTPUTS_REMOVED) {
                            append("<- ToolResult ").append(part.name).append(": [output omitted]\n")
                        } else {
                            val outLimit = if (shrinkLevel == TranscriptShrinkLevel.OUTPUTS_CLIPPED) 280 else 1200
                            append("<- ToolResult ")
                                .append(part.name)
                                .append(": ")
                                .append(escapeCheckpoint(part.responseText.take(outLimit)))
                                .append('\n')
                        }
                    }
                    is HistoryPart.InlineMedia ->
                        if (shrinkLevel == TranscriptShrinkLevel.FULL) {
                            append("[Media: ")
                                .append(part.mimeType)
                                .append(" ")
                                .append(part.displayName.orEmpty())
                                .append("]\n")
                        }
                    is HistoryPart.ThoughtSignature -> Unit
                }
            }
            append('\n')
        }
        if (omittedNonUser > 0) {
            append('[').append(omittedNonUser).append(" assistant/tool turns omitted under tight token budget]\n")
        }
        append(
            "\nFirst think privately if needed, then produce the complete updated <state_snapshot>...</state_snapshot> XML."
        )
    }

    private fun extractSnapshotTag(raw: String): String? = SNAPSHOT_REGEX.findAll(raw).lastOrNull()?.value

    private fun isCompleteSnapshot(tag: String?): Boolean {
        if (tag.isNullOrBlank()) return false
        val inner = tag.replace(SNAPSHOT_REGEX, "").replace(Regex("""<[^>]+>"""), "").trim()
        return inner.isNotEmpty() || Regex("""<[a-zA-Z_][\w-]*>\s*\S[\s\S]*?</[a-zA-Z_][\w-]*>""").containsMatchIn(tag)
    }

    private fun wrapSnapshot(raw: String): String =
        "<state_snapshot>\n<overall_goal>$raw</overall_goal>\n</state_snapshot>"

    private fun sanitizeCheckpointWrapper(snapshotXml: String): String {
        val openEnd = snapshotXml.indexOf('>')
        val closeStart = snapshotXml.lastIndexOf('<')
        if (openEnd <= 0 || closeStart <= openEnd) return escapeCheckpoint(snapshotXml)
        val openTag = snapshotXml.substring(0, openEnd + 1)
        val inner = snapshotXml.substring(openEnd + 1, closeStart)
        val closeTag = snapshotXml.substring(closeStart)
        val sanitizedInner =
            inner.replace(
                Regex(
                    """<\/(conversation-checkpoint|summary|recent-context|subagents|background-work)(?=[\s/>])([^>]*)>""",
                    RegexOption.IGNORE_CASE,
                ),
                "&lt;/$1$2&gt;",
            )
        return openTag + sanitizedInner + closeTag
    }

    companion object {
        private val CHECKPOINT_CLOSE_TAG_REGEX =
            Regex(
                """<\/(state_snapshot|conversation-checkpoint|summary|recent-context|subagents|background-work)(?=[\s/>])([^>]*)>""",
                RegexOption.IGNORE_CASE,
            )

        /** Escapes closing checkpoint/wrapper tags in stored text against injection. */
        fun escapeCheckpoint(text: String): String =
            if (!text.contains("</")) text else CHECKPOINT_CLOSE_TAG_REGEX.replace(text, "&lt;/$1$2&gt;")

        private val SNAPSHOT_REGEX = Regex("""<state_snapshot>[\s\S]*?</state_snapshot>""", RegexOption.IGNORE_CASE)

        private const val SNAPSHOT_NUDGE =
            "The previous response did not fill in the required <state_snapshot> template. Do not call tools. Return the summary as text using the exact <state_snapshot> tags and all required child sections."

        private const val CHECKPOINT_UPDATE_PROMPT =
            """### CHECKPOINT UPDATE MODE
Update the existing `<state_snapshot>` checkpoint from the previous summary into one consolidated snapshot.
Newer history always takes precedence over the existing checkpoint. Preserve previous information unless newer history clearly contradicts, supersedes, resolves, or makes it stale. If something is no longer relevant to continuing the work, you may remove it.
Incorporate newer requirements, decisions, progress, and context. Reconcile task_state and Next Move: move completed work out of Active, remove resolved blockers and answered questions, and preserve unresolved or pending work.
Return only the updated `<state_snapshot>` XML. Do not reproduce the old snapshot tags from the previous checkpoint separately."""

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
