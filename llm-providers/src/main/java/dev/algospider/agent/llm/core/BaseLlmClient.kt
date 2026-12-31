package dev.algospider.agent.llm.core

import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Utility LLM client: handles exponential-backoff retries, single-shot utility text generation, and strict JSON
 * extraction for auxiliary agent passes (next-speaker check, loop detection, history compression snapshots,
 * summarization).
 */
class BaseLlmClient(
    private val providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
) {
    suspend fun generateTextWithRetry(
        providerSetting: ProviderSetting,
        model: Model,
        messages: List<UIMessage>,
        temperature: Float? = 0.2f,
        topP: Float? = 0.95f,
        maxTokens: Int? = null,
        reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
        maxAttempts: Int = 4,
        baseDelayMs: Long = 800L,
    ): MessageChunk {
        val provider = providerResolver(providerSetting)
        val params =
            TextGenerationParams(
                model = model,
                temperature = temperature,
                topP = topP,
                maxTokens = maxTokens,
                tools = emptyList(),
                reasoningLevel = reasoningLevel,
                // Avoid cache-write overhead on one-shot utility/summary requests.
                allowPromptCacheWrite = false,
            )

        var lastError: Throwable? = null
        val retryPolicy = ModelRetryPolicy(maxGeneralAttempts = maxAttempts.coerceAtLeast(1), maxDelayCapMs = 15_000L)
        for (attempt in 1..maxAttempts) {
            try {
                return provider.generateText(providerSetting, messages, params)
            } catch (t: Throwable) {
                lastError = t
                val classified = LlmErrorClassifier.classify(t)
                val decision = retryPolicy.decide(classified)
                if (!decision.shouldRetry || attempt >= maxAttempts) {
                    throw t
                }
                val fallbackDelay = min(15_000L, baseDelayMs * (1L shl (attempt - 1))) + Random.nextLong(0L, 350L)
                delay(maxOf(decision.delayMs, fallbackDelay).coerceAtMost(15_000L))
            }
        }
        throw lastError ?: IllegalStateException("LLM utility call failed without error details")
    }

    suspend fun generateJsonObject(
        providerSetting: ProviderSetting,
        model: Model,
        messages: List<UIMessage>,
        temperature: Float? = 0.0f,
        maxAttempts: Int = 3,
    ): JsonObject {
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                val chunk =
                    generateTextWithRetry(
                        providerSetting = providerSetting,
                        model = model,
                        messages = messages,
                        temperature = temperature,
                        reasoningLevel = ReasoningLevel.OFF,
                        maxAttempts = 2,
                    )
                val raw =
                    chunk.choices
                        .firstOrNull()
                        ?.message
                        ?.parts
                        ?.filterIsInstance<UIMessagePart.Text>()
                        ?.joinToString("\n") { it.text }
                        .orEmpty()
                val extracted = extractJsonPayload(raw)
                return json.parseToJsonElement(extracted).jsonObject
            } catch (t: Throwable) {
                lastError = t
                val classified = LlmErrorClassifier.classify(t)
                if (classified.kind == LlmFailureKind.CANCELLED || attempt >= maxAttempts) {
                    break
                }
                delay(300L * attempt)
            }
        }
        throw lastError ?: IllegalStateException("Failed to generate valid JSON object")
    }

    companion object {
        internal fun extractJsonPayload(raw: String): String {
            val trimmed = raw.trim()
            val fenced =
                Regex("""```(?:json)?\s*\n([\s\S]*?)\n```""", RegexOption.IGNORE_CASE)
                    .find(trimmed)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()
            if (!fenced.isNullOrBlank()) return fenced
            val firstBrace = trimmed.indexOf('{')
            val lastBrace = trimmed.lastIndexOf('}')
            if (firstBrace in 0 until lastBrace) {
                return trimmed.substring(firstBrace, lastBrace + 1)
            }
            return trimmed
        }
    }
}
