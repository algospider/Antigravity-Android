@file:OptIn(ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers

import android.content.Context
import android.util.Log
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.encodeBase64
import dev.algospider.agent.llm.providers.ClaudePromptCacheTtl
import dev.algospider.agent.llm.providers.ImageGenerationParams
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import dev.algospider.agent.llm.providers.mergeCustomBody
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.toHeaders
import dev.algospider.agent.llm.streaming.KeyRoulette
import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.configureReferHeaders
import dev.algospider.agent.llm.streaming.json
import dev.algospider.agent.llm.streaming.jsonPrimitiveOrNull
import dev.algospider.agent.llm.streaming.parseErrorDetail
import kotlin.uuid.ExperimentalUuidApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

private const val TAG = "ClaudeProvider"
private const val ANTHROPIC_VERSION = "2023-06-01"

class ClaudeProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Claude> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    override suspend fun listModels(providerSetting: ProviderSetting.Claude): List<Model> =
        withContext(Dispatchers.IO) {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            if (key.isBlank()) error("Anthropic API key is empty")
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeClaudeBaseUrl(providerSetting.baseUrl)
            val candidates = ProviderUrlNormalizer.buildClaudeModelListCandidateUrls(providerSetting.baseUrl)
            if (candidates.isEmpty()) error("Base URL is empty")

            var firstError: String? = null
            var hadSuccessfulResponse = false

            for (candidateUrl in candidates) {
                val request =
                    Request.Builder()
                        .url(candidateUrl)
                        .addHeader("x-api-key", key)
                        .addHeader("anthropic-version", ANTHROPIC_VERSION)
                        .configureReferHeaders(normalizedBaseUrl)
                        .get()
                        .build()

                val response =
                    runCatching { client.newCall(request).await() }
                        .getOrElse { err ->
                            if (firstError == null) firstError = err.message ?: err.javaClass.simpleName
                            continue
                        }

                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    if (firstError == null) {
                        firstError = "HTTP ${response.code} ${bodyStr.take(240)}".trim()
                    }
                    continue
                }

                hadSuccessfulResponse = true
                val parsed =
                    runCatching {
                            val root = json.parseToJsonElement(bodyStr)
                            ProviderUrlNormalizer.parseOpenAiOrOllamaModels(root)
                        }
                        .getOrDefault(emptyList())

                if (parsed.isNotEmpty()) {
                    return@withContext parsed.map { (id, displayName) ->
                        Model(
                            modelId = id,
                            displayName = displayName,
                            abilities = ModelRegistry.MODEL_ABILITIES.getData(id).ifEmpty { listOf(ModelAbility.TOOL) },
                        )
                    }
                }
            }

            if (hadSuccessfulResponse && firstError == null) {
                emptyList()
            } else {
                error("Failed to get models: ${firstError ?: "no model entries returned"}")
            }
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): ImageGenerationResult {
        error("Claude provider does not support image generation")
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk =
        withContext(Dispatchers.IO) {
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeClaudeBaseUrl(providerSetting.baseUrl)
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            var lastErrorMsg = "Unknown Claude error"
            for (compatLevel in 0..1) {
                val requestBody = buildMessageRequest(providerSetting, messages, params, compatStripLevel = compatLevel)
                val request =
                    Request.Builder()
                        .url("$normalizedBaseUrl/messages")
                        .headers(params.customHeaders.toHeaders())
                        .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                        .addHeader("x-api-key", key)
                        .addHeader("anthropic-version", ANTHROPIC_VERSION)
                        .configureReferHeaders(normalizedBaseUrl)
                        .build()

                Log.i(TAG, "generateText(compat=$compatLevel): ${json.encodeToString(requestBody)}")

                val response = client.newCall(request).await()
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    lastErrorMsg = "Failed to get response: ${response.code} $bodyStr"
                    if (compatLevel == 0 && response.code in listOf(400, 422)) {
                        continue
                    }
                    throw Exception(lastErrorMsg)
                }

                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

                val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
                val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
                val content = bodyJson["content"]?.jsonArray ?: JsonArray(emptyList())
                val stopReason = bodyJson["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val usage = parseTokenUsage(bodyJson)

                return@withContext MessageChunk(
                    id = id,
                    model = model,
                    choices =
                        listOf(
                            UIMessageChoice(
                                index = 0,
                                delta = null,
                                message = parseMessage(content),
                                finishReason = stopReason,
                            )
                        ),
                    usage = usage,
                )
            }
            throw Exception(lastErrorMsg)
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> = callbackFlow {
        val normalizedBaseUrl = ProviderUrlNormalizer.normalizeClaudeBaseUrl(providerSetting.baseUrl)
        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
        val factory = EventSources.createFactory(client)
        var activeEventSource: EventSource? = null
        var emittedAnyChunk = false

        fun startAttempt(compatLevel: Int) {
            val requestBody =
                buildMessageRequest(providerSetting, messages, params, stream = true, compatStripLevel = compatLevel)
            val request =
                Request.Builder()
                    .url("$normalizedBaseUrl/messages")
                    .headers(params.customHeaders.toHeaders())
                    .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                    .addHeader("x-api-key", key)
                    .addHeader("anthropic-version", ANTHROPIC_VERSION)
                    .addHeader("Content-Type", "application/json")
                    .configureReferHeaders(normalizedBaseUrl)
                    .build()

            Log.i(TAG, "streamText(compat=$compatLevel): ${json.encodeToString(requestBody)}")

            val listener =
                object : EventSourceListener() {
                    override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                        Log.d(TAG, "onEvent: type=$type, data=$data")
                        if (data == "[DONE]") {
                            return
                        }

                        if (type == "error") {
                            val eventData = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
                            val error =
                                eventData?.get("error")?.parseErrorDetail()
                                    ?: RuntimeException("Claude SSE error: $data")
                            if (!emittedAnyChunk && compatLevel == 0) {
                                runCatching { eventSource.cancel() }
                                startAttempt(1)
                                return
                            }
                            close(error)
                            return
                        }

                        val dataJson = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
                        val blockIndex = dataJson["index"]?.jsonPrimitive?.intOrNull
                        val deltaObj = dataJson["delta"]?.jsonObject
                        val stopReason = deltaObj?.get("stop_reason")?.jsonPrimitive?.contentOrNull
                        val deltaMessage =
                            parseMessage(
                                buildJsonArray {
                                    val contentBlockObj = dataJson["content_block"]?.jsonObject
                                    if (contentBlockObj != null) {
                                        add(contentBlockObj)
                                    }
                                    if (deltaObj != null) {
                                        add(deltaObj)
                                    }
                                },
                                streamIndex = blockIndex,
                            )
                        val tokenUsage = parseTokenUsage(dataJson)
                        val messageChunk =
                            MessageChunk(
                                id = id ?: "",
                                model = "",
                                choices =
                                    listOf(
                                        UIMessageChoice(
                                            index = 0,
                                            delta = deltaMessage,
                                            message = null,
                                            finishReason = stopReason,
                                        )
                                    ),
                                usage = tokenUsage,
                            )

                        if (deltaMessage.parts.isNotEmpty() || stopReason != null || tokenUsage != null) {
                            emittedAnyChunk = true
                        }
                        trySend(messageChunk)

                        if (type == "message_stop") {
                            Log.d(TAG, "Stream ended")
                            close()
                        }
                    }

                    override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                        val failure = dev.algospider.agent.llm.streaming.parseSseFailure(response, t)
                        Log.e(TAG, "onFailure(compat=$compatLevel): ${failure.message}")
                        if (!emittedAnyChunk && compatLevel == 0 && response?.code in listOf(400, 422)) {
                            runCatching { eventSource.cancel() }
                            startAttempt(1)
                            return
                        }
                        close(failure)
                    }

                    override fun onClosed(eventSource: EventSource) {
                        close()
                    }
                }
            activeEventSource = factory.newEventSource(request, listener)
        }

        startAttempt(0)

        awaitClose {
            Log.d(TAG, "Closing eventSource")
            activeEventSource?.cancel()
        }
    }

    private fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false,
        compatStripLevel: Int = 0,
    ): JsonObject {
        val useCaching = providerSetting.promptCaching && compatStripLevel == 0
        return buildJsonObject {
                put("model", params.model.modelId)
                put("messages", buildMessages(messages, useCaching, providerSetting.promptCacheTtl))
                put("max_tokens", params.maxTokens ?: 64_000)

                // 顶层 cache_control: 让 Anthropic 自动管理缓存断点
                if (useCaching) {
                    put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                }

                if (params.temperature != null && (!params.reasoningLevel.isEnabled || compatStripLevel > 0))
                    put("temperature", params.temperature)
                if (params.topP != null && compatStripLevel == 0) put("top_p", params.topP)

                put("stream", stream)

                // system prompt
                val systemMessage = messages.firstOrNull { it.role == MessageRole.SYSTEM }
                val systemTextParts = systemMessage?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
                if (systemTextParts.isNotEmpty()) {
                    put(
                        "system",
                        buildJsonArray {
                            systemTextParts.forEachIndexed { index, part ->
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", part.text)
                                        if (useCaching && index == systemTextParts.lastIndex) {
                                            put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                                        }
                                    }
                                )
                            }
                        },
                    )
                }

                // 处理 thinking
                // Anthropic 新 API: adaptive 模式 + output_config.effort 控制强度
                // 旧的 type=enabled + budget_tokens 在 Opus 4.7+ 上已不支持
                if (compatStripLevel == 0 && params.model.abilities.contains(ModelAbility.REASONING)) {
                    when (params.reasoningLevel) {
                        ReasoningLevel.OFF -> {
                            put("thinking", buildJsonObject { put("type", "disabled") })
                        }

                        ReasoningLevel.AUTO -> {
                            put(
                                "thinking",
                                buildJsonObject {
                                    put("type", "adaptive")
                                    put("display", "summarized")
                                },
                            )
                        }

                        else -> {
                            put(
                                "thinking",
                                buildJsonObject {
                                    put("type", "adaptive")
                                    put("display", "summarized")
                                },
                            )
                            put("output_config", buildJsonObject { put("effort", params.reasoningLevel.effort) })
                        }
                    }
                }

                // 处理工具
                if (params.tools.isNotEmpty()) {
                    putJsonArray("tools") {
                        params.tools.forEachIndexed { index, tool ->
                            add(
                                buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("input_schema", json.encodeToJsonElement(tool.parameters()))
                                    if (useCaching && index == params.tools.lastIndex) {
                                        put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                                    }
                                }
                            )
                        }
                    }
                }
            }
            .mergeCustomBody(params.customBody)
    }

    private fun cacheControlEphemeral(promptCacheTtl: ClaudePromptCacheTtl) = buildJsonObject {
        put("type", "ephemeral")
        promptCacheTtl.apiValue?.let { put("ttl", it) }
    }

    private fun buildMessages(messages: List<UIMessage>, promptCaching: Boolean, promptCacheTtl: ClaudePromptCacheTtl) =
        buildJsonArray {
                messages
                    .filter { it.isValidToUpload() && it.role != MessageRole.SYSTEM }
                    .forEach { message ->
                        if (message.role == MessageRole.ASSISTANT) {
                            addAssistantMessage(message)
                        } else {
                            addUserMessage(message)
                        }
                    }
            }
            .let { messagesArray ->
                if (!promptCaching) return@let messagesArray
                insertMessagesCacheControl(messagesArray, promptCacheTtl)
            }

    /** 在倒数第二条非 tool_result 的 user message 的最后一个 content block 上插入 cache_control */
    private fun insertMessagesCacheControl(messages: JsonArray, promptCacheTtl: ClaudePromptCacheTtl): JsonArray {
        // 找出所有非 tool_result 的 user message 的索引
        val realUserIndices =
            messages.mapIndexedNotNull { index, msg ->
                val obj = msg.jsonObject
                if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                    val content = obj["content"]?.jsonArray
                    val isToolResult =
                        content?.any { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result" } == true
                    if (!isToolResult) index else null
                } else null
            }

        // 取倒数第二条
        val targetIndex =
            if (realUserIndices.size >= 2) {
                realUserIndices[realUserIndices.size - 2]
            } else return messages

        // 在目标 message 的最后一个 content block 上添加 cache_control
        return JsonArray(
            messages.mapIndexed { index, msg ->
                if (index == targetIndex) {
                    val obj = msg.jsonObject
                    val content = obj["content"]?.jsonArray ?: return@mapIndexed msg
                    val newContent =
                        JsonArray(
                            content.mapIndexed { contentIndex, block ->
                                if (contentIndex == content.lastIndex) {
                                    JsonObject(
                                        block.jsonObject +
                                            mapOf("cache_control" to cacheControlEphemeral(promptCacheTtl))
                                    )
                                } else block
                            }
                        )
                    JsonObject(obj + mapOf("content" to newContent))
                } else msg
            }
        )
    }

    private fun JsonArrayBuilder.addAssistantMessage(message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.mapNotNull { it.toContentBlock() }.forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 tool_use 到内容缓冲
                    group.tools.forEach { contentBuffer.add(it.toToolUseBlock()) }

                    // 输出 assistant 消息
                    add(
                        buildJsonObject {
                            put("role", "assistant")
                            putJsonArray("content") { contentBuffer.forEach { add(it) } }
                        }
                    )
                    contentBuffer.clear()

                    // 紧跟 tool_result
                    add(
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("content") { group.tools.forEach { add(it.toToolResultBlock()) } }
                        }
                    )
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") { contentBuffer.forEach { add(it) } }
                }
            )
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        add(
            buildJsonObject {
                put("role", message.role.name.lowercase())
                putJsonArray("content") { message.parts.mapNotNull { it.toContentBlock() }.forEach { add(it) } }
            }
        )
    }

    private fun UIMessagePart.toContentBlock(): JsonObject? =
        when (this) {
            is UIMessagePart.Text ->
                buildJsonObject {
                    put("type", "text")
                    put("text", text)
                }

            is UIMessagePart.Image ->
                buildJsonObject {
                    encodeBase64(withPrefix = false)
                        .onSuccess { encoded ->
                            put("type", "image")
                            put(
                                "source",
                                buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", encoded.mimeType)
                                    put("data", encoded.base64)
                                },
                            )
                        }
                        .onFailure {
                            Log.w(TAG, "encode image failed: $url", it)
                            put("type", "text")
                            put("text", "")
                        }
                }

            is UIMessagePart.Reasoning ->
                buildJsonObject {
                    put("type", "thinking")
                    put("thinking", reasoning)
                    metadata?.forEach { (key, value) -> put(key, value) }
                }

            else -> null
        }

    private fun UIMessagePart.Tool.toToolUseBlock() = buildJsonObject {
        put("type", "tool_use")
        put("id", toolCallId)
        put("name", toolName)
        put("input", inputAsJson())
    }

    private fun UIMessagePart.Tool.toToolResultBlock() = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", toolCallId)
        putJsonArray("content") { output.mapNotNull { it.toContentBlock() }.forEach { add(it) } }
    }

    private fun parseMessage(content: JsonArray, streamIndex: Int? = null): UIMessage {
        val parts = mutableListOf<UIMessagePart>()
        val idxMeta = streamIndex?.let { buildJsonObject { put("streamIndex", it) } }

        content.forEach { contentBlock ->
            val block = contentBlock.jsonObject
            val type = block["type"]?.jsonPrimitive?.contentOrNull

            when (type) {
                "text",
                "text_delta" -> {
                    val text = block["text"]?.jsonPrimitive?.contentOrNull ?: ""
                    if (text.isNotEmpty()) {
                        parts.add(UIMessagePart.Text(text))
                    }
                }

                "thinking",
                "thinking_delta",
                "signature_delta" -> {
                    val thinking = block["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                    val signature = block["signature"]?.jsonPrimitive?.contentOrNull
                    if (thinking.isNotEmpty() || signature != null) {
                        val reasoning =
                            UIMessagePart.Reasoning(
                                reasoning = thinking,
                                createdAt = Clock.System.now(),
                                finishedAt = null,
                            )
                        if (signature != null) {
                            reasoning.metadata = buildJsonObject { put("signature", signature) }
                        }
                        parts.add(reasoning)
                    }
                }

                "redacted_thinking" -> {
                    val data = block["data"]?.jsonPrimitiveOrNull?.contentOrNull
                    println(data)
                }

                "tool_use" -> {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val name = block["name"]?.jsonPrimitive?.contentOrNull ?: ""
                    val input = block["input"]?.jsonObject ?: JsonObject(emptyMap())
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = id,
                            toolName = name,
                            input = if (input.isEmpty()) "" else json.encodeToString(input),
                            output = emptyList(),
                            metadata = idxMeta,
                        )
                    )
                }

                "input_json_delta" -> {
                    val input = block["partial_json"]?.jsonPrimitive?.contentOrNull ?: ""
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = "",
                            toolName = "",
                            input = input,
                            output = emptyList(),
                            metadata = idxMeta,
                        )
                    )
                }
            }
        }

        return UIMessage(role = MessageRole.ASSISTANT, parts = parts)
    }

    private fun parseTokenUsage(bodyJson: JsonObject?): TokenUsage? {
        if (bodyJson == null) return null

        // 回退到标准 usage 字段
        val usageJson =
            bodyJson["usage"]?.jsonObject ?: bodyJson["message"]?.jsonObject?.get("usage")?.jsonObject ?: return null
        val inputTokens = usageJson["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val cachedInputTokens = usageJson["cache_read_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedCreationTokens = usageJson["cache_creation_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val completionTokens = usageJson["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val promptTokens = inputTokens + cachedInputTokens + cachedCreationTokens
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = promptTokens + completionTokens,
            cachedTokens = cachedInputTokens,
        )
    }
}
