package dev.algospider.agent.llm.core

import kotlin.math.min
import kotlin.random.Random

/**
 * Bounds retry-after delays, fails fast on TLS/certificate errors, caps timeout retries (`maxTimeouts = 3`), and
 * separates unreachable-host backoff from normal rate-limit/server retries.
 */
class ModelRetryPolicy(
    private val maxGeneralAttempts: Int = 6,
    private val maxTimeouts: Int = 3,
    private val maxDelayCapMs: Long = 15_000L,
    private val maxUnreachableCapMs: Long = 30_000L,
    private val maxRetryAfterCapMs: Long = 15 * 60_000L,
) {
    data class RetryDecision(val shouldRetry: Boolean, val attemptNumber: Int, val delayMs: Long)

    private var generalAttempts = 0
    private var unreachableAttempts = 0
    private var timeoutCount = 0

    fun decide(
        classification: LlmErrorClassification,
        recoveredViaFallback: Boolean = false,
        jitterRatio: Double = Random.nextDouble(0.0, 0.2),
    ): RetryDecision {
        if (classification.kind == LlmFailureKind.CANCELLED || classification.kind == LlmFailureKind.TLS_CERT_ERROR) {
            return RetryDecision(shouldRetry = false, attemptNumber = generalAttempts, delayMs = 0L)
        }

        if (classification.isTimeout) {
            timeoutCount++
            if (timeoutCount > maxTimeouts) {
                return RetryDecision(shouldRetry = false, attemptNumber = generalAttempts, delayMs = 0L)
            }
        }

        if (!classification.retryable && !recoveredViaFallback) {
            return RetryDecision(shouldRetry = false, attemptNumber = generalAttempts, delayMs = 0L)
        }

        if (classification.isUnreachable) {
            unreachableAttempts++
            val base = min(maxUnreachableCapMs, 2_000L * (1L shl (unreachableAttempts - 1).coerceAtMost(5)))
            val withJitter = min(maxUnreachableCapMs, (base * (1.0 + jitterRatio)).toLong())
            return RetryDecision(
                shouldRetry = unreachableAttempts <= maxGeneralAttempts,
                attemptNumber = unreachableAttempts,
                delayMs = withJitter,
            )
        }

        generalAttempts++
        if (generalAttempts > maxGeneralAttempts) {
            return RetryDecision(shouldRetry = false, attemptNumber = generalAttempts, delayMs = 0L)
        }

        if (recoveredViaFallback && !classification.retryable) {
            return RetryDecision(shouldRetry = true, attemptNumber = generalAttempts, delayMs = 250L)
        }

        val exp = min(10_000L, 1_500L * (1L shl (generalAttempts - 1).coerceAtMost(4)))
        val withJitter = (exp * (1.0 + jitterRatio)).toLong()
        val boundedHeaderDelay =
            classification.retryAfterMs?.coerceIn(250L, maxRetryAfterCapMs)?.coerceAtMost(maxDelayCapMs)
        val delayMs = maxOf(withJitter, boundedHeaderDelay ?: 0L).coerceIn(250L, maxDelayCapMs)
        return RetryDecision(shouldRetry = true, attemptNumber = generalAttempts, delayMs = delayMs)
    }

    companion object {
        /** One-shot utility calls (title/judge/compaction) only retry before remote execution started. */
        fun isOneShotSafeRetry(classification: LlmErrorClassification): Boolean =
            when (classification.kind) {
                LlmFailureKind.RATE_LIMIT_429,
                LlmFailureKind.SERVER_5XX -> true
                LlmFailureKind.NETWORK_TRANSIENT -> classification.isUnreachable || !classification.isTimeout
                else -> false
            }
    }
}
