@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.llm.core

import com.google.common.truth.Truth.assertThat
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.models.UIMessagePart
import org.junit.Test

class TokenLimitsAndClassifierTest {
    @Test
    fun `token limits match gemini and deepseek families`() {
        assertThat(TokenLimits.tokenLimit("gemini-2.5-pro")).isEqualTo(1_048_576)
        assertThat(TokenLimits.tokenLimit("gemma-4-31b-it")).isEqualTo(256_000)
        assertThat(TokenLimits.tokenLimit("deepseek-reasoner")).isEqualTo(128_000)
        assertThat(TokenLimits.tokenLimit("claude-sonnet-4")).isEqualTo(200_000)
        assertThat(TokenLimits.outputTokenLimit("gemini-2.5-flash")).isEqualTo(65_536)
    }

    @Test
    fun `token estimator weights ascii and cjk text plus tool payloads`() {
        val asciiMsg = UIMessage.user("hello world test")
        val cjkMsg = UIMessage.user("你好世界")
        assertThat(TokenEstimator.estimateMessageTokens(asciiMsg)).isAtLeast(5)
        assertThat(TokenEstimator.estimateMessageTokens(cjkMsg)).isAtLeast(5)
        val withTool =
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts =
                    listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call_1",
                            toolName = "read_file",
                            input = """{"file_path":"a.kt"}""",
                            output = listOf(UIMessagePart.Text("line 1\nline 2")),
                        )
                    ),
            )
        assertThat(TokenEstimator.estimateMessageTokens(withTool)).isGreaterThan(32)
    }

    @Test
    fun `error classifier distinguishes retryable 429 vs quota vs deepseek reasoning 400`() {
        val rate = LlmErrorClassifier.classify(RuntimeException("HTTP 429 Too Many Requests"))
        assertThat(rate.kind).isEqualTo(LlmFailureKind.RATE_LIMIT_429)
        assertThat(rate.retryable).isTrue()

        val quota = LlmErrorClassifier.classify(RuntimeException("HTTP 429 You exceeded your current quota"))
        assertThat(quota.kind).isEqualTo(LlmFailureKind.QUOTA_EXHAUSTED)
        assertThat(quota.needsFallback).isTrue()

        val deepseek =
            LlmErrorClassifier.classify(
                RuntimeException("HTTP 400 Missing reasoning_content field in the assistant message")
            )
        assertThat(deepseek.kind).isEqualTo(LlmFailureKind.DEEPSEEK_REASONING_MISSING)
        assertThat(deepseek.retryable).isTrue()

        val billing = LlmErrorClassifier.classify(RuntimeException("HTTP 402 Insufficient Balance"))
        assertThat(billing.kind).isEqualTo(LlmFailureKind.BILLING_402)
        assertThat(billing.needsFallback).isTrue()

        val notFound =
            LlmErrorClassifier.classify(dev.antigravity.mobile.llm.streaming.HttpException("HTTP 404: page not found"))
        assertThat(notFound.httpStatus).isEqualTo(404)
        assertThat(notFound.needsFallback).isTrue()
    }
}
