@file:OptIn(ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers.openai

import android.util.Log
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageAnnotation
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.encodeBase64
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import dev.algospider.agent.llm.providers.mergeCustomBody
import dev.algospider.agent.llm.providers.providers.PartGroup
import dev.algospider.agent.llm.providers.providers.groupPartsByToolBoundary
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.toHeaders
import dev.algospider.agent.llm.streaming.KeyRoulette
import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.configureReferHeaders
import dev.algospider.agent.llm.streaming.json
import dev.algospider.agent.llm.streaming.jsonArrayOrNull
import dev.algospider.agent.llm.streaming.jsonObjectOrNull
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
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
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

private const val TAG = "ChatCompletionsAPI"

class ChatCompletionsAPI(private val client: OkHttpClient, private val keyRoulette: KeyRoulette) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk =
        withContext(Dispatchers.IO) {
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
            val apiKey = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            var lastErrorMsg = "Unknown request failure"

            for (compatLevel in 0..2) {
                val requestBody =
                    buildChatCompletionRequest(
                        messages = messages,
                        params = params,
                        providerSetting = providerSetting,
                        stream = false,
                        compatStripLevel = compatLevel,
                    )
                val reqBuilder =
                    Request.Builder()
                        .url("$normalizedBaseUrl${providerSetting.chatCompletionsPath}")
                        .headers(params.customHeaders.toHeaders())
                        .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                        .configureReferHeaders(normalizedBaseUrl)
                if (apiKey.isNotBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer $apiKey")
                }
                val request = reqBuilder.build()

                Log.i(TAG, "generateText(compat=$compatLevel): ${json.encodeToString(requestBody)}")

                val response = client.newCall(request).await()
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    lastErrorMsg = "HTTP ${response.code} ${bodyStr.take(360)}".trim()
                    if (compatLevel < 2 && response.code in listOf(400, 422) && shouldRetryWithCompatStrip(bodyStr)) {
                        continue
                    }
                    throw Exception("Failed to get response: $lastErrorMsg")
                }

                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
                val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
                val choice = bodyJson["choices"]?.jsonArray?.getOrNull(0)?.jsonObjectOrNull ?: error("choices is null")

                val message = choice["message"]?.jsonObjectOrNull ?: throw Exception("message is null")
                val finishReason = choice["finish_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val usage = parseTokenUsage(bodyJson["usage"] as? JsonObject)

                return@withContext MessageChunk(
                    id = id,
                    model = model,
                    choices =
                        listOf(
                            UIMessageChoice(
                                index = 0,
                                delta = null,
                                message = parseMessage(message),
                                finishReason = finishReason,
                            )
                        ),
                    usage = usage,
                )
            }
            throw Exception("Failed to get response: $lastErrorMsg")
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> = callbackFlow {
        val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
        val apiKey = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
        val factory = EventSources.createFactory(client)
        var activeEventSource: EventSource? = null
        var emittedAnyChunk = false

        fun startAttempt(compatLevel: Int) {
            val requestBody =
                buildChatCompletionRequest(
                    messages = messages,
                    params = params,
                    providerSetting = providerSetting,
                    stream = true,
                    compatStripLevel = compatLevel,
                )
            val reqBuilder =
                Request.Builder()
                    .url("$normalizedBaseUrl${providerSetting.chatCompletionsPath}")
                    .headers(params.customHeaders.toHeaders())
                    .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                    .addHeader("Content-Type", "application/json")
                    .configureReferHeaders(normalizedBaseUrl)
            if (apiKey.isNotBlank()) {
                reqBuilder.addHeader("Authorization", "Bearer $apiKey")
            }
            val request = reqBuilder.build()
            Log.i(TAG, "streamText(compat=$compatLevel): ${json.encodeToString(requestBody)}")

            val listener =
                object : EventSourceListener() {
                    override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                        if (data.trim() == "[DONE]") {
                            close()
                            return
                        }
                        data
                            .trim()
                            .split("\n")
                            .filter { it.isNotBlank() }
                            .forEach { rawLine ->
                                val cleanJson = rawLine.removePrefix("data:").trim()
                                if (cleanJson.isEmpty() || cleanJson == "[DONE]") return@forEach
                                val root =
                                    runCatching { json.parseToJsonElement(cleanJson).jsonObjectOrNull }.getOrNull()
                                        ?: return@forEach
                                if (root["error"] != null) {
                                    val streamErr = root["error"]!!.parseErrorDetail()
                                    val msg = streamErr.message.orEmpty()
                                    if (!emittedAnyChunk && compatLevel < 2 && shouldRetryWithCompatStrip(msg)) {
                                        runCatching { eventSource.cancel() }
                                        startAttempt(compatLevel + 1)
                                        return
                                    }
                                    close(streamErr)
                                    return
                                }
                                val chunkId = root["id"]?.jsonPrimitive?.contentOrNull ?: ""
                                val model = root["model"]?.jsonPrimitive?.contentOrNull ?: ""
                                val choices = root["choices"]?.jsonArrayOrNull ?: JsonArray(emptyList())
                                val choiceList = buildList {
                                    if (choices.isNotEmpty()) {
                                        val choice = choices[0].jsonObjectOrNull ?: return@buildList
                                        val message =
                                            choice["delta"]?.jsonObjectOrNull ?: choice["message"]?.jsonObjectOrNull
                                        val finishReason =
                                            choice["finish_reason"]?.jsonPrimitive?.contentOrNull
                                                ?: if (message == null) null else "unknown"
                                        if (message != null || finishReason != null) {
                                            add(
                                                UIMessageChoice(
                                                    index = 0,
                                                    delta =
                                                        if (message != null) parseMessage(message)
                                                        else
                                                            UIMessage(
                                                                role = MessageRole.ASSISTANT,
                                                                parts = emptyList(),
                                                            ),
                                                    message = null,
                                                    finishReason = finishReason,
                                                )
                                            )
                                        }
                                    }
                                }
                                val usage = parseTokenUsage(root["usage"] as? JsonObject)
                                if (choiceList.isNotEmpty() || usage != null) {
                                    emittedAnyChunk = true
                                    trySend(
                                        MessageChunk(id = chunkId, model = model, choices = choiceList, usage = usage)
                                    )
                                }
                            }
                    }

                    override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                        val failure = dev.algospider.agent.llm.streaming.parseSseFailure(response, t)
                        val msg = failure.message.orEmpty()
                        Log.w(TAG, "onFailure(compat=$compatLevel): $msg")
                        if (
                            !emittedAnyChunk &&
                                compatLevel < 2 &&
                                response?.code in listOf(400, 422) &&
                                shouldRetryWithCompatStrip(msg)
                        ) {
                            runCatching { eventSource.cancel() }
                            startAttempt(compatLevel + 1)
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

        awaitClose { activeEventSource?.cancel() }
    }

    private fun shouldRetryWithCompatStrip(errorText: String): Boolean {
        val low = errorText.lowercase()
        return low.contains("extra inputs are not permitted") ||
            low.contains("unrecognized") ||
            low.contains("unknown") ||
            low.contains("unsupported") ||
            low.contains("not supported") ||
            low.contains("reasoning") ||
            low.contains("thinking") ||
            low.contains("chat_template") ||
            low.contains("stream_options") ||
            low.contains("include_usage") ||
            low.contains("temperature") ||
            low.contains("top_p") ||
            low.contains("invalid")
    }

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
        compatStripLevel: Int = 0,
    ): JsonObject {
        val host =
            ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
                .toHttpUrlOrNull()
                ?.host
                ?.lowercase()
                .orEmpty()
        val replayReasoning =
            compatStripLevel == 0 && providerSetting.includeHistoryReasoning && host in REASONING_CONTENT_REPLAY_HOSTS

        return buildJsonObject {
                put("model", params.model.modelId)
                put(
                    "messages",
                    buildMessages(
                        messages,
                        includeHistoryReasoning = replayReasoning,
                        includeGoogleExtraContent = host.contains("generativelanguage.googleapis.com"),
                    ),
                )

                if (compatStripLevel < 2 && isModelAllowTemperature(params.model)) {
                    if (params.temperature != null) put("temperature", params.temperature)
                    if (params.topP != null) put("top_p", params.topP)
                }
                if (params.maxTokens != null) put("max_tokens", params.maxTokens)

                put("stream", stream)
                if (stream && compatStripLevel == 0 && host != "api.mistral.ai") {
                    put("stream_options", buildJsonObject { put("include_usage", true) })
                }

                if (host == "openrouter.ai" && params.model.outputModalities.contains(Modality.IMAGE)) {
                    put(
                        "modalities",
                        buildJsonArray {
                            add("image")
                            add("text")
                        },
                    )
                }

                if (compatStripLevel == 0 && params.model.abilities.contains(ModelAbility.REASONING)) {
                    val level = params.reasoningLevel
                    val lowId = params.model.modelId.lowercase()
                    when (host) {
                        "openrouter.ai" -> {
                            put(
                                "reasoning",
                                buildJsonObject {
                                    when (level) {
                                        ReasoningLevel.OFF -> put("effort", "none")
                                        ReasoningLevel.AUTO -> put("enabled", true)
                                        else -> put("effort", level.effort)
                                    }
                                },
                            )
                        }

                        "dashscope.aliyuncs.com" -> {
                            put("enable_thinking", level.isEnabled)
                            if (level != ReasoningLevel.AUTO) put("thinking_budget", level.budgetTokens)
                        }

                        "ark.cn-beijing.volces.com",
                        "open.bigmodel.cn",
                        "api.moonshot.cn" -> {
                            put(
                                "thinking",
                                buildJsonObject { put("type", if (!level.isEnabled) "disabled" else "enabled") },
                            )
                        }

                        "chat.intern-ai.org.cn" -> put("thinking_mode", level.isEnabled)

                        "api.siliconflow.cn" -> {
                            if (params.model.modelId in SILICONFLOW_THINKING_MODELS) {
                                put("enable_thinking", level.isEnabled)
                            }
                        }

                        "api.deepseek.com" -> {
                            put(
                                "thinking",
                                buildJsonObject { put("type", if (!level.isEnabled) "disabled" else "enabled") },
                            )
                            if (level.isEnabled && level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", level.effort)
                            }
                        }

                        "integrate.api.nvidia.com" -> {
                            when {
                                "deepseek-v4" in lowId || "gpt-oss" in lowId -> {
                                    val effort =
                                        when (level) {
                                            ReasoningLevel.XHIGH -> "high"
                                            ReasoningLevel.AUTO -> "medium"
                                            ReasoningLevel.OFF -> "low"
                                            else -> level.effort
                                        }
                                    put("reasoning_effort", effort)
                                }
                                "nemotron-3" in lowId || "qwen3" in lowId || "qwq" in lowId -> {
                                    putJsonObject("chat_template_kwargs") { put("enable_thinking", level.isEnabled) }
                                }
                                "kimi-k2" in lowId -> {
                                    putJsonObject("chat_template_kwargs") { put("thinking", level.isEnabled) }
                                }
                            }
                        }

                        "api.openai.com",
                        "models.inference.ai.azure.com" -> {
                            if (
                                ModelRegistry.OPENAI_O_MODELS.match(params.model.modelId) ||
                                    ModelRegistry.GPT_5.match(params.model.modelId)
                            ) {
                                val effort = if (level == ReasoningLevel.AUTO) "medium" else level.effort
                                if (effort != "none") put("reasoning_effort", effort)
                            }
                        }

                        else -> Unit
                    }
                }

                if (params.tools.isNotEmpty()) {
                    putJsonArray("tools") {
                        params.tools.forEach { tool ->
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", tool.name)
                                            put("description", tool.description)
                                            put("parameters", json.encodeToJsonElement(tool.parameters()))
                                        },
                                    )
                                }
                            )
                        }
                    }
                }
            }
            .mergeCustomBody(params.customBody)
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        includeGoogleExtraContent: Boolean = false,
    ) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() }

        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(
                    message,
                    includeReasoning = includeHistoryReasoning,
                    includeGoogleExtraContent = includeGoogleExtraContent,
                )
            } else {
                addNonAssistantMessage(message)
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(
        message: UIMessage,
        includeReasoning: Boolean,
        includeGoogleExtraContent: Boolean,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                            contentParts = contentBuffer,
                            tools = group.tools,
                            reasoningPart = reasoningPart,
                            includeGoogleExtraContent = includeGoogleExtraContent,
                        )
                        ?.let { assistantMessage -> add(assistantMessage) }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息
                    group.tools.forEach { tool ->
                        add(
                            buildJsonObject {
                                put("role", "tool")
                                put("name", tool.toolName)
                                put("tool_call_id", tool.toolCallId)
                                put(
                                    "content",
                                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text },
                                )
                            }
                        )
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                    contentParts = contentBuffer,
                    tools = emptyList(),
                    reasoningPart = reasoningPart,
                    includeGoogleExtraContent = includeGoogleExtraContent,
                )
                ?.let { assistantMessage -> add(assistantMessage) }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?,
        includeGoogleExtraContent: Boolean = false,
    ): JsonObject? {
        val hasUsableContent =
            contentParts.any { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text.isNotBlank()
                    is UIMessagePart.Image -> part.url.isNotBlank()
                    else -> false
                }
            }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank()
        if (!hasUsableContent && !hasReasoning && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // reasoning_content
            if (hasReasoning) {
                put("reasoning_content", reasoningPart.reasoning)
            }

            // content
            if (contentParts.isEmpty()) {
                put("content", "")
            } else if (contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", part.text)
                                    }
                                )
                            }

                            is UIMessagePart.Image -> {
                                add(
                                    buildJsonObject {
                                        part
                                            .encodeBase64()
                                            .onSuccess { encodedImage ->
                                                put("type", "image_url")
                                                put("image_url", buildJsonObject { put("url", encodedImage.base64) })
                                            }
                                            .onFailure {
                                                it.printStackTrace()
                                                put("type", "text")
                                                put("text", "")
                                            }
                                    }
                                )
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put(
                    "tool_calls",
                    buildJsonArray {
                        tools.forEach { tool ->
                            add(
                                buildJsonObject {
                                    put("id", tool.toolCallId)
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", tool.toolName)
                                            put("arguments", tool.input)
                                        },
                                    )
                                    if (includeGoogleExtraContent) {
                                        tool.metadata
                                            ?.get("thoughtSignature")
                                            ?.jsonPrimitiveOrNull
                                            ?.contentOrNull
                                            ?.let { sig ->
                                                putJsonObject("extra_content") {
                                                    putJsonObject("google") { put("thought_signature", sig) }
                                                }
                                            }
                                    }
                                }
                            )
                        }
                    },
                )
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(message: UIMessage) {
        add(
            buildJsonObject {
                put("role", JsonPrimitive(message.role.name.lowercase()))

                if (message.parts.isOnlyTextPart()) {
                    put("content", message.parts.filterIsInstance<UIMessagePart.Text>().first().text)
                } else {
                    putJsonArray("content") {
                        message.parts.forEach { part ->
                            when (part) {
                                is UIMessagePart.Text -> {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", part.text)
                                        }
                                    )
                                }

                                is UIMessagePart.Image -> {
                                    add(
                                        buildJsonObject {
                                            part
                                                .encodeBase64()
                                                .onSuccess { encodedImage ->
                                                    put("type", "image_url")
                                                    put(
                                                        "image_url",
                                                        buildJsonObject { put("url", encodedImage.base64) },
                                                    )
                                                }
                                                .onFailure {
                                                    it.printStackTrace()
                                                    put("type", "text")
                                                    put("text", "")
                                                }
                                        }
                                    )
                                }

                                else -> {}
                            }
                        }
                    }
                }
            }
        )
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.valueOf(jsonObject["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT")

        // 也许支持其他模态的输出content?
        val content = jsonObject["content"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
        val reasoning =
            jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
                ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
                ?: jsonObject["content"]
                    ?.takeIf { it is JsonArray }
                    ?.let { arr ->
                        // Mistral接口
                        // {"id":"","object":"chat.completion.chunk","created":1772351733,"model":"magistral-medium-2509","choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]},"finish_reason":null}]}
                        arr.jsonArrayOrNull
                            ?.getOrNull(0)
                            ?.jsonObject
                            ?.get("thinking")
                            ?.jsonArrayOrNull
                            ?.getOrNull(0)
                            ?.jsonObjectOrNull
                            ?.get("text")
                            ?.jsonPrimitiveOrNull
                            ?.contentOrNull
                    }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts =
                buildList {
                    if (!reasoning.isNullOrEmpty()) {
                        add(
                            UIMessagePart.Reasoning(
                                reasoning = reasoning,
                                createdAt = Clock.System.now(),
                                finishedAt = null,
                            )
                        )
                    }
                    toolCalls.forEach { toolCalls ->
                        val callObj = toolCalls.jsonObject
                        val type = callObj["type"]?.jsonPrimitive?.contentOrNull
                        if (!type.isNullOrEmpty() && type != "function") error("tool call type not supported: $type")
                        val streamIndex = callObj["index"]?.jsonPrimitive?.intOrNull
                        val toolCallId = callObj["id"]?.jsonPrimitive?.contentOrNull
                        val toolName = callObj["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                        val argEl = callObj["function"]?.jsonObject?.get("arguments")
                        val arguments =
                            when (argEl) {
                                is JsonPrimitive -> argEl.contentOrNull ?: ""
                                is JsonObject -> argEl.toString()
                                else -> ""
                            }
                        val thoughtSig =
                            callObj["extra_content"]
                                ?.jsonObjectOrNull
                                ?.get("google")
                                ?.jsonObjectOrNull
                                ?.get("thought_signature")
                                ?.jsonPrimitiveOrNull
                                ?.contentOrNull
                        val toolMeta =
                            if (streamIndex != null || thoughtSig != null) {
                                buildJsonObject {
                                    if (streamIndex != null) put("streamIndex", streamIndex)
                                    if (thoughtSig != null) put("thoughtSignature", thoughtSig)
                                }
                            } else {
                                null
                            }
                        add(
                            UIMessagePart.Tool(
                                toolCallId = toolCallId ?: "",
                                toolName = toolName ?: "",
                                input = arguments,
                                output = emptyList(),
                                metadata = toolMeta,
                            )
                        )
                    }
                    if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                    images.forEach { image ->
                        val imageObject = image.jsonObjectOrNull ?: return@forEach
                        val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        if (type != "image_url") return@forEach
                        val url =
                            imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull
                                ?: return@forEach
                        require(url.startsWith("data:image")) { "Only data uri is supported" }
                        add(UIMessagePart.Image(url.substringAfter("data:image/png;base64,")))
                    }
                },
            annotations =
                parseAnnotations(jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(emptyList())),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.map { element ->
            val type = element.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: error("type is null")
            when (type) {
                "url_citation" -> {
                    UIMessageAnnotation.UrlCitation(
                        title =
                            element.jsonObject["url_citation"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                                ?: "",
                        url =
                            element.jsonObject["url_citation"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                                ?: "",
                    )
                }

                else -> error("unknown annotation type: $type")
            }
        }
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        return TokenUsage(
            promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens =
                jsonObject["prompt_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
                    ?: 0,
        )
    }

    private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
        val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }

    companion object {
        private val REASONING_CONTENT_REPLAY_HOSTS =
            setOf("api.deepseek.com", "api.moonshot.cn", "open.bigmodel.cn", "api.siliconflow.cn")

        private val SILICONFLOW_THINKING_MODELS =
            setOf(
                "Pro/moonshotai/Kimi-K2.5",
                "Pro/zai-org/GLM-5",
                "Pro/zai-org/GLM-5.1",
                "Pro/zai-org/GLM-4.7",
                "deepseek-ai/DeepSeek-V3.2",
                "Pro/deepseek-ai/DeepSeek-V3.2",
                "Qwen/Qwen3.5-397B-A17B",
                "Qwen/Qwen3.5-122B-A10B",
                "Qwen/Qwen3.5-35B-A3B",
                "Qwen/Qwen3.5-27B",
                "Qwen/Qwen3.5-9B",
                "Qwen/Qwen3.5-4B",
                "zai-org/GLM-4.6",
                "Qwen/Qwen3-8B",
                "Qwen/Qwen3-14B",
                "Qwen/Qwen3-32B",
                "Qwen/Qwen3-30B-A3B",
                "tencent/Hunyuan-A13B-Instruct",
                "zai-org/GLM-4.5V",
                "deepseek-ai/DeepSeek-V3.1-Terminus",
                "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                "deepseek-ai/DeepSeek-V4-Flash",
                "Pro/deepseek-ai/DeepSeek-V4-Flash",
                "deepseek-ai/DeepSeek-V4-Pro",
                "Pro/deepseek-ai/DeepSeek-V4-Pro",
            )
    }
}
