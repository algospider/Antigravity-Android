@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.registry

import dev.algospider.agent.llm.core.cache.CacheEntry
import dev.algospider.agent.llm.core.cache.SingleFileCacheStore
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ModelType
import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.json
import dev.algospider.agent.llm.streaming.jsonObjectOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * `models.dev` catalog client (`https://models.dev/api.json`): provides dynamic provider metadata (NVIDIA NIM, DeepSeek,
 * OpenRouter, Groq, Together, Fireworks, xAI, Mistral, Cerebras, GitHub Models, Google, Anthropic, OpenAI, Ollama,
 * etc.) plus dynamic model capabilities and context limits.
 */
object ModelsDevCatalog {
    const val CATALOG_URL = "https://models.dev/api.json"

    @Serializable
    data class CatalogModel(
        val id: String,
        val name: String,
        val reasoning: Boolean,
        val toolCall: Boolean,
        val vision: Boolean,
        val contextLimit: Int,
        val outputLimit: Int,
        val textOutput: Boolean = true,
    )

    @Serializable
    data class CatalogProvider(
        val id: String,
        val name: String,
        val apiBaseUrl: String,
        val sdkPackage: String,
        val models: List<CatalogModel>,
    )

    private val cachedProviders = ConcurrentHashMap<String, CatalogProvider>()
    private val cachedModelsById = ConcurrentHashMap<String, CatalogModel>()
    @Volatile private var diskStore: SingleFileCacheStore<String, CatalogProvider>? = null

    fun initDiskCache(cacheDir: File) {
        val store =
            SingleFileCacheStore(
                file = File(cacheDir, "models_dev_catalog_cache.json"),
                keySerializer = String.serializer(),
                valueSerializer = CatalogProvider.serializer(),
                json = json,
            )
        diskStore = store
        val now = System.currentTimeMillis()
        val liveEntries =
            store.loadAllEntries().values.filter { it.expiresAt == null || it.expiresAt > now }.map { it.value }
        if (liveEntries.isNotEmpty()) {
            cache(liveEntries, persistToDisk = false)
        }
    }

    suspend fun fetchCatalog(client: OkHttpClient, url: String = CATALOG_URL): Result<List<CatalogProvider>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "BotixStudio/2.2").get().build()
                val resp = client.newCall(req).await()
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code} fetching models.dev catalog")
                }
                val parsed = parseCatalogJson(body)
                cache(parsed)
                parsed
            }
        }

    fun parseCatalogJson(rawJson: String): List<CatalogProvider> {
        val rootObj = json.parseToJsonElement(rawJson).jsonObjectOrNull ?: return emptyList()
        val providersObj = rootObj["providers"]?.jsonObjectOrNull ?: rootObj
        val result = mutableListOf<CatalogProvider>()
        for ((provKey, provEl) in providersObj) {
            if (provKey.startsWith("$")) continue
            val obj = provEl.jsonObjectOrNull ?: continue
            val modelsObj = obj["models"]?.jsonObjectOrNull ?: continue
            val provId = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: provKey
            val provName = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: provId
            val apiBase =
                (obj["api"]?.jsonPrimitive?.contentOrNull ?: obj["api_base"]?.jsonPrimitive?.contentOrNull)
                    ?.trim()
                    .orEmpty()
            val npmPkg =
                (obj["npm"]?.jsonPrimitive?.contentOrNull ?: obj["package"]?.jsonPrimitive?.contentOrNull)
                    ?.trim()
                    .orEmpty()

            val parsedModels = mutableListOf<CatalogModel>()
            for ((modelKey, modelEl) in modelsObj) {
                val mObj = modelEl.jsonObjectOrNull ?: continue
                val id = mObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: modelKey
                val name = mObj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: id
                val capsObj = mObj["capabilities"]?.jsonObjectOrNull
                val modalitiesObj = mObj["modalities"]?.jsonObjectOrNull
                val inputList =
                    (modalitiesObj?.get("input") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val outputList =
                    (modalitiesObj?.get("output") as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        .orEmpty()
                val textOutput = outputList.isEmpty() || outputList.any { it.equals("text", ignoreCase = true) }
                val reasoning =
                    mObj["reasoning"]?.jsonPrimitive?.booleanOrNull
                        ?: capsObj?.get("reasoning")?.jsonPrimitive?.booleanOrNull
                        ?: false
                val toolCall =
                    mObj["tool_call"]?.jsonPrimitive?.booleanOrNull
                        ?: capsObj?.get("tool_call")?.jsonPrimitive?.booleanOrNull
                        ?: true
                val vision =
                    mObj["attachment"]?.jsonPrimitive?.booleanOrNull
                        ?: capsObj?.get("vision")?.jsonPrimitive?.booleanOrNull
                        ?: inputList.any { it.equals("image", ignoreCase = true) }
                val limitObj = mObj["limit"]?.jsonObjectOrNull
                val ctxLimit = limitObj?.get("context")?.jsonPrimitive?.intOrNull ?: 128_000
                val outLimit = limitObj?.get("output")?.jsonPrimitive?.intOrNull ?: 16_384
                parsedModels.add(
                    CatalogModel(
                        id = id,
                        name = name,
                        reasoning = reasoning,
                        toolCall = toolCall,
                        vision = vision,
                        contextLimit = ctxLimit,
                        outputLimit = outLimit,
                        textOutput = textOutput,
                    )
                )
            }
            if (parsedModels.isNotEmpty()) {
                val sortedModels =
                    parsedModels.sortedWith(
                        compareByDescending<CatalogModel> { it.textOutput && it.toolCall }
                            .thenByDescending { it.reasoning }
                            .thenBy { it.name.lowercase() }
                    )
                result.add(CatalogProvider(provId, provName, apiBase, npmPkg, sortedModels))
            }
        }
        return result.sortedBy { it.name.lowercase() }
    }

    fun cache(providers: List<CatalogProvider>, persistToDisk: Boolean = true) {
        cachedProviders.clear()
        cachedModelsById.clear()
        val expiresAt = System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000L
        providers.forEach { p ->
            cachedProviders[p.id.lowercase()] = p
            p.models.forEach { m ->
                cachedModelsById[m.id.lowercase()] = m
                cachedModelsById["${p.id.lowercase()}/${m.id.lowercase()}"] = m
            }
            if (persistToDisk) {
                diskStore?.saveEntry(p.id.lowercase(), CacheEntry(p, expiresAt = expiresAt))
            }
        }
    }

    fun getCachedProvider(providerId: String): CatalogProvider? = cachedProviders[providerId.lowercase()]

    fun getCachedProviders(): List<CatalogProvider> = cachedProviders.values.sortedBy { it.name.lowercase() }

    fun lookupAbilities(modelId: String): List<ModelAbility>? {
        val m = cachedModelsById[modelId.trim().lowercase()] ?: return null
        return buildList {
            if (m.toolCall) add(ModelAbility.TOOL)
            if (m.reasoning) add(ModelAbility.REASONING)
        }
    }

    fun lookupContextLimit(modelId: String): Int? =
        cachedModelsById[modelId.trim().lowercase()]?.contextLimit?.takeIf { it > 0 }

    fun CatalogModel.toProviderModel(): Model =
        Model(
            modelId = id,
            displayName = name,
            type = ModelType.CHAT,
            inputModalities = if (vision) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT),
            outputModalities = listOf(Modality.TEXT),
            abilities =
                buildList {
                    if (toolCall) add(ModelAbility.TOOL)
                    if (reasoning) add(ModelAbility.REASONING)
                },
        )
}
