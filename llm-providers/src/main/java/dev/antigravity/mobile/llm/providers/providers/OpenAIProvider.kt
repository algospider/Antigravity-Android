@file:OptIn(ExperimentalUuidApi::class)

package dev.antigravity.mobile.llm.providers.providers

import android.content.Context
import dev.antigravity.mobile.llm.core.ProviderUrlNormalizer
import dev.antigravity.mobile.llm.models.ImageAspectRatio
import dev.antigravity.mobile.llm.models.ImageGenerationItem
import dev.antigravity.mobile.llm.models.ImageGenerationResult
import dev.antigravity.mobile.llm.models.MessageChunk
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.providers.EmbeddingGenerationParams
import dev.antigravity.mobile.llm.providers.EmbeddingGenerationResult
import dev.antigravity.mobile.llm.providers.ImageEditParams
import dev.antigravity.mobile.llm.providers.ImageGenerationParams
import dev.antigravity.mobile.llm.providers.Model
import dev.antigravity.mobile.llm.providers.ModelAbility
import dev.antigravity.mobile.llm.providers.Provider
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.llm.providers.TextGenerationParams
import dev.antigravity.mobile.llm.providers.mergeCustomBody
import dev.antigravity.mobile.llm.providers.providers.openai.ChatCompletionsAPI
import dev.antigravity.mobile.llm.providers.providers.openai.ResponseAPI
import dev.antigravity.mobile.llm.providers.registry.ModelRegistry
import dev.antigravity.mobile.llm.providers.toHeaders
import dev.antigravity.mobile.llm.streaming.KeyRoulette
import dev.antigravity.mobile.llm.streaming.await
import dev.antigravity.mobile.llm.streaming.configureReferHeaders
import dev.antigravity.mobile.llm.streaming.getByKey
import dev.antigravity.mobile.llm.streaming.json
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
            if (candidates.isEmpty()) error("Base URL is empty")

            var firstError: String? = null
            var hadSuccessfulResponse = false

            for (candidateUrl in candidates) {
                val reqBuilder = Request.Builder().url(candidateUrl).get().configureReferHeaders(normalizedBaseUrl)
                if (key.isNotBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer $key")
                }

                val response =
                    runCatching { client.newCall(reqBuilder.build()).await() }
                        .getOrElse { err ->
                            if (firstError == null) {
                                firstError = err.message ?: err.javaClass.simpleName
                            }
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
