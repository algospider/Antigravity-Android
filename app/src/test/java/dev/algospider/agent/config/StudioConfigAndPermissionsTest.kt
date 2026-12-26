@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.config

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import org.junit.Test

class StudioConfigAndPermissionsTest {
    @Test
    fun `resolveFallbackProviderAndModel picks secondary configured provider cleanly`() {
        val gemini =
            ProviderSetting.Google(
                name = "Google Gemini",
                apiKey = "gem-key",
                enabled = true,
                models = listOf(Model(modelId = "gemini-2.5-flash", displayName = "Gemini 2.5 Flash")),
            )
        val claude =
            ProviderSetting.Claude(
                name = "Anthropic Claude",
                apiKey = "ant-key",
                enabled = true,
                models = listOf(Model(modelId = "claude-sonnet-4-20250514", displayName = "Claude Sonnet 4")),
            )
        val disabledOpenAi =
            ProviderSetting.OpenAI(
                name = "OpenAI",
                apiKey = "oa-key",
                enabled = false,
                models = listOf(Model(modelId = "gpt-4o", displayName = "GPT-4o")),
            )

        val state =
            StudioConfigState(
                providers = listOf(gemini, claude, disabledOpenAi),
                activeProviderId = gemini.id.toString(),
                activeModelId = "gemini-2.5-flash",
            )

        val (primary, _) = state.resolveActiveProviderAndModel()!!
        val fallback = state.resolveFallbackProviderAndModel(primary)
        assertThat(fallback).isNotNull()
        assertThat(fallback!!.first.name).isEqualTo("Anthropic Claude")
        assertThat(fallback.second.modelId).isEqualTo("claude-sonnet-4-20250514")
    }

    @Test
    fun `thinking defaults to MEDIUM and OpenCode ecosystem presets cover NVIDIA NIM and major inference providers`() {
        val defaults = StudioConfigState()
        assertThat(defaults.thinkingMode).isEqualTo(AgentThinkingMode.MEDIUM)

        val names = ProviderPreset.entries.map { it.name }.toSet()
        assertThat(names)
            .containsAtLeast(
                "GEMINI",
                "CLAUDE",
                "OPENAI",
                "OPENROUTER",
                "NVIDIA",
                "DEEPSEEK",
                "GROQ",
                "XAI",
                "MISTRAL",
                "TOGETHER",
                "FIREWORKS",
                "CEREBRAS",
                "PERPLEXITY",
                "GITHUB_MODELS",
                "HUGGINGFACE",
                "OLLAMA",
                "LM_STUDIO",
                "CUSTOM",
            )
        assertThat(ProviderPreset.NVIDIA.defaultBaseUrl).isEqualTo("https://integrate.api.nvidia.com/v1")
        assertThat(ProviderPreset.NVIDIA.catalogId).isEqualTo("nvidia")
        ProviderPreset.entries.forEach { preset ->
            assertThat(preset.sampleModels).isNotEmpty()
            assertThat(preset.defaultBaseUrl).startsWith("http")
        }
    }
}
