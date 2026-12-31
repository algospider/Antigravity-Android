package dev.algospider.agent.llm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Prompt-caching placement helper:
 * 1. Enforces Anthropic's hard 4-slot explicit `cache_control` budget (system tail, last tool, penultimate stable turn,
 *    and tail user/tool-result checkpoint so multi-turn agent loops retain cache hits past turn 1).
 * 2. Computes stable OpenAI Responses `prompt_cache_key` affinity when supported by host.
 * 3. Documents Gemini implicit-cache constraints (Gemini 4+ rejects explicit `cachedContents`).
 */
object PromptCachePolicy {
    const val MAX_ANTHROPIC_BREAKPOINTS = 4

    data class AnthropicCachePlan(
        val systemWithCache: JsonArray,
        val toolsWithCache: JsonArray,
        val messagesWithCache: JsonArray,
        val usedBreakpoints: Int,
    )

    fun applyAnthropicBreakpoints(
        systemBlocks: JsonArray,
        toolDefinitions: JsonArray,
        messages: JsonArray,
        cacheControlEphemeral: JsonObject,
        reserveTopLevelSlot: Boolean = false,
    ): AnthropicCachePlan {
        var remaining = MAX_ANTHROPIC_BREAKPOINTS - if (reserveTopLevelSlot) 1 else 0

        // Slot 1: system prompt tail (most stable prefix).
        val newSystem =
            if (remaining > 0 && systemBlocks.isNotEmpty()) {
                remaining--
                attachCacheControlToLast(systemBlocks, cacheControlEphemeral)
            } else {
                systemBlocks
            }

        // Slot 2: last tool definition (tools prefix stays fixed across steps).
        val newTools =
            if (remaining > 0 && toolDefinitions.isNotEmpty()) {
                remaining--
                attachCacheControlToLast(toolDefinitions, cacheControlEphemeral)
            } else {
                toolDefinitions
            }

        // Slots 3 & 4: latest two user/tool-result checkpoints so multi-step loops advance the warm prefix window on
        // every step without burning more than MAX_ANTHROPIC_BREAKPOINTS slots.
        var newMessages = messages
        if (remaining > 0 && messages.isNotEmpty()) {
            val candidateUserIndices =
                messages.mapIndexedNotNull { idx, item ->
                    val obj = item as? JsonObject ?: return@mapIndexedNotNull null
                    val role = obj["role"]?.jsonPrimitive?.contentOrNull
                    val content = obj["content"] as? JsonArray
                    if (role == "user" && !content.isNullOrEmpty()) idx else null
                }
            val chosen = mutableListOf<Int>()
            val penultimateRealUser =
                candidateUserIndices.lastOrNull { idx ->
                    val content = (messages[idx] as? JsonObject)?.get("content")?.jsonArray
                    content?.any { (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "tool_result" } !=
                        true && idx != candidateUserIndices.lastOrNull()
                }
            if (penultimateRealUser != null && remaining > 0) {
                chosen.add(penultimateRealUser)
                remaining--
            }
            val latestUser = candidateUserIndices.lastOrNull()
            if (latestUser != null && latestUser !in chosen && remaining > 0) {
                chosen.add(latestUser)
                remaining--
            }
            if (chosen.isNotEmpty()) {
                val targetSet = chosen.toSet()
                newMessages =
                    JsonArray(
                        messages.mapIndexed { idx, el ->
                            if (idx !in targetSet) return@mapIndexed el
                            val msgObj = el as? JsonObject ?: return@mapIndexed el
                            val content = msgObj["content"] as? JsonArray ?: return@mapIndexed el
                            JsonObject(msgObj + ("content" to attachCacheControlToLast(content, cacheControlEphemeral)))
                        }
                    )
            }
        }

        val used = MAX_ANTHROPIC_BREAKPOINTS - remaining
        return AnthropicCachePlan(
            systemWithCache = newSystem,
            toolsWithCache = newTools,
            messagesWithCache = newMessages,
            usedBreakpoints = used,
        )
    }

    private fun attachCacheControlToLast(array: JsonArray, cacheControlEphemeral: JsonObject): JsonArray {
        if (array.isEmpty()) return array
        return JsonArray(
            array.mapIndexed { idx, element ->
                if (idx == array.lastIndex && element is JsonObject) {
                    JsonObject(element + ("cache_control" to cacheControlEphemeral))
                } else {
                    element
                }
            }
        )
    }

    fun supportsOpenAiPromptCacheKey(host: String): Boolean {
        val h = host.lowercase()
        return h == "api.openai.com" || h.endsWith(".openai.azure.com")
    }

    fun isGeminiExplicitCacheUnsupported(modelId: String): Boolean {
        val low = modelId.lowercase()
        return low.contains("gemini-4") || low.contains("argon")
    }
}
