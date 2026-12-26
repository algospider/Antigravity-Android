@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.config

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.antigravity.mobile.kernel.AgentMode
import dev.antigravity.mobile.kernel.AgentThinkingMode
import dev.antigravity.mobile.kernel.AutonomyPolicy
import dev.antigravity.mobile.kernel.ToolCapabilityGroup
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.llm.providers.Modality
import dev.antigravity.mobile.llm.providers.Model
import dev.antigravity.mobile.llm.providers.ModelAbility
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.mcp.McpServerProfile
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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

enum class ProviderPreset(
    val displayName: String,
    val kind: ProviderPresetKind,
    val defaultBaseUrl: String,
    val sampleModels: List<String>,
) {
    GEMINI(
        "Google Gemini",
        ProviderPresetKind.GOOGLE,
        "https://generativelanguage.googleapis.com/v1beta",
        listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
    ),
    CLAUDE(
        "Anthropic Claude",
        ProviderPresetKind.CLAUDE,
        "https://api.anthropic.com/v1",
        listOf("claude-sonnet-4-20250514", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest"),
    ),
    OPENAI(
        "OpenAI",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.openai.com/v1",
        listOf("gpt-4o", "gpt-4.1", "o3-mini"),
    ),
    OPENROUTER(
        "OpenRouter",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://openrouter.ai/api/v1",
        listOf("anthropic/claude-sonnet-4", "google/gemini-2.5-pro", "deepseek/deepseek-r1"),
    ),
    DEEPSEEK(
        "DeepSeek",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.deepseek.com",
        listOf("deepseek-chat", "deepseek-reasoner"),
    ),
    GROQ(
        "Groq",
        ProviderPresetKind.OPENAI_COMPAT,
        "https://api.groq.com/openai/v1",
        listOf("llama-3.3-70b-versatile", "qwen-qwq-32b"),
    ),
    OLLAMA(
        "Ollama Local",
        ProviderPresetKind.OPENAI_COMPAT,
        "http://127.0.0.1:11434/v1",
        listOf("qwen2.5-coder:7b", "llama3.2:latest"),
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
    val defaultMode: AgentMode = AgentMode.PLANNING,
    val autonomyPolicy: AutonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
    val approvalMode: ApprovalMode = ApprovalMode.AUTO_EDIT,
    val thinkingMode: AgentThinkingMode = AgentThinkingMode.AUTO,
    val enableLoopDetection: Boolean = true,
    val enableNextSpeakerCheck: Boolean = true,
    val autoCompressThresholdRatio: Float = 0.55f,
    val enabledGroups: Set<ToolCapabilityGroup> = ToolCapabilityGroup.entries.toSet(),
    val providers: List<ProviderSetting> = defaultProviders(),
    val activeProviderId: String = DEFAULT_GEMINI_ID,
    val activeModelId: String = "gemini-2.5-flash",
    val mcpServers: List<McpServerProfile> = emptyList(),
) {
    fun resolveActiveProviderAndModel(): Pair<ProviderSetting, Model>? {
        val prov =
            providers.firstOrNull { it.id.toString() == activeProviderId && it.enabled }
                ?: providers.firstOrNull { it.enabled && hasCredentials(it) }
                ?: providers.firstOrNull { it.enabled }
                ?: return null
        val model =
            prov.models.firstOrNull { it.modelId == activeModelId }
                ?: prov.models.firstOrNull()
                ?: Model(
                    modelId = activeModelId.ifBlank { "gemini-2.5-flash" },
                    displayName = activeModelId.ifBlank { "gemini-2.5-flash" },
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                )
        return prov to model
    }

    fun resolveFallbackProviderAndModel(primary: ProviderSetting): Pair<ProviderSetting, Model>? {
        val prov = providers.firstOrNull { it.id != primary.id && it.enabled && hasCredentials(it) } ?: return null
        val model = prov.models.firstOrNull() ?: return null
        return prov to model
    }

    fun activeNeedsCredentials(): Boolean {
        val prov = resolveActiveProviderAndModel()?.first ?: return true
        return !hasCredentials(prov)
    }

    private fun hasCredentials(provider: ProviderSetting): Boolean =
        when (provider) {
            is ProviderSetting.Google -> provider.apiKey.isNotBlank() || provider.useServiceAccount
            is ProviderSetting.Claude -> provider.apiKey.isNotBlank()
            is ProviderSetting.OpenAI ->
                provider.apiKey.isNotBlank() ||
                    provider.baseUrl.contains("127.0.0.1") ||
                    provider.baseUrl.contains("localhost")
        }

    companion object {
        const val DEFAULT_GEMINI_ID = "10000000-0000-4000-8000-000000000001"
        const val DEFAULT_CLAUDE_ID = "10000000-0000-4000-8000-000000000002"
        const val DEFAULT_OPENAI_ID = "10000000-0000-4000-8000-000000000003"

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

    val state: StateFlow<StudioConfigState> =
        dataStore.data
            .map { prefs ->
                val raw = prefs[KEY_CONFIG_JSON] ?: return@map StudioConfigState()
                runCatching { json.decodeFromString<StudioConfigState>(raw) }.getOrElse { StudioConfigState() }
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
