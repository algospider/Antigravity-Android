package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.llm.core.TokenUsage
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class RecordedSessionMetadata(
    val missionId: String,
    val modelId: String = "",
    val topicTitle: String = "",
    val approvedPlanPath: String? = null,
    val totalUsage: TokenUsage = TokenUsage(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

@Serializable
sealed interface SessionLogRecord {
    @Serializable data class TurnEntry(val turn: HistoryTurn) : SessionLogRecord

    @Serializable data class MetadataPatch(val metadata: RecordedSessionMetadata) : SessionLogRecord

    @Serializable
    data class CompactionReset(
        val compressedHistory: List<HistoryTurn>,
        val timestampMs: Long = System.currentTimeMillis(),
    ) : SessionLogRecord

    @Serializable
    data class RewindTruncate(val keepUserTurns: Int, val timestampMs: Long = System.currentTimeMillis()) :
        SessionLogRecord
}

/**
 * Append-only session transcript recorder with `$rewindTo` delta support: writes every complete turn, compaction
 * snapshot, and rewind event to JSONL so crash/restart recovery restores exact tool history while supporting
 * deterministic conversation time-travel and mission forking.
 */
class ChatRecordingService(private val sessionFile: File) {
    private val json = Json {
        ignoreUnknownKeys = true
        classDiscriminator = "kind"
    }

    @Synchronized
    fun recordTurn(turn: HistoryTurn) {
        appendRecord(SessionLogRecord.TurnEntry(turn))
    }

    @Synchronized
    fun recordCompaction(newHistory: List<HistoryTurn>) {
        appendRecord(SessionLogRecord.CompactionReset(newHistory))
    }

    @Synchronized
    fun recordRewind(keepUserTurns: Int) {
        appendRecord(SessionLogRecord.RewindTruncate(keepUserTurns = keepUserTurns.coerceAtLeast(0)))
    }

    @Synchronized
    fun recordMetadata(metadata: RecordedSessionMetadata) {
        appendRecord(SessionLogRecord.MetadataPatch(metadata))
    }

    @Synchronized
    fun copyPrefixTo(keepUserTurns: Int, targetSessionFile: File) {
        val (turns, meta) = loadRecoveredSession()
        val sliced = sliceUserTurns(turns, keepUserTurns)
        val dest = ChatRecordingService(targetSessionFile)
        targetSessionFile.parentFile?.mkdirs()
        targetSessionFile.writeText("")
        sliced.forEach { dest.recordTurn(it) }
        if (meta != null) dest.recordMetadata(meta)
    }

    @Synchronized
    fun loadRecoveredSession(): Pair<List<HistoryTurn>, RecordedSessionMetadata?> {
        if (!sessionFile.exists() || !sessionFile.isFile) return emptyList<HistoryTurn>() to null
        val turns = mutableListOf<HistoryTurn>()
        var latestMeta: RecordedSessionMetadata? = null
        sessionFile.readLines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val parsed = runCatching { json.decodeFromString<SessionLogRecord>(trimmed) }.getOrNull() ?: return@forEach
            when (parsed) {
                is SessionLogRecord.TurnEntry -> turns.add(parsed.turn)
                is SessionLogRecord.CompactionReset -> {
                    turns.clear()
                    turns.addAll(parsed.compressedHistory)
                }
                is SessionLogRecord.RewindTruncate -> {
                    val sliced = sliceUserTurns(turns, parsed.keepUserTurns)
                    turns.clear()
                    turns.addAll(sliced)
                }
                is SessionLogRecord.MetadataPatch -> latestMeta = parsed.metadata
            }
        }
        val repaired = HistoryHardening.repairInterruptedHistory(turns)
        return HistoryHardening.hardenHistory(repaired) to latestMeta
    }

    private fun appendRecord(record: SessionLogRecord) {
        runCatching {
            sessionFile.parentFile?.mkdirs()
            sessionFile.appendText(json.encodeToString<SessionLogRecord>(record) + "\n")
        }
    }

    companion object {
        fun sliceUserTurns(turns: List<HistoryTurn>, keepUserTurns: Int): List<HistoryTurn> {
            if (keepUserTurns <= 0) return emptyList()
            var seen = 0
            val out = mutableListOf<HistoryTurn>()
            for (t in turns) {
                if (t.isUserTurnBoundary) {
                    if (seen >= keepUserTurns) break
                    seen++
                }
                out.add(t)
            }
            return out
        }
    }
}
