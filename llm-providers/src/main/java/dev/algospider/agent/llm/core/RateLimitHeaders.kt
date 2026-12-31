package dev.algospider.agent.llm.core

import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Headers

/**
 * Normalizes HTTP rate-limit & retry headers across OpenAI, Anthropic, Kilo/OpenRouter, and custom OpenAI-compatible
 * gateways, and tracks per-credential cooldown windows for safe multi-key rotation.
 */
object RateLimitHeaders {
    data class RateLimitInfo(
        val retryAfterMs: Long? = null,
        val shouldRetryHeader: Boolean? = null,
        val remainingRequests: Int? = null,
        val remainingTokens: Int? = null,
    )

    private val durationPartRegex =
        Regex(
            """(\d+(?:\.\d+)?)\s*(ms|milliseconds?|s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?)""",
            RegexOption.IGNORE_CASE,
        )

    fun parse(headers: Headers, nowMs: Long = System.currentTimeMillis()): RateLimitInfo {
        val shouldRetry =
            headers["x-should-retry"]?.trim()?.lowercase()?.let { v ->
                when (v) {
                    "true",
                    "1",
                    "yes" -> true
                    "false",
                    "0",
                    "no" -> false
                    else -> null
                }
            }

        val remReq =
            (headers["x-ratelimit-remaining-requests"] ?: headers["anthropic-ratelimit-requests-remaining"])
                ?.trim()
                ?.toIntOrNull()
        val remTok =
            (headers["x-ratelimit-remaining-tokens"] ?: headers["anthropic-ratelimit-tokens-remaining"])
                ?.trim()
                ?.toIntOrNull()

        val delayMs = parseRetryAfterMs(headers, nowMs)
        return RateLimitInfo(
            retryAfterMs = delayMs,
            shouldRetryHeader = shouldRetry,
            remainingRequests = remReq,
            remainingTokens = remTok,
        )
    }

    fun parseRetryAfterMs(headers: Headers, nowMs: Long = System.currentTimeMillis()): Long? {
        headers["retry-after-ms"]?.trim()?.toDoubleOrNull()?.let { ms -> if (ms > 0.0) return ms.toLong() }

        headers["retry-after"]?.trim()?.let { raw ->
            parseRetryAfterValue(raw, nowMs)?.let {
                return it
            }
        }

        val resetHeaders =
            listOf(
                "x-ratelimit-reset-requests",
                "x-ratelimit-reset-tokens",
                "anthropic-ratelimit-requests-reset",
                "anthropic-ratelimit-tokens-reset",
                "x-codex-primary-reset-after-seconds",
                "x-codex-secondary-reset-after-seconds",
            )
        var maxResetMs: Long? = null
        for (name in resetHeaders) {
            val raw = headers[name]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val parsed =
                if (name.endsWith("-seconds")) {
                    raw.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { (it * 1_000.0).toLong() }
                } else {
                    parseResetTimestampOrDurationMs(raw, nowMs)
                }
            if (parsed != null && parsed > 0L) {
                maxResetMs = maxOf(maxResetMs ?: 0L, parsed)
            }
        }
        return maxResetMs
    }

    internal fun parseRetryAfterValue(raw: String, nowMs: Long): Long? {
        raw.toDoubleOrNull()?.let { sec -> if (sec > 0.0) return (sec * 1_000.0).toLong() }
        parseDurationStringMs(raw)?.let {
            return it
        }
        return runCatching {
                val instant = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                (instant.toEpochMilli() - nowMs).coerceAtLeast(0L)
            }
            .getOrNull()
            ?.takeIf { it > 0L }
    }

    internal fun parseResetTimestampOrDurationMs(raw: String, nowMs: Long): Long? {
        // Epoch seconds/millis or ISO-8601 timestamp (e.g., anthropic-ratelimit-*-reset RFC 3339)
        runCatching { Instant.parse(raw) }
            .getOrNull()
            ?.let { instant ->
                val diff = instant.toEpochMilli() - nowMs
                if (diff > 0L) return diff
            }
        raw.toLongOrNull()?.let { num ->
            val epochMs = if (num > 1_000_000_000_000L) num else if (num > 1_000_000_000L) num * 1_000L else null
            if (epochMs != null) {
                val diff = epochMs - nowMs
                if (diff > 0L) return diff
            }
        }
        return parseDurationStringMs(raw)
    }

    internal fun parseDurationStringMs(raw: String): Long? {
        val matches = durationPartRegex.findAll(raw).toList()
        if (matches.isEmpty()) return null
        var totalMs = 0L
        for (m in matches) {
            val amount = m.groupValues[1].toDoubleOrNull() ?: continue
            val unit = m.groupValues[2].lowercase()
            val partMs =
                when {
                    unit.startsWith("ms") || unit.startsWith("millisecond") -> amount
                    unit.startsWith("h") -> amount * 3_600_000.0
                    unit.startsWith("m") -> amount * 60_000.0
                    else -> amount * 1_000.0
                }
            totalMs += partMs.toLong().coerceAtLeast(0L)
        }
        return totalMs.takeIf { it > 0L }
    }
}

/** Tracks per-key rate-limit/auth cooldowns so `KeyRoulette` skips temporarily throttled keys cleanly. */
object KeyCooldownTracker {
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun keyToken(providerId: String, apiKey: String): String =
        "$providerId::${apiKey.hashCode()}:${apiKey.take(6)}"

    fun markCooldown(providerId: String, apiKey: String, durationMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (apiKey.isBlank() || durationMs <= 0L) return
        val capped = durationMs.coerceIn(500L, 15 * 60_000L)
        cooldownUntilMs[keyToken(providerId, apiKey)] = nowMs + capped
    }

    fun isCoolingDown(providerId: String, apiKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (apiKey.isBlank()) return false
        val token = keyToken(providerId, apiKey)
        val until = cooldownUntilMs[token] ?: return false
        if (until <= nowMs) {
            cooldownUntilMs.remove(token, until)
            return false
        }
        return true
    }

    fun clear() {
        cooldownUntilMs.clear()
    }
}
