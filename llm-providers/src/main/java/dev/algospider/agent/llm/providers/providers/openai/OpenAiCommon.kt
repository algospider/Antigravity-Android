@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers.openai

import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.encodeBase64
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.streaming.jsonObjectOrNull
import dev.algospider.agent.llm.streaming.jsonPrimitiveOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal object OpenAiCommon {
    fun isModelAllowTemperature(model: Model): Boolean {
        val low = model.modelId.lowercase()
        val isGpt5PlusReasoning = (low.contains("gpt-5") || low.contains("gpt-6")) && !low.contains("chat")
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) &&
            !ModelRegistry.GPT_5.match(model.modelId) &&
            !isGpt5PlusReasoning
    }

    fun isOnlyTextPart(parts: List<UIMessagePart>): Boolean {
        val gonnaSend = parts.count { it is UIMessagePart.Text || it is UIMessagePart.Image }
        val texts = parts.count { it is UIMessagePart.Text }
        return gonnaSend == texts && texts == 1
    }

    fun parseChatCompletionsUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        val promptDetails = jsonObject["prompt_tokens_details"]?.jsonObjectOrNull
        val completionDetails = jsonObject["completion_tokens_details"]?.jsonObjectOrNull
        val promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val completionTokens = jsonObject["completion_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens =
            (jsonObject["total_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0).coerceAtLeast(
                promptTokens + completionTokens
            )
        val cachedTokens = promptDetails?.get("cached_tokens")?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cacheWriteTokens =
            promptDetails?.get("cache_write_tokens")?.jsonPrimitiveOrNull?.intOrNull
                ?: promptDetails?.get("cache_creation_tokens")?.jsonPrimitiveOrNull?.intOrNull
                ?: 0
        val reasoningTokens = completionDetails?.get("reasoning_tokens")?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val costUsd = jsonObject["cost"]?.jsonPrimitiveOrNull?.contentOrNull?.toDoubleOrNull()
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = cachedTokens,
            totalTokens = totalTokens,
            cacheWriteTokens = cacheWriteTokens,
            reasoningTokens = reasoningTokens,
            costUsd = costUsd,
        )
    }

    fun parseResponsesUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        val inputDetails = jsonObject["input_tokens_details"]?.jsonObjectOrNull
        val outputDetails = jsonObject["output_tokens_details"]?.jsonObjectOrNull
        val promptTokens = jsonObject["input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val completionTokens = jsonObject["output_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens =
            (jsonObject["total_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0).coerceAtLeast(
                promptTokens + completionTokens
            )
        val cachedTokens = inputDetails?.get("cached_tokens")?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cacheWriteTokens =
            inputDetails?.get("cache_write_tokens")?.jsonPrimitiveOrNull?.intOrNull
                ?: inputDetails?.get("cache_creation_tokens")?.jsonPrimitiveOrNull?.intOrNull
                ?: 0
        val reasoningTokens = outputDetails?.get("reasoning_tokens")?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val costUsd = jsonObject["cost"]?.jsonPrimitiveOrNull?.contentOrNull?.toDoubleOrNull()
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = cachedTokens,
            totalTokens = totalTokens,
            cacheWriteTokens = cacheWriteTokens,
            reasoningTokens = reasoningTokens,
            costUsd = costUsd,
        )
    }

    fun buildChatToolOutputContent(output: List<UIMessagePart>): Any {
        val images = output.filterIsInstance<UIMessagePart.Image>()
        val texts = output.filterIsInstance<UIMessagePart.Text>()
        if (images.isEmpty()) {
            return texts.joinToString("\n") { it.text }
        }
        return JsonArray(
            buildList {
                if (texts.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", texts.joinToString("\n") { it.text })
                        }
                    )
                }
                images.forEach { img ->
                    img.encodeBase64().onSuccess { enc ->
                        add(
                            buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject { put("url", enc.base64) })
                            }
                        )
                    }
                }
            }
        )
    }
}
