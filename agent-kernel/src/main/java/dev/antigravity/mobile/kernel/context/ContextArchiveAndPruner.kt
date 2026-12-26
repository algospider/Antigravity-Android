package dev.antigravity.mobile.kernel.context

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Port of Andee's `ContextArchive` + `ContextPruner` + `HistoryTrim`: Archives verbatim turns onto disk before
 * compression or eviction so the agent can inspect exact earlier commands, diffs, or decisions via `read_earlier`,
 * without losing unclosed active turns.
 */
class ContextArchive(private val archiveFile: File) {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class ArchivedEntry(
        val index: Int,
        val timestampMs: Long,
        val role: TurnRole,
        val topicTitle: String? = null,
        val summaryLine: String,
        val fullText: String,
    )

    @Synchronized
    fun appendTurns(turns: List<HistoryTurn>) {
        if (turns.isEmpty()) return
        archiveFile.parentFile?.mkdirs()
        val existingCount = readAll().size
        val lines =
            turns.mapIndexed { offset, turn ->
                val full = formatTurnVerbatim(turn)
                val first = full.lineSequence().firstOrNull { it.isNotBlank() }?.take(140) ?: "(empty)"
                val entry =
                    ArchivedEntry(
                        index = existingCount + offset,
                        timestampMs = turn.timestampMs,
                        role = turn.role,
                        topicTitle = turn.topicTitle,
                        summaryLine = first,
                        fullText = full,
                    )
                json.encodeToString(entry)
            }
        archiveFile.appendText(lines.joinToString("\n", postfix = "\n"))
    }

    @Synchronized
    fun readAll(): List<ArchivedEntry> {
        if (!archiveFile.exists() || !archiveFile.isFile) return emptyList()
        return archiveFile.readLines().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) null else runCatching { json.decodeFromString<ArchivedEntry>(trimmed) }.getOrNull()
        }
    }

    fun readEarlier(query: String? = null, fromIndex: Int? = null, limit: Int = 6): String {
        val entries = readAll()
        if (entries.isEmpty()) {
            return "No archived earlier turns exist yet for this mission."
        }
        val safeLimit = limit.coerceIn(1, 20)
        val matched =
            if (!query.isNullOrBlank()) {
                val q = query.trim().lowercase()
                entries
                    .filter { it.fullText.lowercase().contains(q) || (it.topicTitle?.lowercase()?.contains(q) == true) }
                    .takeLast(safeLimit)
            } else if (fromIndex != null) {
                entries.filter { it.index >= fromIndex }.take(safeLimit)
            } else {
                entries.takeLast(safeLimit)
            }
        if (matched.isEmpty()) {
            return "No archived turns matched query='$query' (total archived turns: ${entries.size})."
        }
        return buildString {
                append("Archived turns (").append(matched.size).append(" of ").append(entries.size).append("):\n\n")
                for (e in matched) {
                    append("=== #").append(e.index).append(" [").append(e.role.name).append(']')
                    if (!e.topicTitle.isNullOrBlank()) append(" (Topic: ").append(e.topicTitle).append(')')
                    append(" ===\n")
                    append(e.fullText.take(4000)).append("\n\n")
                }
            }
            .trim()
    }

    private fun formatTurnVerbatim(turn: HistoryTurn): String =
        buildString {
                turn.parts.forEach { p ->
                    when (p) {
                        is HistoryPart.Text -> if (!p.thought) append(p.text).append('\n')
                        is HistoryPart.FunctionCall ->
                            append("[Call ").append(p.name).append("] ").append(p.argsJson).append('\n')
                        is HistoryPart.FunctionResponse ->
                            append("[Result ").append(p.name).append("] ").append(p.responseText).append('\n')
                        is HistoryPart.InlineMedia ->
                            append("[Media ")
                                .append(p.mimeType)
                                .append(" ")
                                .append(p.displayName.orEmpty())
                                .append("]\n")
                        is HistoryPart.ThoughtSignature -> Unit
                    }
                }
            }
            .trim()
}

/**
 * Port of Andee `HistoryTrim`: hard backstop trimming oldest whole user-bounded turns while NEVER amputating the newest
 * active turn (even if it grew across dozens of tool calls).
 */
object HistoryTrim {
    fun dropIndexes(turns: List<HistoryTurn>, maxTurns: Int, keepFromIndex: Int = Int.MAX_VALUE): List<HistoryTurn> {
        if (turns.size <= maxTurns) return turns
        val lastBoundary =
            turns.indexOfLast { it.role == TurnRole.USER && it.isUserTurnBoundary }.takeIf { it > 0 } ?: return turns
        val newestProtected = minOf(lastBoundary, keepFromIndex)
        var currentSize = turns.size
        var i = 0
        while (currentSize > maxTurns && i < newestProtected) {
            i++
            currentSize--
            while (i < newestProtected && !(turns[i].role == TurnRole.USER && turns[i].isUserTurnBoundary)) {
                i++
                currentSize--
            }
        }
        return if (i > 0 && i < turns.size) turns.subList(i, turns.size) else turns
    }
}
