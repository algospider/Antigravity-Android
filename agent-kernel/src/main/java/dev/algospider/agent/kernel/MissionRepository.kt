package dev.algospider.agent.kernel

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

class MissionRepository(contextDir: File) {
    val rootDir: File = contextDir
    private val storeDir = File(contextDir, "missions").apply { mkdirs() }
    private val stateLock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val _missions = MutableStateFlow<List<MissionRecord>>(loadAllFromDisk())
    val missions: StateFlow<List<MissionRecord>> = _missions.asStateFlow()

    fun getOrCreateDefaultForWorkspace(workspaceId: String, mode: AgentMode): MissionRecord =
        synchronized(stateLock) {
            val existing = _missions.value.firstOrNull { it.workspaceId == workspaceId }
            if (existing != null) return existing
            return createMission(workspaceId = workspaceId, mode = mode)
        }

    fun createMission(
        workspaceId: String,
        title: String = "New Mission",
        mode: AgentMode = AgentMode.PLANNING,
        contextWindowLimit: Int = 200_000,
    ): MissionRecord {
        val record =
            MissionRecord(
                id = java.util.UUID.randomUUID().toString(),
                workspaceId = workspaceId,
                title = title,
                mode = mode,
                contextWindowLimit = contextWindowLimit.coerceAtLeast(1),
            )
        upsert(record, persist = true)
        return record
    }

    fun getMission(missionId: String): MissionRecord? = _missions.value.firstOrNull { it.id == missionId }

    fun upsert(record: MissionRecord, persist: Boolean = true) {
        synchronized(stateLock) {
            val updated = record.copy(updatedAt = System.currentTimeMillis())
            val current = _missions.value.filterNot { it.id == record.id }
            _missions.value = (listOf(updated) + current).sortedByDescending { it.updatedAt }
            if (persist) saveToDisk(updated)
        }
    }

    /** Atomically transforms [missionId] under [stateLock] so concurrent callbacks never clobber updates. */
    fun update(
        missionId: String,
        persist: Boolean = true,
        transform: (MissionRecord) -> MissionRecord,
    ): MissionRecord? =
        synchronized(stateLock) {
            val cur = _missions.value.firstOrNull { it.id == missionId } ?: return null
            val next = transform(cur).copy(updatedAt = System.currentTimeMillis())
            val current = _missions.value.filterNot { it.id == missionId }
            _missions.value = (listOf(next) + current).sortedByDescending { it.updatedAt }
            if (persist) saveToDisk(next)
            next
        }

    fun deleteMission(missionId: String) {
        synchronized(stateLock) {
            _missions.value = _missions.value.filterNot { it.id == missionId }
            File(storeDir, "$missionId.json").delete()
        }
    }

    fun clearAllRunningFlags() {
        synchronized(stateLock) {
            val cleaned =
                _missions.value.map { m ->
                    if (m.isRunning) m.copy(isRunning = false, statusLabel = "Interrupted") else m
                }
            _missions.value = cleaned
        }
    }

    private fun saveToDisk(record: MissionRecord) {
        val target = File(storeDir, "${record.id}.json")
        val tmp = File(storeDir, "${record.id}.json.tmp")
        runCatching {
            val encoded = json.encodeToString(record.copy(isRunning = false))
            tmp.writeText(encoded)
            if (!tmp.renameTo(target)) {
                target.writeText(encoded)
                tmp.delete()
            }
        }
    }

    private fun loadAllFromDisk(): List<MissionRecord> {
        val files = storeDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files
            .mapNotNull { file ->
                runCatching { sanitizeLoadedMission(json.decodeFromString<MissionRecord>(file.readText())) }.getOrNull()
            }
            .sortedByDescending { it.updatedAt }
    }

    private fun sanitizeLoadedMission(record: MissionRecord): MissionRecord {
        var hadInterruptedStream = false
        val cleanedTimeline =
            record.timeline.map { entry ->
                when {
                    entry is TimelineEntry.ReasoningEntry && entry.isStreaming -> {
                        hadInterruptedStream = true
                        entry.copy(isStreaming = false)
                    }
                    entry is TimelineEntry.NarrativeEntry && entry.isStreaming -> {
                        hadInterruptedStream = true
                        entry.copy(isStreaming = false)
                    }
                    entry is TimelineEntry.ToolStepEntry && entry.status == ToolStepStatus.RUNNING -> {
                        hadInterruptedStream = true
                        entry.copy(status = ToolStepStatus.ERROR, summary = "${entry.summary} (interrupted)")
                    }
                    else -> entry
                }
            }
        val activeStatus =
            if (
                record.isRunning ||
                    hadInterruptedStream ||
                    record.statusLabel == "Thinking..." ||
                    record.statusLabel == "Responding..."
            ) {
                "Interrupted"
            } else {
                record.statusLabel
            }
        return record.copy(isRunning = false, statusLabel = activeStatus, timeline = cleanedTimeline)
    }
}
