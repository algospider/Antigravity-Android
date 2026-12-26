package dev.algospider.agent.kernel.context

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
        val lastBoundary = turns.indexOfLast { it.role == TurnRole.USER && it.isUserTurnBoundary }
        if (lastBoundary > 0) {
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
            if (i > 0 && i < turns.size) return turns.subList(i, turns.size)
        }
        // Single-turn autonomous session: preserve initial USER prompt (turns[0]) and drop oldest MODEL+USER pairs.
        if (turns.firstOrNull()?.role == TurnRole.USER && turns.size >= 4) {
            var dropFrom = 1
            var remaining = turns.size
            val limit = minOf(turns.size - 1, keepFromIndex)
            while (remaining > maxTurns && dropFrom + 2 < limit) {
                dropFrom++
                remaining--
                while (dropFrom < limit && turns[dropFrom].role != TurnRole.MODEL) {
                    dropFrom++
                    remaining--
                }
            }
            if (dropFrom > 1 && dropFrom < turns.size && turns[dropFrom].role == TurnRole.MODEL) {
                return listOf(turns.first()) + turns.subList(dropFrom, turns.size)
            }
        }
        return turns
    }

    /**
     * Emergency shrinkage when turns are too few to drop (e.g., 1 giant tool output or huge prompt on small ctx
     * window).
     */
    fun shrinkOversizedParts(turns: List<HistoryTurn>, maxChars: Int = 6_000): List<HistoryTurn>? {
        var modified = false
        val shrunk =
            turns.map { turn ->
                val newParts =
                    turn.parts.map { part ->
                        when (part) {
                            is HistoryPart.FunctionResponse ->
                                if (part.responseText.length > maxChars) {
                                    modified = true
                                    part.copy(responseText = truncateMiddle(part.responseText, maxChars))
                                } else part

                            is HistoryPart.Text ->
                                if (part.text.length > maxChars * 2) {
                                    modified = true
                                    part.copy(text = truncateMiddle(part.text, maxChars * 2))
                                } else part

                            else -> part
                        }
                    }
                turn.copy(parts = newParts)
            }
        return if (modified) shrunk else null
    }

    private fun truncateMiddle(raw: String, maxChars: Int): String {
        val head = raw.take(maxChars / 2)
        val tail = raw.takeLast((maxChars / 3).coerceAtMost(2_000).coerceAtLeast(100))
        val omitted = (raw.length - head.length - tail.length).coerceAtLeast(0)
        return "$head\n...[truncated $omitted chars due to model context limit]...\n$tail"
    }
}
