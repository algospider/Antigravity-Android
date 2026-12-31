package dev.algospider.agent.llm.core

import dev.algospider.agent.llm.streaming.HttpException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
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
    PAYLOAD_TOO_LARGE_413,
    MEDIA_LIMIT,
    CONTENT_FILTER,
    TLS_CERT_ERROR,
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
    val isUnreachable: Boolean = false,
    val isTimeout: Boolean = false,
    val retryAfterMs: Long? = null,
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
    private val mediaLimitRegex =
        Regex(
            """(too many|maximum|max)\s+(?:\w+\s+){0,3}(images?|videos?|pdfs?|media|attachments?|pages?|frames?)|\b(image|pdf|video|audio)\s+(?:is\s+)?(too large|exceeds?\s+(?:the\s+)?(?:limit|maximum|size)|unsupported size)""",
            RegexOption.IGNORE_CASE,
        )
    private val retryAfterMsRegex =
        Regex("""retry[-_\s]*after[-_\s]*ms\s*[:=]\s*["']?(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val retryAfterDurationRegex =
        Regex(
            """(?:retry[-_\s]*(?:after|in)|try again in)\s*[:=]?\s*["']?(\d+(?:\.\d+)?)\s*(ms|milliseconds?|s|sec|secs|seconds?|m|min|mins|minutes?)?""",
            RegexOption.IGNORE_CASE,
        )
    private val tlsMessageHints =
        listOf(
            "unable to find valid certification path",
            "unable to verify the first certificate",
            "unable to get local issuer certificate",
            "self-signed certificate",
            "self signed certificate",
            "certificate verify failed",
            "certificate has expired",
            "cert_has_expired",
            "trust anchor for certification path not found",
            "hostname verification failed",
            "hostname mismatch",
        )
    private val unreachableHints =
        listOf(
            "unable to resolve host",
            "failed to connect",
            "connection refused",
            "network is unreachable",
            "no route to host",
            "econnrefused",
            "enetunreach",
            "ehostunreach",
        )

    fun classify(throwable: Throwable): LlmErrorClassification {
        if (hasCause<CancellationException>(throwable)) {
            return LlmErrorClassification(
                kind = LlmFailureKind.CANCELLED,
                retryable = false,
                needsFallback = false,
                userMessage = "Cancelled by user",
                rawMessage = throwable.message.orEmpty(),
            )
        }
        val invalidStream = findCause<InvalidStreamException>(throwable)
        if (invalidStream != null) {
            val kind =
                when (invalidStream.streamErrorType) {
                    InvalidStreamException.StreamErrorType.THINKING_ONLY_RESPONSE ->
                        LlmFailureKind.INVALID_STREAM_THINKING_ONLY
                    else -> LlmFailureKind.INVALID_STREAM_EMPTY
                }
            return LlmErrorClassification(
                kind = kind,
                retryable = true,
                needsFallback = false,
                userMessage = invalidStream.message ?: "Incomplete response stream",
                rawMessage = invalidStream.message.orEmpty(),
            )
        }

        val msg =
            generateSequence(throwable) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" | ")
                .ifBlank { throwable::class.simpleName.orEmpty() }
        val lower = msg.lowercase()
        val status = statusRegex.find(msg)?.value?.toIntOrNull()
        val retryAfterMs = parseRetryAfterMs(msg)
        val isTimeout =
            hasCause<SocketTimeoutException>(throwable) ||
                status == 408 ||
                status == 504 ||
                lower.contains("timed out") ||
                lower.contains("timeout") ||
                lower.contains("etimedout")
        val isUnreachable =
            hasCause<UnknownHostException>(throwable) ||
                hasCause<ConnectException>(throwable) ||
                unreachableHints.any { lower.contains(it) }

        val isTlsCertError =
            hasCause<CertPathValidatorException>(throwable) ||
                hasCause<CertificateException>(throwable) ||
                (hasCause<SSLHandshakeException>(throwable) &&
                    (lower.contains("cert") || lower.contains("trust") || lower.contains("pkix"))) ||
                tlsMessageHints.any { lower.contains(it) }
        if (isTlsCertError) {
            return LlmErrorClassification(
                kind = LlmFailureKind.TLS_CERT_ERROR,
                httpStatus = status,
                retryable = false,
                needsFallback = false,
                userMessage = "TLS certificate validation failed: ${msg.take(240)}",
                rawMessage = msg,
            )
        }

        if (mediaLimitRegex.containsMatchIn(msg)) {
            return LlmErrorClassification(
                kind = LlmFailureKind.MEDIA_LIMIT,
                httpStatus = status ?: 400,
                retryable = true,
                needsFallback = false,
                userMessage = "Provider media/attachment limit exceeded; trimming older media and retrying.",
                rawMessage = msg,
            )
        }

        val streamAbortHints =
            lower.contains("operation was aborted") ||
                lower.contains("stream aborted") ||
                lower.contains("stream terminated") ||
                lower.contains("response ended prematurely") ||
                lower.contains("unexpected end of stream")

        if (
            hasCause<SocketTimeoutException>(throwable) ||
                hasCause<UnknownHostException>(throwable) ||
                hasCause<ConnectException>(throwable) ||
                streamAbortHints ||
                (hasCause<IOException>(throwable) && status == null)
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.NETWORK_TRANSIENT,
                httpStatus = status,
                retryable = true,
                needsFallback = false,
                isUnreachable = isUnreachable,
                isTimeout = isTimeout,
                retryAfterMs = retryAfterMs,
                userMessage =
                    if (streamAbortHints) "Provider stream aborted prematurely; retrying."
                    else "Transient network error: ${msg.take(240)}",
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
                lower.contains("prompt is too long") ||
                lower.contains("input is too long") ||
                lower.contains("context_length_exceeded")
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
            status == 413 ||
                lower.contains("payload too large") ||
                lower.contains("request entity too large") ||
                lower.contains("request body too large")
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.PAYLOAD_TOO_LARGE_413,
                httpStatus = 413,
                retryable = false,
                needsFallback = false,
                userMessage = "Request payload exceeded provider size limit (HTTP 413); trim media or compact history.",
                rawMessage = msg,
            )
        }

        if (
            lower.contains("content_filter") ||
                lower.contains("content filter") ||
                lower.contains("safety filter") ||
                lower.contains("blocked by safety") ||
                lower.contains("output blocked by content filtering")
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.CONTENT_FILTER,
                httpStatus = status ?: 400,
                retryable = false,
                needsFallback = true,
                userMessage = "Provider safety/content filter blocked this response.",
                rawMessage = msg,
            )
        }

        val hasQuotaHint =
            lower.contains("key limit exceeded") ||
                lower.contains("daily limit") ||
                lower.contains("exceeded your current quota") ||
                lower.contains("usage limit") ||
                lower.contains("spend limit") ||
                lower.contains("quota")

        if (
            hasQuotaHint &&
                (status == 422 ||
                    status == 429 ||
                    lower.contains("rate limit") ||
                    lower.contains("resource_exhausted") ||
                    lower.contains("limit"))
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.QUOTA_EXHAUSTED,
                httpStatus = status ?: 429,
                retryable = false,
                needsFallback = true,
                retryAfterMs = retryAfterMs,
                userMessage = "Model or API key quota exhausted.",
                rawMessage = msg,
            )
        }

        if (
            status == 429 ||
                lower.contains("rate limit") ||
                lower.contains("resource_exhausted") ||
                lower.contains("too many requests")
        ) {
            return LlmErrorClassification(
                kind = LlmFailureKind.RATE_LIMIT_429,
                httpStatus = status ?: 429,
                retryable = true,
                needsFallback = false,
                retryAfterMs = retryAfterMs,
                userMessage = "Rate limited (429); backing off.",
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
                isTimeout = isTimeout,
                retryAfterMs = retryAfterMs,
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

        if (status == 400 || hasCause<HttpException>(throwable)) {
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
            retryable = isTimeout || lower.contains("connection reset") || lower.contains("broken pipe"),
            needsFallback = false,
            isUnreachable = isUnreachable,
            isTimeout = isTimeout,
            retryAfterMs = retryAfterMs,
            userMessage = msg.take(300),
            rawMessage = msg,
        )
    }

    fun parseRetryAfterMs(rawMessage: String): Long? {
        retryAfterMsRegex.find(rawMessage)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { ms ->
            if (ms > 0.0) return ms.toLong()
        }
        val match = retryAfterDurationRegex.find(rawMessage) ?: return null
        val amount = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return null
        if (amount <= 0.0) return null
        val unit = match.groupValues.getOrNull(2).orEmpty().lowercase()
        return when {
            unit.startsWith("ms") || unit.startsWith("millisecond") -> amount.toLong()
            unit.startsWith("m") -> (amount * 60_000.0).toLong()
            else -> (amount * 1_000.0).toLong()
        }
    }

    private inline fun <reified T : Throwable> hasCause(throwable: Throwable): Boolean = findCause<T>(throwable) != null

    private inline fun <reified T : Throwable> findCause(throwable: Throwable): T? {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 16) {
            if (current is T) return current
            current = current.cause
            depth++
        }
        return null
    }
}
