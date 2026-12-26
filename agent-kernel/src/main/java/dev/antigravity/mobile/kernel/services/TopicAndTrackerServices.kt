package dev.antigravity.mobile.kernel.services

import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class TopicTransition(
    val title: String,
    val summary: String,
    val strategicIntent: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

/** Port of gemini-cli `TopicState`: tracks active chapter narration and strategic intent. */
class TopicState(initialTitle: String = "", initialIntent: String = "") {
    @Volatile
    var currentTitle: String = initialTitle
        private set

    @Volatile
    var strategicIntent: String = initialIntent
        private set

    private val transitions = mutableListOf<TopicTransition>()

    @Synchronized
    fun update(title: String?, summary: String?, intent: String): Pair<Boolean, TopicTransition> {
        val trimmedTitle = title?.trim().orEmpty()
        val isNewTopic = trimmedTitle.isNotEmpty() && trimmedTitle != currentTitle
        if (trimmedTitle.isNotEmpty()) {
            currentTitle = trimmedTitle
        }
        strategicIntent = intent.trim()
        val entry =
            TopicTransition(
                title = currentTitle.ifBlank { "Active Session" },
                summary = summary?.trim().orEmpty(),
                strategicIntent = strategicIntent,
            )
        if (isNewTopic || transitions.isEmpty()) {
            transitions.add(entry)
        }
        return isNewTopic to entry
    }

    @Synchronized fun getTransitions(): List<TopicTransition> = transitions.toList()

    fun systemPromptSuffix(): String {
        val title = currentTitle
        val intent = strategicIntent
        if (title.isBlank() && intent.isBlank()) return ""
        return buildString {
            append("\n[Active Topic: ").append(title.ifBlank { "General" }).append(']')
            if (intent.isNotBlank()) {
                append("\n[Current Strategic Intent: ").append(intent).append(']')
            }
        }
    }
}

@Serializable
enum class TrackerStatus {
    PENDING,
    IN_PROGRESS,
    BLOCKED,
    COMPLETED,
    CANCELLED,
}

@Serializable
enum class TrackerType {
    TASK,
    EPIC,
    BUG,
}

@Serializable
data class TrackerTask(
    val id: String = UUID.randomUUID().toString().replace("-", "").take(6),
    val title: String,
    val description: String = "",
    val type: TrackerType = TrackerType.TASK,
    val status: TrackerStatus = TrackerStatus.PENDING,
    val parentId: String? = null,
    val dependencies: List<String> = emptyList(),
    val references: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Port of gemini-cli `TrackerService`: persistent dependency-aware task & epic tracker with cycle detection cleanly
 * complementing `write_todos`.
 */
class TrackerService(private val trackerDir: File) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    @Synchronized
    fun createTask(
        title: String,
        description: String = "",
        type: TrackerType = TrackerType.TASK,
        parentId: String? = null,
        dependencies: List<String> = emptyList(),
        references: List<String> = emptyList(),
    ): TrackerTask {
        trackerDir.mkdirs()
        if (parentId != null) {
            require(getTask(parentId) != null) { "Parent task '$parentId' does not exist." }
        }
        val task =
            TrackerTask(
                title = title.trim(),
                description = description.trim(),
                type = type,
                parentId = parentId,
                dependencies = dependencies.distinct(),
                references = references.distinct(),
            )
        validateNoCircularDeps(task.id, task.dependencies)
        saveTask(task)
        return task
    }

    @Synchronized
    fun updateTask(
        taskId: String,
        status: TrackerStatus? = null,
        title: String? = null,
        description: String? = null,
        dependencies: List<String>? = null,
        references: List<String>? = null,
    ): TrackerTask {
        val current = getTask(taskId) ?: throw IllegalArgumentException("Tracker task '$taskId' not found.")
        val nextDeps = dependencies?.distinct() ?: current.dependencies
        validateNoCircularDeps(taskId, nextDeps)
        val updated =
            current.copy(
                title = title?.trim() ?: current.title,
                description = description?.trim() ?: current.description,
                status = status ?: current.status,
                dependencies = nextDeps,
                references = references?.distinct() ?: current.references,
                updatedAtMs = System.currentTimeMillis(),
            )
        saveTask(updated)
        return updated
    }

    fun getTask(taskId: String): TrackerTask? {
        val f = File(trackerDir, "$taskId.json")
        if (!f.exists() || !f.isFile) return null
        return runCatching { json.decodeFromString<TrackerTask>(f.readText()) }.getOrNull()
    }

    fun listTasks(statusFilter: TrackerStatus? = null, parentId: String? = null): List<TrackerTask> {
        if (!trackerDir.exists()) return emptyList()
        return trackerDir
            .listFiles()
            ?.filter { it.isFile && it.extension == "json" }
            ?.mapNotNull { runCatching { json.decodeFromString<TrackerTask>(it.readText()) }.getOrNull() }
            ?.filter { statusFilter == null || it.status == statusFilter }
            ?.filter { parentId == null || it.parentId == parentId }
            ?.sortedBy { it.createdAtMs }
            .orEmpty()
    }

    private fun saveTask(task: TrackerTask) {
        trackerDir.mkdirs()
        File(trackerDir, "${task.id}.json").writeText(json.encodeToString(task))
    }

    private fun validateNoCircularDeps(taskId: String, directDeps: List<String>) {
        if (taskId in directDeps) throw IllegalArgumentException("Task cannot depend on itself: $taskId")
        val visited = mutableSetOf<String>()
        val stack = ArrayDeque(directDeps)
        while (stack.isNotEmpty()) {
            val dep = stack.removeLast()
            if (dep == taskId) throw IllegalArgumentException("Circular dependency detected involving task '$taskId'")
            if (visited.add(dep)) {
                getTask(dep)?.dependencies?.forEach { stack.addLast(it) }
            }
        }
    }
}
