@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.core

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import org.junit.Test

class TokenLimitsAndClassifierTest {
    @Test
    fun `token limits match gemini and deepseek families`() {
        assertThat(TokenLimits.tokenLimit("gemini-2.5-pro")).isEqualTo(1_048_576)
        assertThat(TokenLimits.tokenLimit("gemma-4-31b-it")).isEqualTo(256_000)
        assertThat(TokenLimits.tokenLimit("deepseek-reasoner")).isEqualTo(128_000)
        assertThat(TokenLimits.tokenLimit("claude-sonnet-4")).isEqualTo(200_000)
        assertThat(TokenLimits.tokenLimit("kilo-auto/free")).isEqualTo(200_000)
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
            LlmErrorClassifier.classify(dev.algospider.agent.llm.streaming.HttpException("HTTP 404: page not found"))
        assertThat(notFound.httpStatus).isEqualTo(404)
        assertThat(notFound.needsFallback).isTrue()
    }

    @Test
    fun `error classifier and retry policy handle tls fail-fast timeout cap media limit and retry-after`() {
        val tlsErr =
            LlmErrorClassifier.classify(
                javax.net.ssl.SSLHandshakeException(
                    "PKIX path building failed: unable to find valid certification path"
                )
            )
        assertThat(tlsErr.kind).isEqualTo(LlmFailureKind.TLS_CERT_ERROR)
        assertThat(tlsErr.retryable).isFalse()

        val mediaErr = LlmErrorClassifier.classify(RuntimeException("HTTP 400 too many images in request"))
        assertThat(mediaErr.kind).isEqualTo(LlmFailureKind.MEDIA_LIMIT)
        assertThat(mediaErr.retryable).isTrue()

        val payload413 = LlmErrorClassifier.classify(RuntimeException("HTTP 413 Request Entity Too Large"))
        assertThat(payload413.kind).isEqualTo(LlmFailureKind.PAYLOAD_TOO_LARGE_413)
        assertThat(payload413.httpStatus).isEqualTo(413)

        val contentFilter =
            LlmErrorClassifier.classify(RuntimeException("HTTP 400 output blocked by content filtering"))
        assertThat(contentFilter.kind).isEqualTo(LlmFailureKind.CONTENT_FILTER)
        assertThat(contentFilter.needsFallback).isTrue()

        val retryAfterRate = LlmErrorClassifier.classify(RuntimeException("HTTP 429 Too Many Requests retry-after: 6"))
        assertThat(retryAfterRate.retryAfterMs).isEqualTo(6_000L)

        val policy = ModelRetryPolicy(maxGeneralAttempts = 5, maxTimeouts = 3, maxDelayCapMs = 15_000L)
        assertThat(policy.decide(tlsErr, jitterRatio = 0.0).shouldRetry).isFalse()
        assertThat(policy.decide(retryAfterRate, jitterRatio = 0.0).delayMs).isEqualTo(6_000L)

        val timeoutErr = LlmErrorClassifier.classify(java.net.SocketTimeoutException("Read timed out"))
        assertThat(timeoutErr.isTimeout).isTrue()
        assertThat(policy.decide(timeoutErr, jitterRatio = 0.0).shouldRetry).isTrue()
        assertThat(policy.decide(timeoutErr, jitterRatio = 0.0).shouldRetry).isTrue()
        assertThat(policy.decide(timeoutErr, jitterRatio = 0.0).shouldRetry).isTrue()
        assertThat(policy.decide(timeoutErr, jitterRatio = 0.0).shouldRetry).isFalse()

        val unreachableErr = LlmErrorClassifier.classify(java.net.UnknownHostException("Unable to resolve host"))
        assertThat(unreachableErr.isUnreachable).isTrue()
        assertThat(policy.decide(unreachableErr, jitterRatio = 0.0).shouldRetry).isTrue()

        val abortErr = LlmErrorClassifier.classify(RuntimeException("The operation was aborted"))
        assertThat(abortErr.kind).isEqualTo(LlmFailureKind.NETWORK_TRANSIENT)
        assertThat(abortErr.retryable).isTrue()
        assertThat(policy.decide(abortErr, jitterRatio = 0.0).shouldRetry).isTrue()

        val openRouter422Quota =
            LlmErrorClassifier.classify(
                RuntimeException(
                    "HTTP 422: The model provider refused this request. Provider message: Key limit exceeded (daily limit)."
                )
            )
        assertThat(openRouter422Quota.kind).isEqualTo(LlmFailureKind.QUOTA_EXHAUSTED)
        assertThat(openRouter422Quota.needsFallback).isTrue()
        assertThat(openRouter422Quota.retryable).isFalse()
    }
}
