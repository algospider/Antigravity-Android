package dev.algospider.agent.kernel.agents

import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.InjectionSource
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Launches subagents asynchronously, returns immediately with a task/session id, injects a
 * `<background-result kind="subagent">` completion notice into the parent conversation, and supports status checks and
 * cancellation without polling loops.
 */
class BackgroundSubagentService(
    private val injectionService: InjectionService,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    enum class TaskStatus {
        RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED,
    }

    data class BackgroundTask(
        val id: String,
        val sessionId: String,
        val agentName: String,
        val description: String,
        val prompt: String,
        val isolation: String? = null,
        val status: TaskStatus = TaskStatus.RUNNING,
        val createdAtMs: Long = System.currentTimeMillis(),
        val completedAtMs: Long? = null,
        val reportText: String = "",
        val errorText: String = "",
        val turnsExecuted: Int = 0,
        val terminateMode: String = "",
    ) {
        val elapsedMs: Long
            get() = (completedAtMs ?: System.currentTimeMillis()) - createdAtMs
    }

    private val tasks = ConcurrentHashMap<String, BackgroundTask>()
    private val order = CopyOnWriteArrayList<String>()
    private val jobs = ConcurrentHashMap<String, Job>()

    fun launch(
        definition: LocalAgentDefinition,
        prompt: String,
        description: String,
        parentContext: ToolExecutionContext,
        executor: LocalAgentExecutor,
        isolationOverride: String? = null,
    ): BackgroundTask {
        val id = "bg_${UUID.randomUUID().toString().take(8)}"
        val initial =
            BackgroundTask(
                id = id,
                sessionId = id,
                agentName = definition.name,
                description = description.ifBlank { prompt.take(60) },
                prompt = prompt,
                isolation = isolationOverride,
            )
        tasks[id] = initial
        order.add(id)
        val job =
            scope.launch {
                try {
                    val outcome = executor.run(definition, prompt, parentContext, isolationOverride = isolationOverride)
                    val failed = outcome.terminateMode == LocalAgentExecutor.TerminateMode.ERROR
                    val finished =
                        initial.copy(
                            status = if (failed) TaskStatus.FAILED else TaskStatus.COMPLETED,
                            completedAtMs = System.currentTimeMillis(),
                            reportText = outcome.reportText,
                            errorText = if (failed) outcome.reportText else "",
                            turnsExecuted = outcome.turnsExecuted,
                            terminateMode = outcome.terminateMode.name,
                        )
                    tasks[id] = finished
                    injectionService.addInjection(
                        formatCompletionNotice(finished),
                        InjectionSource.BACKGROUND_COMPLETION,
                    )
                } catch (ce: CancellationException) {
                    tasks[id] =
                        initial.copy(
                            status = TaskStatus.CANCELLED,
                            completedAtMs = System.currentTimeMillis(),
                            errorText = "Cancelled",
                        )
                    throw ce
                } catch (t: Throwable) {
                    val failed =
                        initial.copy(
                            status = TaskStatus.FAILED,
                            completedAtMs = System.currentTimeMillis(),
                            errorText = t.message ?: t::class.simpleName ?: "Unknown error",
                        )
                    tasks[id] = failed
                    injectionService.addInjection(formatCompletionNotice(failed), InjectionSource.BACKGROUND_COMPLETION)
                } finally {
                    jobs.remove(id)
                }
            }
        jobs[id] = job
        return initial
    }

    fun get(id: String): BackgroundTask? = tasks[id]

    fun list(): List<BackgroundTask> = order.mapNotNull { tasks[it] }

    fun cancel(id: String): BackgroundTask? {
        val existing = tasks[id] ?: return null
        if (existing.status != TaskStatus.RUNNING) return existing
        jobs[id]?.cancel()
        val cancelled =
            existing.copy(
                status = TaskStatus.CANCELLED,
                completedAtMs = System.currentTimeMillis(),
                errorText = "Cancelled by parent",
            )
        tasks[id] = cancelled
        return cancelled
    }

    fun cancelAll() {
        jobs.keys.toList().forEach { id -> jobs[id]?.cancel() }
        jobs.clear()
    }

    suspend fun await(id: String, timeoutMs: Long = 30_000L): BackgroundTask? {
        val job = jobs[id]
        if (job != null) {
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
        return tasks[id]
    }

    fun formatStatus(task: BackgroundTask): String = buildString {
        append("Task ").append(task.id).append(" (").append(task.agentName).append(") — ").append(task.status)
        append(" | turns=").append(task.turnsExecuted)
        append(" | elapsed=").append(task.elapsedMs).append("ms")
        if (task.description.isNotBlank()) append(" | ").append(task.description)
        when (task.status) {
            TaskStatus.RUNNING ->
                append(
                    "\nStill running. Do not sleep or poll in a loop; continue other work and a completion notice will arrive."
                )
            TaskStatus.COMPLETED -> {
                append("\nTerminate mode: ").append(task.terminateMode)
                if (task.reportText.isNotBlank()) append("\n\n").append(task.reportText)
            }
            TaskStatus.FAILED -> {
                append("\nTerminate mode: ").append(task.terminateMode)
                if (task.errorText.isNotBlank()) append("\n\n").append(task.errorText)
                else if (task.reportText.isNotBlank()) append("\n\n").append(task.reportText)
            }
            TaskStatus.CANCELLED -> append("\n").append(task.errorText.ifBlank { "Cancelled" })
        }
    }

    fun formatCompletionNotice(task: BackgroundTask): String = buildString {
        appendLine("<background-result kind=\"subagent\">")
        appendLine(
            "Background subagent task ${task.id} (${task.agentName}, \"${task.description}\") finished with status ${task.status} after ${task.turnsExecuted} turns (${task.terminateMode})."
        )
        val body = if (task.status == TaskStatus.FAILED) task.errorText.ifBlank { task.reportText } else task.reportText
        if (body.isNotBlank()) {
            appendLine()
            appendLine(body)
        }
        append("</background-result>")
    }
}
