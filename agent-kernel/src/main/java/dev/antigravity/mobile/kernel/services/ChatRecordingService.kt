package dev.antigravity.mobile.kernel.services

import dev.antigravity.mobile.kernel.context.HistoryHardening
import dev.antigravity.mobile.kernel.context.HistoryTurn
import dev.antigravity.mobile.llm.core.TokenUsage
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
}

/**
 * Port of gemini-cli `ChatRecordingService`: appends every complete turn & tool call/response incrementally to JSONL so
 * restart recovery restores exact tool history (fixing the old kernel's `rebuildLlmHistory` tool amnesia), plus repairs
 * dangling interrupted tool calls seamlessly via [HistoryHardening.repairInterruptedHistory].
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
    fun recordMetadata(metadata: RecordedSessionMetadata) {
        appendRecord(SessionLogRecord.MetadataPatch(metadata))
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
}
