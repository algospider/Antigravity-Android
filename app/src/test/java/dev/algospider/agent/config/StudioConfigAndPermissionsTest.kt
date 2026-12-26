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
        assertThat(defaults.hasCompletedSetupGuide).isFalse()
    }

    @Test
    fun `device setup catalog classifies all major OEMs and adapts permissions per Android API level`() {
        assertThat(DeviceSetupCatalog.classifyOem("Samsung", "samsung")).isEqualTo(AndroidOemFamily.SAMSUNG)
        assertThat(DeviceSetupCatalog.classifyOem("Xiaomi", "POCO")).isEqualTo(AndroidOemFamily.XIAOMI)
        assertThat(DeviceSetupCatalog.classifyOem("OnePlus")).isEqualTo(AndroidOemFamily.OPPO_ONEPLUS_REALME)
        assertThat(DeviceSetupCatalog.classifyOem("vivo", "iQOO")).isEqualTo(AndroidOemFamily.VIVO_IQOO)
        assertThat(DeviceSetupCatalog.classifyOem("Google", "google")).isEqualTo(AndroidOemFamily.GOOGLE_PIXEL)
        assertThat(DeviceSetupCatalog.classifyOem("HONOR")).isEqualTo(AndroidOemFamily.HUAWEI_HONOR)
        assertThat(DeviceSetupCatalog.classifyOem("Fairphone")).isEqualTo(AndroidOemFamily.GENERIC_AOSP)

        val api28Profile =
            DeviceReadinessProfile(
                manufacturer = "Xiaomi",
                model = "Redmi Note",
                androidVersionName = "9",
                sdkInt = 28,
                primaryAbi = "armeabi-v7a",
                supportedAbis = listOf("armeabi-v7a"),
                cpuCores = 4,
                ramTotalMb = 4096,
                freeStorageMb = 12000,
                oemFamily = AndroidOemFamily.XIAOMI,
                supportsNativeProotRs = false,
                adrenoChipHex = null,
                isLargeScreen = false,
            )
        val api28Items = DeviceSetupCatalog.buildPermissionItems(api28Profile, null)
        assertThat(api28Items.map { it.id })
            .containsExactly(GuidePermissionId.STORAGE, GuidePermissionId.NOTIFICATIONS, GuidePermissionId.BATTERY)
        assertThat(api28Items.first().actionLabel).isEqualTo("Grant Now")

        val api36Profile =
            api28Profile.copy(
                manufacturer = "samsung",
                model = "SM-S931W",
                androidVersionName = "16",
                sdkInt = 36,
                primaryAbi = "arm64-v8a",
                supportedAbis = listOf("arm64-v8a"),
                cpuCores = 8,
                oemFamily = AndroidOemFamily.SAMSUNG,
                supportsNativeProotRs = true,
                adrenoChipHex = "0x44050001",
            )
        val api36Items =
            DeviceSetupCatalog.buildPermissionItems(
                api36Profile,
                PermissionStatusSnapshot(
                    storageGranted = true,
                    notificationsGranted = true,
                    mediaGranted = false,
                    localNetworkGranted = true,
                    batteryUnrestricted = true,
                ),
            )
        assertThat(api36Items.map { it.id })
            .containsExactly(
                GuidePermissionId.STORAGE,
                GuidePermissionId.NOTIFICATIONS,
                GuidePermissionId.BATTERY,
                GuidePermissionId.MEDIA,
                GuidePermissionId.LOCAL_NETWORK,
            )
        assertThat(api36Items.all { it.granted }).isTrue()

        AndroidOemFamily.entries.forEach { oem ->
            val guide = DeviceSetupCatalog.getOemBackgroundGuide(oem)
            assertThat(guide.exactSteps).isNotEmpty()
            assertThat(guide.badge).isNotEmpty()
        }
        assertThat(DeviceSetupCatalog.providerGuides().size).isAtLeast(6)
        assertThat(DeviceSetupCatalog.workspaceGuides()).hasSize(4)
        assertThat(DeviceSetupCatalog.starterPrompts()).hasSize(3)
        assertThat(DeviceSetupCatalog.quickTroubleshootingTips()).hasSize(4)
    }
}
