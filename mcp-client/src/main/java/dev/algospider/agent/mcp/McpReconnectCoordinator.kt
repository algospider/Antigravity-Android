package dev.algospider.agent.mcp

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Race-safe MCP reconnect scheduler combining connection identity guards with dual backoff schedules (`1s..10s` for
 * live reconnects, `2s * 4^n` x6 for cold-start retries).
 */
internal class McpReconnectCoordinator(private val scope: CoroutineScope) {

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val generations = ConcurrentHashMap<String, AtomicLong>()

    fun nextGeneration(serverId: String): Long =
        generations.computeIfAbsent(serverId) { AtomicLong(0L) }.incrementAndGet()

    fun cancel(serverId: String) {
        generations[serverId]?.incrementAndGet()
        activeJobs.remove(serverId)?.cancel()
    }

    fun scheduleReconnect(
        serverId: String,
        expectedGeneration: Long,
        coldStart: Boolean,
        isStillWanted: () -> Boolean,
        attemptConnect: suspend () -> Boolean,
    ) {
        cancel(serverId)
        val newGen = nextGeneration(serverId)
        val job =
            scope.launch {
                val maxAttempts = 6
                val attempts = AtomicInteger(0)
                while (isActive && attempts.get() < maxAttempts) {
                    val attempt = attempts.incrementAndGet()
                    val delayMs = computeBackoffMs(attempt, coldStart)
                    delay(delayMs)
                    if (!isStillWanted()) return@launch
                    val currentGen = generations[serverId]?.get() ?: expectedGeneration
                    if (currentGen != newGen) return@launch
                    val ok =
                        try {
                            attemptConnect()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            false
                        }
                    if (ok) return@launch
                }
            }
        activeJobs[serverId] = job
    }

    fun shutdown() {
        activeJobs.keys.toList().forEach(::cancel)
        activeJobs.clear()
        generations.clear()
    }

    companion object {
        fun computeBackoffMs(attempt: Int, coldStart: Boolean): Long {
            val n = attempt.coerceAtLeast(1)
            return if (coldStart) {
                var factor = 1L
                repeat((n - 1).coerceAtMost(5)) { factor *= 4L }
                (2_000L * factor).coerceAtMost(2_048_000L)
            } else {
                val shift = (n - 1).coerceAtMost(4)
                (1_000L shl shift).coerceAtMost(10_000L)
            }
        }
    }
}
