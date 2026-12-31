package dev.algospider.agent.kernel.context

import dev.algospider.agent.llm.core.TokenEstimator
import dev.algospider.agent.llm.core.TokenLimits
import java.io.File

/**
 * Protects recent turns verbatim, skips retrieval tools (`read_file`, `glob`, `grep_search`, `list_directory`,
 * `read_many_files`, `read_earlier`), and offloads oversized older tool outputs to disk with a head+tail preview &
 * exact file path so context stays lean without loss.
 */
class ToolOutputMaskingService(
    private val maskOutputDir: File,
    private val minCharThresholdToMask: Int = 18_000,
    private val protectRecentUserTurns: Int = 2,
    private val headPreviewLines: Int = 24,
    private val tailPreviewLines: Int = 18,
) {
    private val exemptTools =
        setOf(
            "read_file",
            "read_many_files",
            "glob",
            "grep_search",
            "list_directory",
            "read_earlier",
            "write_todos",
            "update_topic",
        )

    data class MaskResult(val turns: List<HistoryTurn>, val maskedCount: Int, val bytesSaved: Long)

    fun maskIfNeeded(turns: List<HistoryTurn>, modelId: String): MaskResult {
        val totalEstimatedTokens =
            turns.sumOf { turn ->
                turn.parts.sumOf { part ->
                    when (part) {
                        is HistoryPart.Text -> TokenEstimator.estimateTextTokens(part.text)
                        is HistoryPart.FunctionCall -> TokenEstimator.estimateTextTokens(part.argsJson) + 24
                        is HistoryPart.FunctionResponse -> TokenEstimator.estimateTextTokens(part.responseText) + 16
                        is HistoryPart.InlineMedia -> 512
                        is HistoryPart.ThoughtSignature -> 0
                    }
                }
            }
        val modelLimit = TokenLimits.tokenLimit(modelId)
        val softBudget = (modelLimit * 0.45).toInt()
        val largeArgTools = setOf("write_file", "write_to_file", "replace", "edit_file", "apply_patch")
        if (
            totalEstimatedTokens < softBudget &&
                turns.none { t ->
                    t.parts.any {
                        (it is HistoryPart.FunctionResponse &&
                            it.maskedOutputPath == null &&
                            it.responseText.length > minCharThresholdToMask * 2) ||
                            (it is HistoryPart.FunctionCall &&
                                it.name in largeArgTools &&
                                it.argsJson.length > minCharThresholdToMask)
                    }
                }
        ) {
            return MaskResult(turns, 0, 0L)
        }

        // Find index protecting the last N user turns (capped at 8 turns in single-turn autonomous loops).
        val boundaryIndices = turns.indices.filter { turns[it].role == TurnRole.USER && turns[it].isUserTurnBoundary }
        val boundaryProtectedIndex =
            if (boundaryIndices.size > protectRecentUserTurns) {
                boundaryIndices[boundaryIndices.size - protectRecentUserTurns]
            } else {
                (turns.size - 4).coerceAtLeast(0)
            }
        val protectFromIndex = maxOf(boundaryProtectedIndex, (turns.size - 8).coerceAtLeast(0))

        var maskedCount = 0
        var bytesSaved = 0L
        val updated =
            turns.mapIndexed { idx, turn ->
                if (idx >= protectFromIndex) return@mapIndexed turn
                var turnChanged = false
                val newParts =
                    turn.parts.map { part ->
                        when {
                            part is HistoryPart.FunctionResponse &&
                                part.maskedOutputPath == null &&
                                !part.collapsedNotice &&
                                part.name !in exemptTools &&
                                part.responseText.length >= minCharThresholdToMask -> {
                                val savedFile = persistToolOutput(part.id, part.name, part.responseText)
                                val preview = buildPreview(part.responseText, savedFile)
                                maskedCount++
                                bytesSaved += (part.responseText.length - preview.length).coerceAtLeast(0)
                                turnChanged = true
                                part.copy(responseText = preview, maskedOutputPath = savedFile.absolutePath)
                            }
                            part is HistoryPart.FunctionCall &&
                                part.name in largeArgTools &&
                                part.argsJson.length >= minCharThresholdToMask -> {
                                val savedFile = persistToolOutput(part.id, "${part.name}_args", part.argsJson)
                                val pathMatch =
                                    Regex(""""(?:file_path|path|filePath|target_file)"\s*:\s*"([^"]{1,300})"""")
                                        .find(part.argsJson)
                                val fp = (pathMatch?.groupValues?.getOrNull(1) ?: "unknown").replace("\"", "\\\"")
                                val stub =
                                    """{"file_path":"$fp","offloaded_args_path":"${savedFile.absolutePath.replace("\"", "\\\"")}","omitted_chars":${part.argsJson.length}}"""
                                maskedCount++
                                bytesSaved += (part.argsJson.length - stub.length).coerceAtLeast(0)
                                turnChanged = true
                                part.copy(argsJson = stub)
                            }
                            else -> part
                        }
                    }
                if (turnChanged) turn.copy(parts = newParts) else turn
            }
        return MaskResult(updated, maskedCount, bytesSaved)
    }

    private fun persistToolOutput(callId: String, toolName: String, content: String): File {
        maskOutputDir.mkdirs()
        val safeId = callId.replace(Regex("""[^A-Za-z0-9._-]"""), "_").take(48)
        val outFile = File(maskOutputDir, "${toolName}_$safeId.txt")
        outFile.writeText(content)
        return outFile
    }

    private fun buildPreview(content: String, file: File): String {
        val lines = content.lines()
        val head = lines.take(headPreviewLines).joinToString("\n")
        val tail =
            if (lines.size > headPreviewLines + tailPreviewLines) lines.takeLast(tailPreviewLines).joinToString("\n")
            else ""
        return buildString {
            append("[Output offloaded to disk for context efficiency (${lines.size} lines, ${content.length} chars)]\n")
            append("Full output path: ").append(file.absolutePath).append('\n')
            append("Use `read_file` with start_line/end_line if you need excluded middle sections.\n\n")
            append("--- Head ---\n").append(head)
            if (tail.isNotEmpty()) {
                append("\n\n--- ... omitted ${lines.size - headPreviewLines - tailPreviewLines} lines ... ---\n\n")
                append("--- Tail ---\n").append(tail)
            }
        }
    }
}
