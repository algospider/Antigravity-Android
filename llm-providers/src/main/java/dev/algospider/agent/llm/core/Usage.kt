package dev.algospider.agent.llm.core

import kotlinx.serialization.Serializable

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val costUsd: Double? = null,
) {
    fun cacheHitRatio(): Float {
        if (promptTokens <= 0) return 0f
        return (cachedTokens.toFloat() / promptTokens.toFloat()).coerceIn(0f, 1f)
    }

    operator fun plus(other: TokenUsage): TokenUsage {
        val nextPrompt = promptTokens + other.promptTokens
        val nextCompletion = completionTokens + other.completionTokens
        val nextCached = cachedTokens + other.cachedTokens
        val nextCacheWrite = cacheWriteTokens + other.cacheWriteTokens
        val nextReasoning = reasoningTokens + other.reasoningTokens
        val nextTotal = (totalTokens + other.totalTokens).coerceAtLeast(nextPrompt + nextCompletion)
        val nextCost =
            when {
                costUsd != null && other.costUsd != null -> costUsd + other.costUsd
                other.costUsd != null -> other.costUsd
                else -> costUsd
            }
        return TokenUsage(
            promptTokens = nextPrompt,
            completionTokens = nextCompletion,
            cachedTokens = nextCached,
            totalTokens = nextTotal,
            cacheWriteTokens = nextCacheWrite,
            reasoningTokens = nextReasoning,
            costUsd = nextCost,
        )
    }
}

fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = other.promptTokens.takeIf { it > 0 } ?: (this?.promptTokens ?: 0)
    val completionTokens = other.completionTokens.takeIf { it > 0 } ?: (this?.completionTokens ?: 0)
    val cachedTokens = other.cachedTokens.takeIf { it > 0 } ?: (this?.cachedTokens ?: 0)
    val cacheWriteTokens = other.cacheWriteTokens.takeIf { it > 0 } ?: (this?.cacheWriteTokens ?: 0)
    val reasoningTokens = other.reasoningTokens.takeIf { it > 0 } ?: (this?.reasoningTokens ?: 0)
    val costUsd = other.costUsd ?: this?.costUsd
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = maxOf(promptTokens + completionTokens, other.totalTokens),
        cachedTokens = cachedTokens,
        cacheWriteTokens = cacheWriteTokens,
        reasoningTokens = reasoningTokens,
        costUsd = costUsd,
    )
}
