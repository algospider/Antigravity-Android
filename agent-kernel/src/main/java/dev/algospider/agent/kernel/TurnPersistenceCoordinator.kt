package dev.algospider.agent.kernel

import dev.algospider.agent.kernel.bus.AgentDomainEvent
import dev.algospider.agent.kernel.bus.AgentEventBus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates memory state + throttled disk persistence over [MissionRepository]. Streaming token updates mutate the
 * in-memory `StateFlow` immediately for 60fps UI responsiveness while debouncing synchronous JSON writes (120 ms),
 * flushing immediately on terminal events or explicit commits.
 */
internal class TurnPersistenceCoordinator(
    private val missionRepo: MissionRepository,
    private val scope: CoroutineScope,
    private val eventBus: AgentEventBus,
    private val flushIntervalMs: Long = 120L,
) {
    private val pendingFlushJobs = ConcurrentHashMap<String, Job>()

    fun updateInMemoryThenThrottledPersist(missionId: String, transform: (MissionRecord) -> MissionRecord) {
        missionRepo.update(missionId, persist = false, transform = transform)
        if (pendingFlushJobs[missionId]?.isActive == true) return
        pendingFlushJobs[missionId] =
            scope.launch {
                delay(flushIntervalMs)
                val latest = missionRepo.getMission(missionId) ?: return@launch
                missionRepo.upsert(latest, persist = true)
            }
    }

    fun updateAndFlushImmediately(missionId: String, transform: (MissionRecord) -> MissionRecord) {
        pendingFlushJobs.remove(missionId)?.cancel()
        val updated = missionRepo.update(missionId, persist = true, transform = transform)
        if (updated != null) {
            eventBus.publish(
                AgentDomainEvent.MissionStatusChanged(
                    missionId = missionId,
                    statusLabel = updated.statusLabel,
                    isRunning = updated.isRunning,
                )
            )
        }
    }

    fun flushNow(missionId: String) {
        pendingFlushJobs.remove(missionId)?.cancel()
        missionRepo.getMission(missionId)?.let { missionRepo.upsert(it, persist = true) }
    }

    fun shutdown() {
        pendingFlushJobs.keys.toList().forEach { id ->
            pendingFlushJobs.remove(id)?.cancel()
            missionRepo.getMission(id)?.let { missionRepo.upsert(it, persist = true) }
        }
    }
}
