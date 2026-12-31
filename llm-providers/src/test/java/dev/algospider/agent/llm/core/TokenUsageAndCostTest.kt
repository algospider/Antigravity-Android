package dev.algospider.agent.llm.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TokenUsageAndCostTest {
    @Test
    fun `cacheHitRatio handles zero and cached prompt fractions accurately`() {
        assertThat(TokenUsage().cacheHitRatio()).isEqualTo(0f)
        val u = TokenUsage(promptTokens = 10_000, cachedTokens = 7_500, completionTokens = 400, totalTokens = 10_400)
        assertThat(u.cacheHitRatio()).isWithin(0.001f).of(0.75f)
    }

    @Test
    fun `plus operator and merge preserve cacheWriteTokens reasoningTokens and costUsd`() {
        val a =
            TokenUsage(
                promptTokens = 2_000,
                completionTokens = 300,
                cachedTokens = 1_200,
                totalTokens = 2_300,
                cacheWriteTokens = 500,
                reasoningTokens = 120,
                costUsd = 0.0012,
            )
        val b =
            TokenUsage(
                promptTokens = 3_000,
                completionTokens = 400,
                cachedTokens = 2_500,
                totalTokens = 3_400,
                cacheWriteTokens = 0,
                reasoningTokens = 200,
                costUsd = 0.0008,
            )
        val sum = a + b
        assertThat(sum.promptTokens).isEqualTo(5_000)
        assertThat(sum.cachedTokens).isEqualTo(3_700)
        assertThat(sum.cacheWriteTokens).isEqualTo(500)
        assertThat(sum.reasoningTokens).isEqualTo(320)
        assertThat(sum.costUsd).isWithin(0.00001).of(0.0020)

        val merged = a.merge(TokenUsage(promptTokens = 2_500, completionTokens = 0, costUsd = null))
        assertThat(merged.promptTokens).isEqualTo(2_500)
        assertThat(merged.completionTokens).isEqualTo(300)
        assertThat(merged.cachedTokens).isEqualTo(1_200)
        assertThat(merged.costUsd).isWithin(0.00001).of(0.0012)
    }
}
