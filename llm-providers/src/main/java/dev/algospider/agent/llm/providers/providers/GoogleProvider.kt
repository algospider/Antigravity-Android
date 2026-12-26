@file:OptIn(ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers

import android.content.Context
import android.util.Log
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.ImageAspectRatio
import dev.algospider.agent.llm.models.ImageGenerationItem
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageAnnotation
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.encodeBase64
import dev.algospider.agent.llm.providers.BuiltInTools
import dev.algospider.agent.llm.providers.ImageGenerationParams
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ModelType
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import dev.algospider.agent.llm.providers.mergeCustomBody
import dev.algospider.agent.llm.providers.providers.vertex.ServiceAccountTokenProvider
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.removeElements
import dev.algospider.agent.llm.providers.toHeaders
import dev.algospider.agent.llm.streaming.KeyRoulette
import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.configureReferHeaders
import dev.algospider.agent.llm.streaming.json
import dev.algospider.agent.llm.streaming.jsonPrimitiveOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.apache.commons.text.StringEscapeUtils

private const val TAG = "GoogleProvider"

class GoogleProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Google> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()
    private val serviceAccountTokenProvider by lazy { ServiceAccountTokenProvider(client) }

    private fun buildUrl(providerSetting: ProviderSetting.Google, path: String): HttpUrl {
        val normalizedBase = ProviderUrlNormalizer.normalizeGoogleBaseUrl(providerSetting.baseUrl)
        return if (!providerSetting.vertexAI) {
            "$normalizedBase/$path".toHttpUrl()
        } else if (providerSetting.useServiceAccount) {
            "https://aiplatform.googleapis.com/v1/projects/${providerSetting.projectId}/locations/${providerSetting.location}/$path"
                .toHttpUrl()
        } else {
            "https://aiplatform.googleapis.com/v1/$path".toHttpUrl()
        }
    }

    private suspend fun transformRequest(providerSetting: ProviderSetting.Google, request: Request): Request {
        return if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            val accessToken =
                serviceAccountTokenProvider.fetchAccessToken(
                    serviceAccountEmail = providerSetting.serviceAccountEmail.trim(),
                    privateKeyPem = StringEscapeUtils.unescapeJson(providerSetting.privateKey.trim()),
                )
            request.newBuilder().addHeader("Authorization", "Bearer $accessToken").build()
        } else {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            if (providerSetting.vertexAI) {
                request.newBuilder().url(request.url.newBuilder().addQueryParameter("key", key).build()).build()
            } else {
                request.newBuilder().addHeader("x-goog-api-key", key).build()
            }
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.Google): List<Model> =
        withContext(Dispatchers.IO) {
            if (!providerSetting.useServiceAccount) {
                val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
                if (key.isBlank()) error("Google API key is empty")
            }

            val collected = LinkedHashMap<String, Model>()
            var nextPageToken: String? = null
            var pageCount = 0

            do {
                pageCount += 1
                val query =
                    if (nextPageToken != null) {
                        "models?pageSize=100&pageToken=${java.net.URLEncoder.encode(nextPageToken, "UTF-8")}"
                    } else {
                        "models?pageSize=100"
                    }
                val url = buildUrl(providerSetting = providerSetting, path = query)
                val request =
                    transformRequest(
                        providerSetting = providerSetting,
                        request = Request.Builder().url(url).get().build(),
                    )
                val response = client.newCall(request).await()
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    error("Failed to get models: HTTP ${response.code} ${body.take(240)}".trim())
                }

                Log.d(TAG, "listModels page=$pageCount len=${body.length}")
                val bodyObject = json.parseToJsonElement(body).jsonObject
                val models = bodyObject["models"] as? JsonArray
                if (models != null) {
                    for (entry in models) {
                        val modelObject = entry as? JsonObject ?: continue
                        val rawName =
                            modelObject["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: modelObject["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: continue
                        val modelId = rawName.substringAfterLast("/")
                        val supportedGenerationMethods =
                            (modelObject["supportedGenerationMethods"] as? JsonArray)
                                ?.mapNotNull { method -> method.jsonPrimitive.contentOrNull }
                                .orEmpty()
                        if (
                            supportedGenerationMethods.isNotEmpty() &&
                                "generateContent" !in supportedGenerationMethods &&
                                "embedContent" !in supportedGenerationMethods
                        ) {
                            continue
                        }

                        val type =
                            if (
                                supportedGenerationMethods.isEmpty() || "generateContent" in supportedGenerationMethods
                            ) {
                                ModelType.CHAT
                            } else {
                                ModelType.EMBEDDING
                            }
                        val displayName =
                            modelObject["displayName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: modelId
                        val abilities =
                            if (type == ModelType.CHAT) {
                                ModelRegistry.MODEL_ABILITIES.getData(modelId).ifEmpty { listOf(ModelAbility.TOOL) }
                            } else {
                                emptyList()
                            }
                        collected.putIfAbsent(
                            modelId,
                            Model(modelId = modelId, displayName = displayName, type = type, abilities = abilities),
                        )
                    }
                } else {
                    for ((id, display) in ProviderUrlNormalizer.parseOpenAiOrOllamaModels(bodyObject)) {
                        val abilities = ModelRegistry.MODEL_ABILITIES.getData(id).ifEmpty { listOf(ModelAbility.TOOL) }
                        collected.putIfAbsent(
                            id,
                            Model(modelId = id, displayName = display, type = ModelType.CHAT, abilities = abilities),
                        )
                    }
                }

                nextPageToken = bodyObject["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            } while (nextPageToken != null && pageCount < 5)

            collected.values.toList()
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk =
        withContext(Dispatchers.IO) {
            var lastErr: String = "Unknown Google error"
            for (stripThinking in listOf(false, true)) {
                val requestBody = buildCompletionRequestBody(messages, params, stripThinking = stripThinking)

                val url =
                    buildUrl(
                        providerSetting = providerSetting,
                        path =
                            if (providerSetting.vertexAI) {
                                "publishers/google/models/${params.model.modelId}:generateContent"
                            } else {
                                "models/${params.model.modelId}:generateContent"
                            },
                    )

                val request =
                    transformRequest(
                        providerSetting = providerSetting,
                        request =
                            Request.Builder()
                                .url(url)
                                .headers(params.customHeaders.toHeaders())
                                .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                                .configureReferHeaders(providerSetting.baseUrl)
                                .build(),
                    )

                val response = client.newCall(request).await()
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    lastErr = "Failed to get response: ${response.code} $bodyStr"
                    if (!stripThinking && response.code == 400 && bodyStr.contains("thinking", ignoreCase = true)) {
                        continue
                    }
                    throw Exception(lastErr)
                }

                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

                val candidates = bodyJson["candidates"]!!.jsonArray
                val usage = bodyJson["usageMetadata"]?.jsonObject

                return@withContext MessageChunk(
                    id = Uuid.random().toString(),
                    model = params.model.modelId,
                    choices =
                        candidates.map { candidate ->
                            UIMessageChoice(
                                message = parseMessage(candidate.jsonObject),
                                index = 0,
                                finishReason = null,
                                delta = null,
                            )
                        },
                    usage = parseUsageMeta(usage),
                )
            }
            throw Exception(lastErr)
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> = callbackFlow {
        val factory = EventSources.createFactory(client)
        var activeEventSource: EventSource? = null
        var emittedAnyChunk = false

        suspend fun startAttempt(stripThinking: Boolean) {
            val requestBody = buildCompletionRequestBody(messages, params, stripThinking = stripThinking)

            val url =
                buildUrl(
                        providerSetting = providerSetting,
                        path =
                            if (providerSetting.vertexAI) {
                                "publishers/google/models/${params.model.modelId}:streamGenerateContent"
                            } else {
                                "models/${params.model.modelId}:streamGenerateContent"
                            },
                    )
                    .newBuilder()
                    .addQueryParameter("alt", "sse")
                    .build()

            val request =
                transformRequest(
                    providerSetting = providerSetting,
                    request =
                        Request.Builder()
                            .url(url)
                            .headers(params.customHeaders.toHeaders())
                            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                            .configureReferHeaders(providerSetting.baseUrl)
                            .build(),
                )

            Log.i(TAG, "streamText(stripThinking=$stripThinking): ${json.encodeToString(requestBody)}")

            val listener =
                object : EventSourceListener() {
                    override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                        Log.i(TAG, "onEvent: $data")

                        try {
                            val jsonData = json.parseToJsonElement(data).jsonObject
                            val reason =
                                jsonData["promptFeedback"]
                                    ?.jsonObject
                                    ?.get("blockReason")
                                    ?.jsonPrimitiveOrNull
                                    ?.contentOrNull
                            if (reason != null) {
                                close(RuntimeException("Prompt feedback: $reason"))
                                return
                            }
                            val candidates = jsonData["candidates"]?.jsonArray ?: return
                            if (candidates.isEmpty()) return
                            val usage = parseUsageMeta(jsonData["usageMetadata"] as? JsonObject)
                            val messageChunk =
                                MessageChunk(
                                    id = Uuid.random().toString(),
                                    model = params.model.modelId,
                                    choices =
                                        candidates.mapIndexed { index, candidate ->
                                            val candidateObj = candidate.jsonObject
                                            val content = candidateObj["content"]?.jsonObject
                                            val groundingMetadata = candidateObj["groundingMetadata"]?.jsonObject
                                            val finishReason =
                                                candidateObj["finishReason"]?.jsonPrimitive?.contentOrNull

                                            val message =
                                                content?.let {
                                                    parseMessage(
                                                        buildJsonObject {
                                                            put("role", JsonPrimitive("model"))
                                                            put("content", it)
                                                            groundingMetadata?.let { groundingMetadata ->
                                                                put("groundingMetadata", groundingMetadata)
                                                            }
                                                        }
                                                    )
                                                }

                                            UIMessageChoice(
                                                index = index,
                                                delta = message,
                                                message = null,
                                                finishReason = finishReason,
                                            )
                                        },
                                    usage = usage,
                                )

                            emittedAnyChunk = true
                            trySend(messageChunk)
                        } catch (e: Exception) {
                            e.printStackTrace()
                            println("[onEvent] 解析错误: $data")
                        }
                    }

                    override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                        val failure = dev.algospider.agent.llm.streaming.parseSseFailure(response, t)
                        println("[onFailure] ${failure.message}")
                        if (
                            !emittedAnyChunk &&
                                !stripThinking &&
                                response?.code == 400 &&
                                failure.message.orEmpty().contains("thinking", ignoreCase = true)
                        ) {
                            runCatching { eventSource.cancel() }
                            this@callbackFlow.launch { startAttempt(true) }
                            return
                        }
                        close(failure)
                    }

                    override fun onClosed(eventSource: EventSource) {
                        println("[awaitClose] 连接已关闭")
                        close()
                    }
                }

            activeEventSource = factory.newEventSource(request, listener)
        }

        startAttempt(false)

        awaitClose {
            println("[awaitClose] 关闭eventSource")
            activeEventSource?.cancel()
        }
    }

    private fun buildCompletionRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stripThinking: Boolean = false,
    ): JsonObject =
        buildJsonObject {
                // System message if available
                val systemMessage = messages.firstOrNull { it.role == MessageRole.SYSTEM }
                if (systemMessage != null && !params.model.outputModalities.contains(Modality.IMAGE)) {
                    put(
                        "systemInstruction",
                        buildJsonObject {
                            putJsonArray("parts") {
                                add(
                                    buildJsonObject {
                                        put(
                                            "text",
                                            systemMessage.parts.filterIsInstance<UIMessagePart.Text>().joinToString {
                                                it.text
                                            },
                                        )
                                    }
                                )
                            }
                        },
                    )
                }

                // Generation config
                put(
                    "generationConfig",
                    buildJsonObject {
                        if (params.temperature != null) put("temperature", params.temperature)
                        if (params.topP != null) put("topP", params.topP)
                        if (params.maxTokens != null) put("maxOutputTokens", params.maxTokens)
                        if (params.model.outputModalities.contains(Modality.IMAGE)) {
                            put(
                                "responseModalities",
                                buildJsonArray {
                                    add(JsonPrimitive("TEXT"))
                                    add(JsonPrimitive("IMAGE"))
                                },
                            )
                        }
                        if (!stripThinking && params.model.abilities.contains(ModelAbility.REASONING)) {
                            put(
                                "thinkingConfig",
                                buildJsonObject {
                                    put("includeThoughts", true)

                                    val isGeminiPro =
                                        params.model.modelId.contains(Regex("2\\.5.*pro", RegexOption.IGNORE_CASE))

                                    when (params.reasoningLevel) {
                                        ReasoningLevel.AUTO -> {
                                            if (ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId)) {
                                                put("thinkingLevel", "medium")
                                            } else {
                                                put("thinkingBudget", 8192)
                                            }
                                        }

                                        ReasoningLevel.OFF -> {
                                            if (ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId)) {
                                                put("thinkingLevel", "minimal")
                                            } else if (!isGeminiPro) {
                                                put("thinkingBudget", 0)
                                                put("includeThoughts", false)
                                            }
                                        }

                                        else -> {
                                            if (ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId)) {
                                                when (params.reasoningLevel) {
                                                    ReasoningLevel.LOW -> put("thinkingLevel", "low")
                                                    ReasoningLevel.MEDIUM -> put("thinkingLevel", "medium")
                                                    else -> put("thinkingLevel", "high") // HIGH, XHIGH
                                                }
                                            } else {
                                                put("thinkingBudget", params.reasoningLevel.budgetTokens)
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    },
                )

                // Contents (user messages)
                put("contents", buildContents(messages))

                // Tools: keep custom functionDeclarations primary so model built-in tools never silently clobber them.
                val combinedToolEntries = buildJsonArray {
                    if (params.tools.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put(
                                    "functionDeclarations",
                                    buildJsonArray {
                                        params.tools.forEach { tool ->
                                            add(
                                                buildJsonObject {
                                                    put("name", JsonPrimitive(tool.name))
                                                    put("description", JsonPrimitive(tool.description))
                                                    tool.parameters()?.let { schema ->
                                                        put(
                                                            key = "parameters",
                                                            element =
                                                                json
                                                                    .encodeToJsonElement(schema)
                                                                    .removeElements(
                                                                        listOf(
                                                                            "const",
                                                                            "exclusiveMaximum",
                                                                            "exclusiveMinimum",
                                                                            "format",
                                                                            "additionalProperties",
                                                                        )
                                                                    ),
                                                        )
                                                    }
                                                }
                                            )
                                        }
                                    },
                                )
                            }
                        )
                    } else if (params.model.tools.isNotEmpty()) {
                        params.model.tools.forEach { builtInTool ->
                            when (builtInTool) {
                                BuiltInTools.Search -> {
                                    add(buildJsonObject { put("googleSearch", buildJsonObject {}) })
                                }

                                BuiltInTools.UrlContext -> {
                                    add(buildJsonObject { put("urlContext", buildJsonObject {}) })
                                }

                                else -> {}
                            }
                        }
                    }
                }
                if (combinedToolEntries.isNotEmpty()) {
                    put("tools", combinedToolEntries)
                }

                // Safety Settings
                putJsonArray("safetySettings") {
                    add(
                        buildJsonObject {
                            put("category", "HARM_CATEGORY_HARASSMENT")
                            put("threshold", "OFF")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("category", "HARM_CATEGORY_HATE_SPEECH")
                            put("threshold", "OFF")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("category", "HARM_CATEGORY_SEXUALLY_EXPLICIT")
                            put("threshold", "OFF")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("category", "HARM_CATEGORY_DANGEROUS_CONTENT")
                            put("threshold", "OFF")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("category", "HARM_CATEGORY_CIVIC_INTEGRITY")
                            put("threshold", "OFF")
                        }
                    )
                }
            }
            .mergeCustomBody(params.customBody)

    private fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

    private fun googleRoleToCommonRole(role: String): MessageRole {
        return when (role) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model" -> MessageRole.ASSISTANT
            else -> error("Unknown role $role")
        }
    }

    private fun parseMessage(message: JsonObject): UIMessage {
        val role = googleRoleToCommonRole(message["role"]?.jsonPrimitive?.contentOrNull ?: "model")
        val content = message["content"]?.jsonObject ?: error("No content")
        val parts = content["parts"]?.jsonArray?.map { part -> parseMessagePart(part.jsonObject) } ?: emptyList()

        val groundingMetadata = message["groundingMetadata"]?.jsonObject
        Log.i(TAG, "parseMessage: $groundingMetadata")
        val annotations = parseSearchGroundingMetadata(groundingMetadata)

        return UIMessage(role = role, parts = parts, annotations = annotations)
    }

    private fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        if (jsonObject == null) return emptyList()
        val groundingChunks = jsonObject["groundingChunks"]?.jsonArray ?: emptyList()
        val chunks =
            groundingChunks.mapNotNull { chunk ->
                val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
                val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                UIMessageAnnotation.UrlCitation(title = title, url = uri)
            }
        Log.i(TAG, "parseSearchGroundingMetadata: $chunks")
        return chunks
    }

    private fun parseMessagePart(jsonObject: JsonObject): UIMessagePart {
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val text = jsonObject["text"]?.jsonPrimitive?.content ?: ""
                if (thought)
                    UIMessagePart.Reasoning(reasoning = text, createdAt = Clock.System.now(), finishedAt = null)
                else UIMessagePart.Text(text)
            }

            jsonObject.containsKey("functionCall") -> {
                val fnCallObj = jsonObject["functionCall"]!!.jsonObject
                val apiCallId = fnCallObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                UIMessagePart.Tool(
                    toolCallId = apiCallId ?: Uuid.random().toString(),
                    toolName = fnCallObj["name"]!!.jsonPrimitive.content,
                    input = json.encodeToString(fnCallObj["args"] ?: buildJsonObject {}),
                    output = emptyList(),
                    metadata =
                        buildJsonObject {
                            put("thoughtSignature", jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull)
                            if (apiCallId != null) {
                                put("apiCallId", apiCallId)
                            }
                        },
                )
            }

            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"]!!.jsonObject
                val mime = inlineData["mimeType"]?.jsonPrimitive?.content ?: "image/png"
                val data = inlineData["data"]?.jsonPrimitive?.content ?: ""
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                require(mime.startsWith("image/")) { "Only image mime type is supported" }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null,
                    )
                }
                UIMessagePart.Image(
                    url = data,
                    metadata = buildJsonObject { put("thoughtSignature", thoughtSignature) },
                )
            }

            else -> error("unknown message part type: $jsonObject")
        }
    }

    private fun buildContents(messages: List<UIMessage>): JsonArray {
        return buildJsonArray {
            messages
                .filter { it.role != MessageRole.SYSTEM && it.isValidToUpload() }
                .forEach { message ->
                    if (message.role == MessageRole.ASSISTANT) {
                        addModelMessage(message)
                    } else {
                        addUserMessage(message)
                    }
                }
        }
    }

    private fun JsonArrayBuilder.addModelMessage(message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val partsBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.mapNotNull { it.toGooglePart() }.forEach { partsBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 functionCall 到 parts 缓冲
                    group.tools.forEach { partsBuffer.add(it.toFunctionCallPart()) }

                    // 输出 model 消息
                    add(
                        buildJsonObject {
                            put("role", "model")
                            putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                        }
                    )
                    partsBuffer.clear()

                    // 紧跟 functionResponse (以及工具返回的截图/音频等 inlineData 多模态结果)
                    add(
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                group.tools.forEach { tool ->
                                    add(tool.toFunctionResponsePart())
                                    tool.output
                                        .filter { it !is UIMessagePart.Text }
                                        .mapNotNull { it.toGooglePart() }
                                        .forEach { add(it) }
                                }
                            }
                        }
                    )
                }
            }
        }

        // 输出剩余内容
        if (partsBuffer.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("role", "model")
                    putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                }
            )
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        add(
            buildJsonObject {
                put("role", commonRoleToGoogleRole(message.role))
                putJsonArray("parts") { message.parts.mapNotNull { it.toGooglePart() }.forEach { add(it) } }
            }
        )
    }

    private fun UIMessagePart.toGooglePart(): JsonObject? =
        when (this) {
            is UIMessagePart.Text -> buildJsonObject { put("text", text) }

            is UIMessagePart.Image -> {
                encodeBase64(false).getOrNull()?.let { encoded ->
                    buildJsonObject {
                        put(
                            "inlineData",
                            buildJsonObject {
                                put("mimeType", encoded.mimeType)
                                put("data", encoded.base64)
                            },
                        )
                        metadata?.get("thoughtSignature")?.jsonPrimitive?.contentOrNull?.let {
                            put("thoughtSignature", it)
                        }
                    }
                }
            }

            is UIMessagePart.Video -> {
                encodeBase64(false).getOrNull()?.let { base64Data ->
                    buildJsonObject {
                        put(
                            "inlineData",
                            buildJsonObject {
                                put("mimeType", "video/mp4")
                                put("data", base64Data)
                            },
                        )
                    }
                }
            }

            is UIMessagePart.Audio -> {
                encodeBase64(false).getOrNull()?.let { base64Data ->
                    buildJsonObject {
                        put(
                            "inlineData",
                            buildJsonObject {
                                put("mimeType", "audio/mp3")
                                put("data", base64Data)
                            },
                        )
                    }
                }
            }

            else -> null
        }

    private fun UIMessagePart.Tool.toFunctionCallPart() = buildJsonObject {
        val apiCallId = metadata?.get("apiCallId")?.jsonPrimitive?.contentOrNull
        put(
            "functionCall",
            buildJsonObject {
                if (!apiCallId.isNullOrBlank()) {
                    put("id", apiCallId)
                }
                put("name", toolName)
                put("args", inputAsJson())
            },
        )
        metadata?.get("thoughtSignature")?.let { put("thoughtSignature", it) }
    }

    private fun UIMessagePart.Tool.toFunctionResponsePart() = buildJsonObject {
        val apiCallId = metadata?.get("apiCallId")?.jsonPrimitive?.contentOrNull
        put(
            "functionResponse",
            buildJsonObject {
                if (!apiCallId.isNullOrBlank()) {
                    put("id", apiCallId)
                }
                put("name", toolName)
                put(
                    "response",
                    buildJsonObject {
                        val textResult = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                        put("result", textResult.ifBlank { "(ok)" })
                    },
                )
            },
        )
    }

    private fun parseUsageMeta(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) {
            return null
        }
        val promptTokens = jsonObject["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val thoughtTokens = jsonObject["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedTokens = jsonObject["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val candidatesTokens = jsonObject["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens = jsonObject["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = candidatesTokens + thoughtTokens,
            totalTokens = totalTokens,
            cachedTokens = cachedTokens,
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): ImageGenerationResult =
        withContext(Dispatchers.IO) {
            require(providerSetting is ProviderSetting.Google) { "Expected Google provider setting" }

            val requestBody =
                buildJsonObject {
                        putJsonArray("instances") { add(buildJsonObject { put("prompt", params.prompt) }) }
                        putJsonObject("parameters") {
                            put("sampleCount", params.numOfImages)
                            put(
                                "aspectRatio",
                                when (params.aspectRatio) {
                                    ImageAspectRatio.SQUARE -> "1:1"
                                    ImageAspectRatio.LANDSCAPE -> "16:9"
                                    ImageAspectRatio.PORTRAIT -> "9:16"
                                },
                            )
                        }
                    }
                    .mergeCustomBody(params.customBody)

            val url =
                buildUrl(
                    providerSetting = providerSetting,
                    path =
                        if (providerSetting.vertexAI) {
                            "publishers/google/models/${params.model.modelId}:predict"
                        } else {
                            "models/${params.model.modelId}:predict"
                        },
                )

            val request =
                transformRequest(
                    providerSetting = providerSetting,
                    request =
                        Request.Builder()
                            .url(url)
                            .headers(params.customHeaders.toHeaders())
                            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                            .configureReferHeaders(providerSetting.baseUrl)
                            .build(),
                )

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to generate image: ${response.code} ${response.body.string()}")
            }

            val bodyStr = response.body.string()
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

            val predictions = bodyJson["predictions"]?.jsonArray ?: error("No predictions in response")

            val items =
                predictions.mapNotNull { prediction ->
                    val predictionObj = prediction.jsonObject
                    val bytesBase64Encoded = predictionObj["bytesBase64Encoded"]?.jsonPrimitive?.contentOrNull

                    if (bytesBase64Encoded != null) {
                        ImageGenerationItem(data = bytesBase64Encoded, mimeType = "image/png")
                    } else null
                }

            ImageGenerationResult(items = items)
        }
}
