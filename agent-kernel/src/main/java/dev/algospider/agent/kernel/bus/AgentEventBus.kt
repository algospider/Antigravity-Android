package dev.algospider.agent.kernel.bus

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface AgentDomainEvent {
    val timestampMs: Long

    data class WorkspaceMutated(
        val missionId: String? = null,
        val modifiedPaths: List<String> = emptyList(),
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : AgentDomainEvent

    data class CheckpointRecorded(
        val missionId: String,
        val checkpointId: String,
        val label: String,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : AgentDomainEvent

    data class ToolExecuted(
        val missionId: String,
        val toolName: String,
        val isError: Boolean,
        val durationMs: Long,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : AgentDomainEvent

    data class MissionStatusChanged(
        val missionId: String,
        val statusLabel: String,
        val isRunning: Boolean,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : AgentDomainEvent

    data class BackgroundNotice(
        val message: String,
        val missionId: String? = null,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : AgentDomainEvent
}

/**
 * Thread-safe non-blocking domain event bus so UI, workspace watchers, and background monitors observe lifecycle state
 * cleanly without ad-hoc callback chains.
 */
class AgentEventBus {
    private val _events =
        MutableSharedFlow<AgentDomainEvent>(
            replay = 16,
            extraBufferCapacity = 128,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val events: SharedFlow<AgentDomainEvent> = _events.asSharedFlow()

    fun publish(event: AgentDomainEvent) {
        _events.tryEmit(event)
    }
}
