@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent

import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.config.ProviderPresetKind
import dev.algospider.agent.config.StudioConfigStore
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ProviderManager
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog.toProviderModel
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns AI provider normalization, models.dev catalog synchronization, Kilo keyless activation, and live endpoint model
 * discovery on behalf of [StudioCoordinator].
 */
class ProviderCatalogController(
    private val configStore: StudioConfigStore,
    private val providerManager: ProviderManager,
    private val scope: CoroutineScope,
    private val onToast: (String) -> Unit,
    catalogCacheDir: File? = null,
) {
    private val _modelFetchStatus = MutableStateFlow<String?>(null)
    val modelFetchStatus: StateFlow<String?> = _modelFetchStatus.asStateFlow()

    private val _catalogProviders =
        MutableStateFlow<List<ModelsDevCatalog.CatalogProvider>>(ModelsDevCatalog.getCachedProviders())
    val catalogProviders: StateFlow<List<ModelsDevCatalog.CatalogProvider>> = _catalogProviders.asStateFlow()

    init {
        if (catalogCacheDir != null) {
            scope.launch {
                runCatching {
                    ModelsDevCatalog.initDiskCache(catalogCacheDir)
                    val warmed = ModelsDevCatalog.getCachedProviders()
                    if (warmed.isNotEmpty()) {
                        _catalogProviders.value = warmed
                    }
                }
            }
        }
    }

    fun selectModel(providerId: String, modelId: String) =
        scope.launch {
            configStore.update { cfg -> cfg.withSelectedModel(providerId, modelId) }
            onToast("Active model: $modelId")
        }

    fun syncOpenCodeCatalog() =
        scope.launch {
            _modelFetchStatus.value = "Syncing models.dev catalog…"
            ModelsDevCatalog.fetchCatalog(providerManager.httpClient)
                .onSuccess { catalog ->
                    _catalogProviders.value = catalog
                    val totalModels = catalog.sumOf { it.models.size }
                    _modelFetchStatus.value =
                        "Synced ${catalog.size} providers ($totalModels models) from models.dev"
                }
                .onFailure { err ->
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    _modelFetchStatus.value = "Fetch failed: $detail"
                }
        }

    fun applyCatalogProvider(catalogProvider: ModelsDevCatalog.CatalogProvider, apiKey: String = "") =
        scope.launch {
            var importedCount = 0
            var importedName = catalogProvider.name
            configStore.update { cfg ->
                val resolved = buildCatalogProviderSetting(catalogProvider, cfg.providers, apiKey) ?: return@update cfg
                val (updatedProv, primaryModel) = resolved
                importedCount = updatedProv.models.size
                importedName = updatedProv.name
                val others = cfg.providers.filterNot { it.id == updatedProv.id }
                cfg.copy(
                    providers = listOf(updatedProv) + others,
                    activeProviderId = updatedProv.id.toString(),
                    activeModelId = primaryModel,
                )
            }
            if (importedCount > 0) {
                onToast("Imported $importedName ($importedCount models)")
            }
        }

    fun upsertProvider(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        scope.launch {
            val cleanModel = customModelId.trim().ifEmpty { preset.sampleModels.first() }
            val cleanUrl = normalizeBaseUrl(preset.kind, baseUrl.trim().ifEmpty { preset.defaultBaseUrl })
            val cleanKey = apiKey.trim()
            configStore.update { cfg ->
                val existing = cfg.providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
                val updatedProv = buildOrUpdatePresetProvider(existing, preset, cleanKey, cleanUrl, cleanModel)
                val others = cfg.providers.filterNot { it.id == updatedProv.id }
                cfg.copy(
                    providers = listOf(updatedProv) + others,
                    activeProviderId = updatedProv.id.toString(),
                    activeModelId = cleanModel,
                )
            }
            onToast("Saved ${preset.displayName} ($cleanModel)")
        }

    fun fetchLiveModelsForPreset(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        scope.launch {
            val cleanModel = customModelId.trim().ifEmpty { preset.sampleModels.first() }
            val cleanUrl = normalizeBaseUrl(preset.kind, baseUrl.trim().ifEmpty { preset.defaultBaseUrl })
            val cleanKey = apiKey.trim()
            var savedProv: ProviderSetting? = null
            configStore.update { cfg ->
                val existing = cfg.providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
                val updatedProv = buildOrUpdatePresetProvider(existing, preset, cleanKey, cleanUrl, cleanModel)
                savedProv = updatedProv
                val others = cfg.providers.filterNot { it.id == updatedProv.id }
                cfg.copy(
                    providers = listOf(updatedProv) + others,
                    activeProviderId = updatedProv.id.toString(),
                    activeModelId = cleanModel,
                )
            }
            savedProv?.let { fetchLiveModelsInternal(it) }
        }

    fun activateKiloKeylessDefault(fetchLiveModels: Boolean = true) =
        scope.launch {
            var activeKilo: ProviderSetting? = null
            configStore.update { cfg ->
                val updated = cfg.withKeylessKiloActivated()
                activeKilo = updated.providers.firstOrNull { it.id.toString() == updated.activeProviderId }
                updated
            }
            onToast("Activated Kilo Gateway (Free Keyless: kilo-auto/free)")
            if (fetchLiveModels) {
                activeKilo?.let { fetchLiveModelsInternal(it) }
            }
        }

    fun fetchLiveModels(providerSetting: ProviderSetting) {
        scope.launch { fetchLiveModelsInternal(providerSetting) }
    }

    private suspend fun fetchLiveModelsInternal(providerSetting: ProviderSetting) {
        val normalizedSetting = normalizeProviderSetting(providerSetting)
        _modelFetchStatus.value = "Fetching models from ${normalizedSetting.name}…"
        val provider = providerManager.getProviderByType(normalizedSetting)
        runCatching { provider.listModels(normalizedSetting) }
            .onSuccess { fetched ->
                if (fetched.isEmpty()) {
                    _modelFetchStatus.value = "${normalizedSetting.name} returned 0 models."
                } else {
                    val isKilo =
                        normalizedSetting is ProviderSetting.OpenAI &&
                            ProviderUrlNormalizer.isKiloEndpoint(normalizedSetting.baseUrl)
                    val preferFreeFirst =
                        normalizedSetting is ProviderSetting.OpenAI && (normalizedSetting.apiKey.isBlank() || isKilo)
                    val sortedFetched =
                        fetched.sortedWith(
                            compareByDescending<Model> { it.modelId.equals("kilo-auto/free", ignoreCase = true) }
                                .thenByDescending { isLikelyChatModelId(it.modelId) }
                                .thenByDescending {
                                    if (preferFreeFirst) {
                                        it.isFree || ProviderUrlNormalizer.isFreeModelId(it.modelId)
                                    } else {
                                        false
                                    }
                                }
                                .thenBy { it.modelId.lowercase() }
                        )
                    val freeCount = sortedFetched.count { it.isFree || ProviderUrlNormalizer.isFreeModelId(it.modelId) }
                    var activeUnlistedId: String? = null
                    configStore.update { cfg ->
                        val isActiveProvider = cfg.activeProviderId == normalizedSetting.id.toString()
                        val inLiveList = sortedFetched.any { it.modelId.equals(cfg.activeModelId, ignoreCase = true) }
                        if (isActiveProvider && cfg.activeModelId.isNotBlank() && !inLiveList) {
                            activeUnlistedId = cfg.activeModelId
                        }
                        val preservedActive =
                            if (isActiveProvider && cfg.activeModelId.isNotBlank()) {
                                val existingModel =
                                    sortedFetched.firstOrNull {
                                        it.modelId.equals(cfg.activeModelId, ignoreCase = true)
                                    }
                                existingModel
                                    ?: Model(
                                        modelId = cfg.activeModelId,
                                        displayName = cfg.activeModelId,
                                        abilities = inferAbilities(cfg.activeModelId),
                                    )
                            } else {
                                null
                            }
                        val mergedFetched =
                            if (
                                preservedActive != null &&
                                    sortedFetched.none { it.modelId.equals(preservedActive.modelId, ignoreCase = true) }
                            ) {
                                listOf(preservedActive) + sortedFetched
                            } else {
                                sortedFetched
                            }
                        val updated =
                            cfg.providers.map { p ->
                                if (p.id == normalizedSetting.id) {
                                    normalizedSetting.copyProvider(models = mergedFetched)
                                } else {
                                    p
                                }
                            }
                        val nextActiveModel =
                            if (isActiveProvider && cfg.activeModelId.isBlank()) {
                                mergedFetched.first().modelId
                            } else {
                                cfg.activeModelId
                            }
                        cfg.copy(providers = updated, activeModelId = nextActiveModel)
                    }
                    _modelFetchStatus.value = buildString {
                        append("Loaded ${sortedFetched.size} live models")
                        if (freeCount > 0) {
                            append(" ($freeCount free)")
                        }
                        append(" from ${normalizedSetting.name}")
                        if (activeUnlistedId != null) {
                            append(" ('${activeUnlistedId}' not listed by endpoint — tap a fetched model chip below)")
                        }
                    }
                }
            }
            .onFailure { err ->
                val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                _modelFetchStatus.value = "Fetch failed: $detail"
            }
    }

    internal companion object {
        fun buildCatalogProviderSetting(
            catalogProvider: ModelsDevCatalog.CatalogProvider,
            existingProviders: List<ProviderSetting>,
            explicitApiKey: String = "",
        ): Pair<ProviderSetting, String>? {
            val matchingPreset =
                ProviderPreset.entries.firstOrNull { it.catalogId.equals(catalogProvider.id, ignoreCase = true) }
            val kind =
                when {
                    matchingPreset != null -> matchingPreset.kind
                    catalogProvider.id.equals("google", ignoreCase = true) -> ProviderPresetKind.GOOGLE
                    catalogProvider.id.equals("anthropic", ignoreCase = true) -> ProviderPresetKind.CLAUDE
                    else -> ProviderPresetKind.OPENAI_COMPAT
                }
            val rawUrl =
                catalogProvider.apiBaseUrl.ifBlank { matchingPreset?.defaultBaseUrl ?: "https://api.openai.com/v1" }
            val cleanUrl = normalizeBaseUrl(kind, rawUrl)
            val catalogModels =
                catalogProvider.models
                    .filter { it.textOutput }
                    .ifEmpty { catalogProvider.models }
                    .take(80)
                    .map { it.toProviderModel() }
            if (catalogModels.isEmpty()) return null
            val displayName = matchingPreset?.displayName ?: catalogProvider.name
            val primaryModel = catalogModels.first().modelId
            val existing = existingProviders.firstOrNull { it.name.equals(displayName, ignoreCase = true) }
            val existingKey =
                when (existing) {
                    is ProviderSetting.Google -> existing.apiKey
                    is ProviderSetting.Claude -> existing.apiKey
                    is ProviderSetting.OpenAI -> existing.apiKey
                    null -> ""
                }
            val cleanKey = explicitApiKey.trim().ifEmpty { existingKey }
            val provId = existing?.id ?: Uuid.random()
            return createSettingForKind(kind, provId, displayName, cleanKey, cleanUrl, catalogModels) to primaryModel
        }

        fun buildOrUpdatePresetProvider(
            existing: ProviderSetting?,
            preset: ProviderPreset,
            cleanKey: String,
            cleanUrl: String,
            cleanModel: String,
        ): ProviderSetting {
            val provId = existing?.id ?: Uuid.random()
            val preserved = existing?.models.orEmpty().filter { it.modelId != cleanModel }
            val cachedCatalogModels =
                preset.catalogId
                    .takeIf { it.isNotBlank() }
                    ?.let { ModelsDevCatalog.getCachedProvider(it)?.models.orEmpty().take(40) }
                    .orEmpty()
                    .filter { cm -> cm.id != cleanModel && preserved.none { it.modelId == cm.id } }
                    .map { it.toProviderModel() }
            val defaults =
                preset.sampleModels
                    .filter { id ->
                        id != cleanModel &&
                            preserved.none { it.modelId == id } &&
                            cachedCatalogModels.none { it.modelId == id }
                    }
                    .map { Model(modelId = it, displayName = it, abilities = inferAbilities(it)) }
            val models =
                listOf(Model(modelId = cleanModel, displayName = cleanModel, abilities = inferAbilities(cleanModel))) +
                    preserved +
                    defaults +
                    cachedCatalogModels
            return createSettingForKind(preset.kind, provId, preset.displayName, cleanKey, cleanUrl, models)
        }

        private fun createSettingForKind(
            kind: ProviderPresetKind,
            id: Uuid,
            name: String,
            apiKey: String,
            baseUrl: String,
            models: List<Model>,
        ): ProviderSetting =
            when (kind) {
                ProviderPresetKind.GOOGLE ->
                    ProviderSetting.Google(
                        id = id,
                        name = name,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        enabled = true,
                        models = models,
                    )
                ProviderPresetKind.CLAUDE ->
                    ProviderSetting.Claude(
                        id = id,
                        name = name,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        enabled = true,
                        models = models,
                    )
                ProviderPresetKind.OPENAI_COMPAT ->
                    ProviderSetting.OpenAI(
                        id = id,
                        name = name,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        enabled = true,
                        models = models,
                    )
            }

        fun normalizeBaseUrl(kind: ProviderPresetKind, rawUrl: String): String =
            when (kind) {
                ProviderPresetKind.GOOGLE -> ProviderUrlNormalizer.normalizeGoogleBaseUrl(rawUrl)
                ProviderPresetKind.CLAUDE -> ProviderUrlNormalizer.normalizeClaudeBaseUrl(rawUrl)
                ProviderPresetKind.OPENAI_COMPAT -> ProviderUrlNormalizer.normalizeOpenAiBaseUrl(rawUrl)
            }

        fun normalizeProviderSetting(provider: ProviderSetting): ProviderSetting =
            when (provider) {
                is ProviderSetting.OpenAI ->
                    provider.copy(baseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(provider.baseUrl))
                is ProviderSetting.Claude ->
                    provider.copy(baseUrl = ProviderUrlNormalizer.normalizeClaudeBaseUrl(provider.baseUrl))
                is ProviderSetting.Google ->
                    provider.copy(baseUrl = ProviderUrlNormalizer.normalizeGoogleBaseUrl(provider.baseUrl))
            }

        fun inferAbilities(modelId: String): List<ModelAbility> {
            val known = ModelRegistry.MODEL_ABILITIES.getData(modelId)
            return known.ifEmpty { listOf(ModelAbility.TOOL, ModelAbility.REASONING) }
        }

        fun isLikelyChatModelId(modelId: String): Boolean = !ProviderUrlNormalizer.isNonChatModelId(modelId)
    }
}
