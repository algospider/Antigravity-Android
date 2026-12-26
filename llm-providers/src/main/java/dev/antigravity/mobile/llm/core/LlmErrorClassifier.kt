package dev.antigravity.mobile.llm.core

import dev.antigravity.mobile.llm.streaming.HttpException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException

enum class LlmFailureKind {
    RATE_LIMIT_429,
    QUOTA_EXHAUSTED,
    AUTH_ERROR_401_403,
    BILLING_402,
    BAD_REQUEST_400,
    THINKING_SIGNATURE_400,
    DEEPSEEK_REASONING_MISSING,
    INVALID_STREAM_EMPTY,
    INVALID_STREAM_THINKING_ONLY,
    CONTEXT_OVERFLOW,
    SERVER_5XX,
    NETWORK_TRANSIENT,
    CANCELLED,
    UNKNOWN,
}

data class LlmErrorClassification(
    val kind: LlmFailureKind,
    val httpStatus: Int? = null,
    val retryable: Boolean = false,
    val needsFallback: Boolean = false,
    val userMessage: String,
    val rawMessage: String,
)

class InvalidStreamException(val streamErrorType: StreamErrorType, message: String) : RuntimeException(message) {
    enum class StreamErrorType {
        NO_FINISH_REASON,
        NO_RESPONSE_TEXT,
        THINKING_ONLY_RESPONSE,
        MALFORMED_FUNCTION_CALL,
    }
}

object LlmErrorClassifier {
    private val statusRegex = Regex("""\b(400|401|402|403|404|408|409|413|422|429|500|502|503|504|529)\b""")

    fun classify(throwable: Throwable): LlmErrorClassification {
        if (throwable is CancellationException) {
            return LlmErrorClassification(
                kind = LlmFailureKind.CANCELLED,
                retryable = false,
                needsFallback = false,
                userMessage = "Cancelled by user",
                rawMessage = throwable.message.orEmpty(),
            )
        }
        if (throwable is InvalidStreamException) {
            val kind =
                when (throwable.streamErrorType) {
                    InvalidStreamException.StreamErrorType.THINKING_ONLY_RESPONSE ->
                        LlmFailureKind.INVALID_STREAM_THINKING_ONLY
                    else -> LlmFailureKind.INVALID_STREAM_EMPTY
                }
            return LlmErrorClassification(
                kind = kind,
                retryable = true,
                needsFallback = false,
                userMessage = throwable.message ?: "Incomplete response stream",
                rawMessage = throwable.message.orEmpty(),
            )
        }

        val msg =
            generateSequence(throwable) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" | ")
                .ifBlank { throwable::class.simpleName.orEmpty() }
        val lower = msg.lowercase()
        val status = statusRegex.find(msg)?.value?.toIntOrNull()

        if (
            throwable is SocketTimeoutException ||
                throwable is UnknownHostException ||
                throwable is IOException && status == null
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.NETWORK_TRANSIENT,
                retryable = true,
                needsFallback = false,
                userMessage = "Transient network error: ${msg.take(240)}",
                rawMessage = msg,
            )
        }

        if (
            lower.contains("reasoning_content") &&
                (lower.contains("missing") || lower.contains("required") || status == 400)
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.DEEPSEEK_REASONING_MISSING,
                httpStatus = status ?: 400,
                retryable = true,
                needsFallback = false,
                userMessage = "Thinking history missing reasoning_content; retrying without thinking on restored turn.",
                rawMessage = msg,
            )
        }

        if (lower.contains("thoughtsignature") || lower.contains("thought_signature")) {
            return LlmErrorClassification(
                kind = LlmFailureKind.THINKING_SIGNATURE_400,
                httpStatus = status ?: 400,
                retryable = true,
                needsFallback = false,
                userMessage = "Model requested valid thoughtSignature; hardening history and retrying.",
                rawMessage = msg,
            )
        }

        if (
            lower.contains("context length") ||
                lower.contains("maximum context") ||
                lower.contains("too many tokens") ||
                lower.contains("exceeds the maximum number of tokens") ||
                status == 413
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.CONTEXT_OVERFLOW,
                httpStatus = status ?: 400,
                retryable = false,
                needsFallback = false,
                userMessage = "Context window exceeded; compact history before retrying.",
                rawMessage = msg,
            )
        }

        if (
            status == 429 ||
                lower.contains("rate limit") ||
                lower.contains("resource_exhausted") ||
                lower.contains("too many requests")
        ) {
            val isQuota =
                lower.contains("quota") ||
                    lower.contains("daily limit") ||
                    lower.contains("exceeded your current quota")
            return LlmErrorClassification(
                kind = if (isQuota) LlmFailureKind.QUOTA_EXHAUSTED else LlmFailureKind.RATE_LIMIT_429,
                httpStatus = status ?: 429,
                retryable = !isQuota,
                needsFallback = isQuota,
                userMessage = if (isQuota) "Model quota exhausted." else "Rate limited (429); backing off.",
                rawMessage = msg,
            )
        }

        if (status == 402 || lower.contains("insufficient balance") || lower.contains("billing")) {
            return LlmErrorClassification(
                kind = LlmFailureKind.BILLING_402,
                httpStatus = 402,
                retryable = false,
                needsFallback = true,
                userMessage = "Provider billing or credit limit reached (402).",
                rawMessage = msg,
            )
        }

        if (status == 401 || status == 403 || lower.contains("unauthorized") || lower.contains("invalid api key")) {
            return LlmErrorClassification(
                kind = LlmFailureKind.AUTH_ERROR_401_403,
                httpStatus = status ?: 401,
                retryable = false,
                needsFallback = false,
                userMessage = "Authentication failed ($status). Verify your API key and permissions.",
                rawMessage = msg,
            )
        }

        if (status != null && (status >= 500 || status == 408)) {
            return LlmErrorClassification(
                kind = LlmFailureKind.SERVER_5XX,
                httpStatus = status,
                retryable = true,
                needsFallback = true,
                userMessage = "Provider temporary server error (HTTP $status).",
                rawMessage = msg,
            )
        }

        if (status == 404) {
            return LlmErrorClassification(
                kind = LlmFailureKind.BAD_REQUEST_400,
                httpStatus = 404,
                retryable = false,
                needsFallback = true,
                userMessage = "Provider endpoint or model not found (HTTP 404).",
                rawMessage = msg,
            )
        }

        if (status == 400 || throwable is HttpException) {
            return LlmErrorClassification(
                kind = LlmFailureKind.BAD_REQUEST_400,
                httpStatus = status ?: 400,
                retryable = false,
                needsFallback = false,
                userMessage = "Provider rejected request: ${msg.take(300)}",
                rawMessage = msg,
            )
        }

        return LlmErrorClassification(
            kind = LlmFailureKind.UNKNOWN,
            httpStatus = status,
            retryable =
                lower.contains("timeout") || lower.contains("connection reset") || lower.contains("broken pipe"),
            needsFallback = false,
            userMessage = msg.take(300),
            rawMessage = msg,
        )
    }
}
