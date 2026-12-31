@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.config

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.AutonomyPolicy
import dev.algospider.agent.kernel.ToolCapabilityGroup
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.mcp.McpServerProfile
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.studioDataStore by preferencesDataStore(name = "antigravity_studio_config")

@Serializable
enum class StudioThemeMode {
    DARK,
    LIGHT,
    SYSTEM,
}

@Serializable
enum class StudioThemePalette(val label: String, val darkAccentPreviewHex: Long) {
    GRAPHITE_IRIS("Graphite Iris", 0xFF818CF8),
    AURORA_JADE("Aurora Jade", 0xFF1FD198),
    CARBON_EMBER("Carbon Ember", 0xFFEE8249),
    COBALT_SLATE("Cobalt Slate", 0xFF60A5FA),
}

enum class ProviderPreset(
    val displayName: String,
    val kind: ProviderPresetKind,
    val defaultBaseUrl: String,
    val sampleModels: List<String>,
    val catalogId: String = "",
    val allowsKeyless: Boolean = false,
    val costBadge: String = "",
) {
    KILO(
        "Kilo Gateway",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.kilo.ai/api/gateway",
        listOf(
            "kilo-auto/free",
            "nvidia/nemotron-3.5-lightning:free",
            "nvidia/nemotron-3.5-super-vl:free",
            "upstage/solar-mini-4-5-free",
            "recursive/flint-v1.1:free",
            "openrouter/free",
        ),
        catalogId = "kilo",
        allowsKeyless = true,
        costBadge = "Free · Keyless",
    ),
    GEMINI(
        "Google Gemini",
        ProviderPresetKind.GOOGLE,
        "https://generativelanguage.googleapis.com/v1beta",
        listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
        catalogId = "google",
        costBadge = "Free Tier",
    ),
    CLAUDE(
        "Anthropic Claude",
        ProviderPresetKind.CLAUDE,
        "https://api.anthropic.com/v1",
        listOf("claude-sonnet-4-20250514", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest"),
        catalogId = "anthropic",
        costBadge = "Paid API",
    ),
    OPENAI(
        "OpenAI",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.openai.com/v1",
        listOf("gpt-4o", "gpt-4.1", "o3-mini"),
        catalogId = "openai",
        costBadge = "Paid API",
    ),
    OPENROUTER(
        "OpenRouter",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://openrouter.ai/api/v1",
        listOf(
            "openrouter/free",
            "deepseek/deepseek-r1-0528:free",
            "anthropic/claude-sonnet-4",
            "google/gemini-2.5-pro",
        ),
        catalogId = "openrouter",
        costBadge = "Free + Paid",
    ),
    NVIDIA(
        "NVIDIA NIM",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://integrate.api.nvidia.com/v1",
        listOf("nvidia/nemotron-3-ultra-550b-a55b", "deepseek-ai/deepseek-r1", "meta/llama-3.3-70b-instruct"),
        catalogId = "nvidia",
        costBadge = "Free Credits",
    ),
    GROQ(
        "Groq",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.groq.com/openai/v1",
        listOf("llama-3.3-70b-versatile", "qwen-qwq-32b"),
        catalogId = "groq",
        costBadge = "Free Tier",
    ),
    CEREBRAS(
        "Cerebras",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.cerebras.ai/v1",
        listOf("qwen-3-32b", "llama-3.3-70b"),
        catalogId = "cerebras",
        costBadge = "Free Tier",
    ),
    SAMBANOVA(
        "SambaNova",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.sambanova.ai/v1",
        listOf("Meta-Llama-3.3-70B-Instruct", "DeepSeek-R1-Distill-Llama-70B", "Qwen3-32B"),
        catalogId = "sambanova",
        costBadge = "Free Tier",
    ),
    Z_AI(
        "Z.AI Free",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.z.ai/api/paas/v4",
        listOf("glm-4.7-flash", "glm-4.6v-flash", "glm-4.5-flash"),
        catalogId = "zai",
        costBadge = "Free Models",
    ),
    DEEPSEEK(
        "DeepSeek",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.deepseek.com",
        listOf("deepseek-chat", "deepseek-reasoner"),
        catalogId = "deepseek",
        costBadge = "Low Cost",
    ),
    XAI(
        "xAI Grok",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.x.ai/v1",
        listOf("grok-3", "grok-3-mini"),
        catalogId = "xai",
        costBadge = "Free Trial / Paid",
    ),
    MISTRAL(
        "Mistral AI",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.mistral.ai/v1",
        listOf("devstral-small-2505", "codestral-latest", "mistral-large-latest"),
        catalogId = "mistral",
        costBadge = "Free Tier",
    ),
    COHERE(
        "Cohere",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.cohere.com/compatibility/v1",
        listOf("command-a-03-2025", "command-r-plus-08-2024"),
        catalogId = "cohere",
        costBadge = "Free Trial",
    ),
    OPENCODE(
        "OpenCode Zen",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://opencode.ai/zen/v1",
        listOf("mimo-v2.6-flash-free", "deepseek-v4.1-flash-free", "iceman-free"),
        catalogId = "opencode",
        costBadge = "Free Models",
    ),
    TOGETHER(
        "Together AI",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.together.xyz/v1",
        listOf("Qwen/Qwen3-Coder-480B-A35B-Instruct-FP8", "deepseek-ai/DeepSeek-R1"),
        catalogId = "togetherai",
        costBadge = "Free Trial",
    ),
    FIREWORKS(
        "Fireworks AI",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.fireworks.ai/inference/v1",
        listOf("accounts/fireworks/models/deepseek-v3", "accounts/fireworks/models/qwen3-235b-a22b"),
        catalogId = "fireworks-ai",
        costBadge = "Free Credits",
    ),
    PERPLEXITY(
        "Perplexity",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.perplexity.ai",
        listOf("sonar-reasoning-pro", "sonar-pro"),
        catalogId = "perplexity",
        costBadge = "Paid API",
    ),
    GITHUB_MODELS(
        "GitHub Models",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://models.inference.ai.azure.com",
        listOf("gpt-4.1", "o3-mini"),
        catalogId = "github-models",
        costBadge = "Free w/ GitHub",
    ),
    HUGGINGFACE(
        "HuggingFace",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://router.huggingface.co/v1",
        listOf("Qwen/Qwen2.5-Coder-32B-Instruct", "deepseek-ai/DeepSeek-R1"),
        catalogId = "huggingface",
        costBadge = "Free Tier",
    ),
    OLLAMA(
        "Ollama Local",
        ProviderPresetKind.OPENAI_COMPAT,
        "http://127.0.0.1:11434/v1",
        listOf("qwen2.5-coder:7b", "llama3.2:latest"),
        catalogId = "ollama",
        allowsKeyless = true,
        costBadge = "Local · Free",
    ),
    LM_STUDIO(
        "LM Studio",
        ProviderPresetKind.OPENAI_COMPAT,
        "http://127.0.0.1:1234/v1",
        listOf("qwen2.5-coder-7b-instruct", "deepseek-r1-distill-qwen-7b"),
        catalogId = "lmstudio",
        allowsKeyless = true,
        costBadge = "Local · Free",
    ),
    CUSTOM(
        "Custom Endpoint",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.openai.com/v1",
        listOf("gpt-4o-mini"),
        catalogId = "",
        costBadge = "Custom",
    ),
}

enum class ProviderPresetKind {
    GOOGLE,
    CLAUDE,
    OPENAI_COMPAT,
}

@Serializable
data class StudioConfigState(
    val themeMode: StudioThemeMode = StudioThemeMode.DARK,
    val themePalette: StudioThemePalette = StudioThemePalette.GRAPHITE_IRIS,
    val defaultMode: AgentMode = AgentMode.PLANNING,
    val autonomyPolicy: AutonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
    val approvalMode: ApprovalMode = ApprovalMode.AUTO_EDIT,
    val thinkingMode: AgentThinkingMode = AgentThinkingMode.MEDIUM,
    val enableLoopDetection: Boolean = true,
    val enableNextSpeakerCheck: Boolean = true,
    val autoCompressThresholdRatio: Float = 0.82f,
    val enabledGroups: Set<ToolCapabilityGroup> = ToolCapabilityGroup.entries.toSet(),
    val providers: List<ProviderSetting> = defaultProviders(),
    val activeProviderId: String = DEFAULT_GEMINI_ID,
    val activeModelId: String = "gemini-2.5-flash",
    val useFastSummarizerModel: Boolean = false,
    val fastProviderId: String = "",
    val fastModelId: String = "",
    val mcpServers: List<McpServerProfile> = emptyList(),
    val defaultSearchEngine: String = "multi",
    val searxngUrl: String = "",
    val hasCompletedSetupGuide: Boolean = false,
) {
    fun resolveActiveProviderAndModel(): Pair<ProviderSetting, Model>? {
        val prov =
            providers.firstOrNull { it.id.toString() == activeProviderId && it.enabled }
                ?: providers.firstOrNull { it.enabled && hasCredentials(it) }
                ?: providers.firstOrNull { it.enabled }
                ?: return null
        val requestedModelId = activeModelId.trim()
        val model =
            if (requestedModelId.isNotBlank()) {
                prov.models.firstOrNull { it.modelId.equals(requestedModelId, ignoreCase = true) }
                    ?: Model(
                        modelId = requestedModelId,
                        displayName = requestedModelId,
                        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    )
            } else {
                prov.models.firstOrNull()
                    ?: Model(
                        modelId = "gemini-2.5-flash",
                        displayName = "gemini-2.5-flash",
                        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    )
            }
        return prov to model
    }

    fun withSelectedModel(providerId: String, modelId: String): StudioConfigState {
        val cleanModel = modelId.trim()
        if (cleanModel.isEmpty()) return this
        val target = providers.firstOrNull { it.id.toString() == providerId } ?: return this
        val modelObj =
            target.models.firstOrNull { it.modelId.equals(cleanModel, ignoreCase = true) }
                ?: Model(
                    modelId = cleanModel,
                    displayName = cleanModel,
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                )
        val updatedProviders =
            providers.map { prov ->
                if (prov.id == target.id) {
                    val mergedModels =
                        if (prov.models.any { it.modelId.equals(cleanModel, ignoreCase = true) }) {
                            prov.models
                        } else {
                            listOf(modelObj) + prov.models
                        }
                    when (prov) {
                        is ProviderSetting.Google -> prov.copy(enabled = true, models = mergedModels)
                        is ProviderSetting.Claude -> prov.copy(enabled = true, models = mergedModels)
                        is ProviderSetting.OpenAI -> prov.copy(enabled = true, models = mergedModels)
                    }
                } else {
                    prov
                }
            }
        return copy(
            providers = updatedProviders,
            activeProviderId = target.id.toString(),
            activeModelId = modelObj.modelId,
        )
    }

    fun presetForProvider(provider: ProviderSetting): ProviderPreset =
        ProviderPreset.entries.firstOrNull { it.displayName.equals(provider.name, ignoreCase = true) }
            ?: when (provider) {
                is ProviderSetting.Google -> ProviderPreset.GEMINI
                is ProviderSetting.Claude -> ProviderPreset.CLAUDE
                is ProviderSetting.OpenAI -> ProviderPreset.OPENAI
            }

    fun resolveFallbackProviderAndModel(primary: ProviderSetting): Pair<ProviderSetting, Model>? {
        val prov = providers.firstOrNull { it.id != primary.id && it.enabled && hasCredentials(it) } ?: return null
        val model = prov.models.firstOrNull() ?: return null
        return prov to model
    }

    fun resolveFastSummarizerProviderAndModel(): Pair<ProviderSetting, Model>? {
        if (!useFastSummarizerModel) return null
        val prov =
            providers.firstOrNull { it.id.toString() == fastProviderId && it.enabled && hasCredentials(it) }
                ?: resolveActiveProviderAndModel()?.first
                ?: return null
        val reqId = fastModelId.trim()
        val model =
            if (reqId.isNotBlank()) {
                prov.models.firstOrNull { it.modelId.equals(reqId, ignoreCase = true) }
                    ?: Model(modelId = reqId, displayName = reqId)
            } else {
                prov.models.firstOrNull {
                    it.isFree ||
                        it.modelId.contains("flash", ignoreCase = true) ||
                        it.modelId.contains("mini", ignoreCase = true) ||
                        it.modelId.contains("haiku", ignoreCase = true)
                } ?: prov.models.firstOrNull() ?: return null
            }
        return prov to model
    }

    fun activeNeedsCredentials(): Boolean {
        val prov = resolveActiveProviderAndModel()?.first ?: return true
        return !hasCredentials(prov)
    }

    fun hasCredentials(provider: ProviderSetting): Boolean =
        when (provider) {
            is ProviderSetting.Google -> provider.apiKey.isNotBlank() || provider.useServiceAccount
            is ProviderSetting.Claude -> provider.apiKey.isNotBlank()
            is ProviderSetting.OpenAI ->
                provider.apiKey.isNotBlank() || ProviderUrlNormalizer.isKeylessEndpoint(provider.baseUrl)
        }

    fun withKeylessKiloActivated(): StudioConfigState {
        val existing =
            providers.firstOrNull {
                it.name.equals(ProviderPreset.KILO.displayName, ignoreCase = true) ||
                    (it is ProviderSetting.OpenAI && ProviderUrlNormalizer.isKiloEndpoint(it.baseUrl))
            } as? ProviderSetting.OpenAI
        val provId = existing?.id ?: Uuid.parse(DEFAULT_KILO_ID)
        val freeDefaults =
            ProviderPreset.KILO.sampleModels.map { m ->
                Model(
                    modelId = m,
                    displayName = m,
                    inputModalities =
                        if (m.contains("vl", ignoreCase = true) || m.contains("omni", ignoreCase = true)) {
                            listOf(Modality.TEXT, Modality.IMAGE)
                        } else {
                            listOf(Modality.TEXT)
                        },
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    isFree = true,
                )
            }
        val mergedModels = (freeDefaults + existing?.models.orEmpty()).distinctBy { it.modelId.lowercase() }
        val updatedKilo =
            existing?.copy(
                name = ProviderPreset.KILO.displayName,
                baseUrl =
                    ProviderUrlNormalizer.normalizeOpenAiBaseUrl(
                        existing.baseUrl.ifBlank { ProviderPreset.KILO.defaultBaseUrl }
                    ),
                enabled = true,
                models = mergedModels,
            )
                ?: ProviderSetting.OpenAI(
                    id = provId,
                    name = ProviderPreset.KILO.displayName,
                    apiKey = "",
                    baseUrl = ProviderPreset.KILO.defaultBaseUrl,
                    enabled = true,
                    models = mergedModels,
                )
        val others = providers.filterNot { it.id == updatedKilo.id }
        val targetModel =
            mergedModels.firstOrNull { it.modelId.equals("kilo-auto/free", ignoreCase = true) }?.modelId
                ?: mergedModels.first().modelId
        return copy(
            providers = listOf(updatedKilo) + others,
            activeProviderId = updatedKilo.id.toString(),
            activeModelId = targetModel,
        )
    }

    companion object {
        const val DEFAULT_GEMINI_ID = "10000000-0000-4000-8000-000000000001"
        const val DEFAULT_CLAUDE_ID = "10000000-0000-4000-8000-000000000002"
        const val DEFAULT_OPENAI_ID = "10000000-0000-4000-8000-000000000003"
        const val DEFAULT_KILO_ID = "10000000-0000-4000-8000-000000000004"

        fun defaultProviders(): List<ProviderSetting> =
            listOf(
                ProviderSetting.Google(
                    id = Uuid.parse(DEFAULT_GEMINI_ID),
                    name = "Google Gemini",
                    apiKey = "",
                    models =
                        ProviderPreset.GEMINI.sampleModels.map { m ->
                            Model(
                                modelId = m,
                                displayName = m,
                                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                                outputModalities = listOf(Modality.TEXT),
                                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                            )
                        },
                ),
                ProviderSetting.Claude(
                    id = Uuid.parse(DEFAULT_CLAUDE_ID),
                    name = "Anthropic Claude",
                    apiKey = "",
                    models =
                        ProviderPreset.CLAUDE.sampleModels.map { m ->
                            Model(
                                modelId = m,
                                displayName = m,
                                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                                outputModalities = listOf(Modality.TEXT),
                                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                            )
                        },
                ),
                ProviderSetting.OpenAI(
                    id = Uuid.parse(DEFAULT_OPENAI_ID),
                    name = "OpenAI",
                    apiKey = "",
                    models =
                        ProviderPreset.OPENAI.sampleModels.map { m ->
                            Model(
                                modelId = m,
                                displayName = m,
                                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                            )
                        },
                ),
            )
    }
}

class StudioConfigStore(context: Context) {
    private val dataStore = context.applicationContext.studioDataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    val state: StateFlow<StudioConfigState> =
        dataStore.data
            .map { prefs ->
                val raw = prefs[KEY_CONFIG_JSON]
                val decoded =
                    if (raw == null) {
                        StudioConfigState()
                    } else {
                        runCatching { json.decodeFromString<StudioConfigState>(raw) }.getOrElse { StudioConfigState() }
                    }
                _isLoaded.value = true
                decoded
            }
            .stateIn(scope, SharingStarted.Eagerly, StudioConfigState())

    suspend fun update(transform: (StudioConfigState) -> StudioConfigState) {
        dataStore.edit { prefs ->
            val current =
                prefs[KEY_CONFIG_JSON]?.let { runCatching { json.decodeFromString<StudioConfigState>(it) }.getOrNull() }
                    ?: StudioConfigState()
            val next = transform(current)
            prefs[KEY_CONFIG_JSON] = json.encodeToString(next)
        }
    }

    companion object {
        private val KEY_CONFIG_JSON = stringPreferencesKey("studio_config_v2")
    }
}
