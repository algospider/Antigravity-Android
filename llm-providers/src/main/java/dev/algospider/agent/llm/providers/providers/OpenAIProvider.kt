@file:OptIn(ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers

import android.content.Context
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.models.ImageAspectRatio
import dev.algospider.agent.llm.models.ImageGenerationItem
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.providers.EmbeddingGenerationParams
import dev.algospider.agent.llm.providers.EmbeddingGenerationResult
import dev.algospider.agent.llm.providers.ImageEditParams
import dev.algospider.agent.llm.providers.ImageGenerationParams
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import dev.algospider.agent.llm.providers.mergeCustomBody
import dev.algospider.agent.llm.providers.providers.openai.ChatCompletionsAPI
import dev.algospider.agent.llm.providers.providers.openai.ResponseAPI
import dev.algospider.agent.llm.providers.providers.shared.ModelDiscoveryClient
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.toHeaders
import dev.algospider.agent.llm.streaming.KeyRoulette
import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.configureReferHeaders
import dev.algospider.agent.llm.streaming.getByKey
import dev.algospider.agent.llm.streaming.json
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.uuid.ExperimentalUuidApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

class OpenAIProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.OpenAI> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    private val chatCompletionsAPI = ChatCompletionsAPI(client = client, keyRoulette = keyRoulette)
    private val responseAPI = ResponseAPI(client = client, keyRoulette = keyRoulette)

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
        withContext(Dispatchers.IO) {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
            val candidates = ProviderUrlNormalizer.buildOpenAiModelListCandidateUrls(providerSetting.baseUrl)

            ModelDiscoveryClient.fetchFirstNonEmpty(
                client = client,
                candidates = candidates,
                buildRequest = { candidateUrl ->
                    val reqBuilder = Request.Builder().url(candidateUrl).get().configureReferHeaders(normalizedBaseUrl)
                    if (key.isNotBlank()) {
                        reqBuilder.addHeader("Authorization", "Bearer $key")
                    }
                    reqBuilder.build()
                },
                parseBody = { bodyStr ->
                    val root = json.parseToJsonElement(bodyStr)
                    val parsed = ProviderUrlNormalizer.parseOpenAiOrOllamaModelDetails(root)
                    val ordered =
                        if (
                            ProviderUrlNormalizer.isKiloEndpoint(normalizedBaseUrl) ||
                                (key.isBlank() && ProviderUrlNormalizer.isKeylessEndpoint(normalizedBaseUrl))
                        ) {
                            parsed.sortedWith(
                                compareByDescending<dev.algospider.agent.llm.core.ParsedProviderModel> {
                                        it.id.equals("kilo-auto/free", ignoreCase = true)
                                    }
                                    .thenByDescending {
                                        it.supportsTextOutput && !ProviderUrlNormalizer.isNonChatModelId(it.id)
                                    }
                                    .thenByDescending { it.isFree }
                            )
                        } else {
                            parsed
                        }
                    ordered.map { detail ->
                        val resolvedBase = ModelRegistry.resolveAbilitiesOrNull(detail.id)
                        val resolvedAbilities = buildList {
                            if (resolvedBase != null) {
                                addAll(resolvedBase)
                            } else if (detail.supportsTools == null) {
                                add(ModelAbility.TOOL)
                            }
                            if (detail.supportsTools == true && ModelAbility.TOOL !in this) {
                                add(ModelAbility.TOOL)
                            }
                            if (detail.supportsReasoning == true && ModelAbility.REASONING !in this) {
                                add(ModelAbility.REASONING)
                            }
                        }
                        val inputMods =
                            if (detail.supportsVision == true) {
                                listOf(Modality.TEXT, Modality.IMAGE)
                            } else {
                                listOf(Modality.TEXT)
                            }
                        Model(
                            modelId = detail.id,
                            displayName = detail.displayName,
                            inputModalities = inputMods,
                            abilities = resolvedAbilities,
                            isFree = detail.isFree,
                        )
                    }
                },
            )
        }

    override suspend fun getBalance(providerSetting: ProviderSetting.OpenAI): String =
        withContext(Dispatchers.IO) {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
            val url =
                if (providerSetting.balanceOption.apiPath.startsWith("http")) {
                    providerSetting.balanceOption.apiPath
                } else {
                    "$normalizedBaseUrl${providerSetting.balanceOption.apiPath}"
                }
            val request = Request.Builder().url(url).addHeader("Authorization", "Bearer $key").get().build()
            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to get balance: ${response.code} ${response.body?.string()}")
            }

            val bodyStr = response.body.string()
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val value = bodyJson.getByKey(providerSetting.balanceOption.resultPath)
            val digitalValue = value.toFloatOrNull()
            if (digitalValue != null) {
                "%.2f".format(digitalValue)
            } else {
                value
            }
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> =
        if (providerSetting.useResponseApi) {
            responseAPI.streamText(providerSetting = providerSetting, messages = messages, params = params)
        } else {
            chatCompletionsAPI.streamText(providerSetting = providerSetting, messages = messages, params = params)
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk =
        if (providerSetting.useResponseApi) {
            responseAPI.generateText(providerSetting = providerSetting, messages = messages, params = params)
        } else {
            chatCompletionsAPI.generateText(providerSetting = providerSetting, messages = messages, params = params)
        }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult =
        withContext(Dispatchers.IO) {
            require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }

            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
            val requestBody =
                json.encodeToString(
                    buildJsonObject {
                            put("model", params.model.modelId)
                            if (params.input.size == 1) {
                                put("input", params.input.first())
                            } else {
                                putJsonArray("input") { params.input.forEach { add(JsonPrimitive(it)) } }
                            }
                            params.dimensions?.let { put("dimensions", it) }
                        }
                        .mergeCustomBody(params.customBody)
                )

            val request =
                Request.Builder()
                    .url("$normalizedBaseUrl/embeddings")
                    .headers(params.customHeaders.toHeaders())
                    .addHeader("Authorization", "Bearer $key")
                    .addHeader("Content-Type", "application/json")
                    .post(requestBody.toRequestBody("application/json".toMediaType()))
                    .build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to generate embedding: ${response.code} ${response.body?.string()}")
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val data = bodyJson["data"]?.jsonArray ?: error("No data in response")
            val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: params.model.modelId

            val embeddings =
                data.map { embeddingJson ->
                    val embeddingArray =
                        embeddingJson.jsonObject["embedding"]?.jsonArray ?: error("No embedding in response")
                    embeddingArray.map { it.jsonPrimitive.content.toFloat() }
                }

            EmbeddingGenerationResult(model = model, embeddings = embeddings)
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): ImageGenerationResult =
        withContext(Dispatchers.IO) {
            require(providerSetting is ProviderSetting.OpenAI) { "Expected OpenAI provider setting" }

            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)

            val requestBody =
                json.encodeToString(
                    buildJsonObject {
                            put("model", params.model.modelId)
                            put("prompt", params.prompt)
                            put("n", params.numOfImages)
                            put(
                                "size",
                                when (params.aspectRatio) {
                                    ImageAspectRatio.SQUARE -> "1024x1024"
                                    ImageAspectRatio.LANDSCAPE -> "1536x1024"
                                    ImageAspectRatio.PORTRAIT -> "1024x1536"
                                },
                            )
                        }
                        .mergeCustomBody(params.customBody)
                )

            val request =
                Request.Builder()
                    .url("$normalizedBaseUrl/images/generations")
                    .headers(params.customHeaders.toHeaders())
                    .addHeader("Authorization", "Bearer $key")
                    .addHeader("Content-Type", "application/json")
                    .post(requestBody.toRequestBody("application/json".toMediaType()))
                    .build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to generate image: ${response.code} ${response.body?.string()}")
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val data = bodyJson["data"]?.jsonArray ?: error("No data in response")

            val items = parseImageGenerationItems(data)

            ImageGenerationResult(items = items)
        }

    override suspend fun editImage(providerSetting: ProviderSetting, params: ImageEditParams): ImageGenerationResult =
        withContext(Dispatchers.IO) {
            require(providerSetting is ProviderSetting.OpenAI) { "Expected OpenAI provider setting" }
            require(params.images.isNotEmpty()) { "At least one image is required" }

            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val normalizedBaseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(providerSetting.baseUrl)
            val bodyBuilder =
                MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("model", params.model.modelId)
                    .addFormDataPart("prompt", params.prompt)
                    .addFormDataPart("n", params.numOfImages.toString())
                    .addFormDataPart(
                        "size",
                        when (params.aspectRatio) {
                            ImageAspectRatio.SQUARE -> "1024x1024"
                            ImageAspectRatio.LANDSCAPE -> "1536x1024"
                            ImageAspectRatio.PORTRAIT -> "1024x1536"
                        },
                    )

            val imageFieldName = if (params.images.size == 1) "image" else "image[]"
            params.images.forEach { path ->
                val imageFile = File(path)
                require(imageFile.exists()) { "Image file does not exist: $path" }
                require(imageFile.extension.lowercase() in SUPPORTED_EDIT_IMAGE_EXTENSIONS) {
                    "Unsupported image file type for OpenAI edit: ${imageFile.extension}"
                }
                bodyBuilder.addFormDataPart(
                    imageFieldName,
                    imageFile.name,
                    imageFile.asRequestBody(imageFile.imageMediaType().toMediaType()),
                )
            }

            params.customBody.forEach { customBody ->
                val value =
                    when (val element = customBody.value) {
                        is JsonPrimitive -> element.contentOrNull ?: element.toString()
                        else -> element.toString()
                    }
                bodyBuilder.addFormDataPart(customBody.key, value)
            }

            val request =
                Request.Builder()
                    .url("$normalizedBaseUrl/images/edits")
                    .headers(params.customHeaders.toHeaders())
                    .addHeader("Authorization", "Bearer $key")
                    .post(bodyBuilder.build())
                    .build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to edit image: ${response.code} ${response.body?.string()}")
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val data = bodyJson["data"]?.jsonArray ?: error("No data in response")

            val items = parseImageGenerationItems(data)

            ImageGenerationResult(items = items)
        }

    private suspend fun parseImageGenerationItems(data: JsonArray): List<ImageGenerationItem> {
        return data.map { imageJson ->
            val imageObj = imageJson.jsonObject
            val b64Json = imageObj["b64_json"]?.jsonPrimitive?.contentOrNull

            if (b64Json != null) {
                ImageGenerationItem(data = b64Json, mimeType = "image/png")
            } else {
                val url = imageObj["url"]?.jsonPrimitive?.contentOrNull ?: error("No b64_json or url in response")
                downloadImageAsBase64(url)
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem {
        val request = Request.Builder().url(url).get().build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to download generated image: ${response.code} ${response.body.string()}")
        }

        val body = response.body
        val mimeType = body.contentType()?.toString() ?: "image/png"
        val base64 = Base64.encode(body.bytes())

        return ImageGenerationItem(data = base64, mimeType = mimeType)
    }

    private fun File.imageMediaType(): String =
        when (extension.lowercase()) {
            "jpg",
            "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }

    companion object {
        private val SUPPORTED_EDIT_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    }
}
