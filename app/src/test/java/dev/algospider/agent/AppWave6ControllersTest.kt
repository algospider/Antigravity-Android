@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog
import dev.algospider.agent.ui.components.apiKeyOrEmpty
import dev.algospider.agent.ui.components.baseUrlOrEmpty
import org.junit.Test

class AppWave6ControllersTest {

    @Test
    fun `git shell command builder single-quotes spaces and metacharacters safely`() {
        val cmd = AntigravityApplication.buildGitShellCommand(listOf("commit", "-m", "fix: donor's $(whoami) bug"))
        assertThat(cmd).isEqualTo("git 'commit' '-m' 'fix: donor'\"'\"'s $(whoami) bug'")
        assertThat(AntigravityApplication.buildGitShellCommand(emptyList())).isEqualTo("git")
    }

    @Test
    fun `catalog provider builder preserves existing api keys and filters non-text models`() {
        val existingNvidia =
            ProviderSetting.OpenAI(
                name = "NVIDIA NIM",
                apiKey = "nv-secret-123",
                baseUrl = "https://integrate.api.nvidia.com/v1",
                models = listOf(Model(modelId = "old-model", displayName = "old")),
            )
        val catalogEntry =
            ModelsDevCatalog.CatalogProvider(
                id = "nvidia",
                name = "NVIDIA NIM",
                apiBaseUrl = "https://integrate.api.nvidia.com/v1/",
                sdkPackage = "@ai-sdk/openai-compatible",
                models =
                    listOf(
                        ModelsDevCatalog.CatalogModel(
                            id = "embed-only",
                            name = "Embed",
                            reasoning = false,
                            toolCall = false,
                            vision = false,
                            contextLimit = 8192,
                            outputLimit = 1024,
                            textOutput = false,
                        ),
                        ModelsDevCatalog.CatalogModel(
                            id = "deepseek-ai/deepseek-r1",
                            name = "DeepSeek R1",
                            reasoning = true,
                            toolCall = true,
                            vision = false,
                            contextLimit = 128000,
                            outputLimit = 16384,
                            textOutput = true,
                        ),
                    ),
            )
        val built = ProviderCatalogController.buildCatalogProviderSetting(catalogEntry, listOf(existingNvidia), "")!!
        val (setting, primaryModel) = built
        assertThat(setting).isInstanceOf(ProviderSetting.OpenAI::class.java)
        assertThat(setting.id).isEqualTo(existingNvidia.id)
        assertThat(setting.apiKeyOrEmpty()).isEqualTo("nv-secret-123")
        assertThat(setting.models.map { it.modelId }).containsExactly("deepseek-ai/deepseek-r1")
        assertThat(primaryModel).isEqualTo("deepseek-ai/deepseek-r1")
    }

    @Test
    fun `preset provider builder normalizes endpoints and merges preserved and sample models`() {
        val preset = ProviderPreset.OPENROUTER
        val built =
            ProviderCatalogController.buildOrUpdatePresetProvider(
                existing = null,
                preset = preset,
                cleanKey = "or-key",
                cleanUrl = ProviderCatalogController.normalizeBaseUrl(preset.kind, "https://openrouter.ai/api/v1"),
                cleanModel = "custom/model-x",
            )
        assertThat(built.apiKeyOrEmpty()).isEqualTo("or-key")
        assertThat(built.baseUrlOrEmpty()).isEqualTo("https://openrouter.ai/api/v1")
        assertThat(built.models.first().modelId).isEqualTo("custom/model-x")
        assertThat(built.models.map { it.modelId }).containsAtLeastElementsIn(preset.sampleModels)
        val nullSetting: ProviderSetting? = null
        assertThat(nullSetting.apiKeyOrEmpty()).isEmpty()
        assertThat(nullSetting.baseUrlOrEmpty()).isEmpty()
    }

    @Test
    fun `workspace skill slugifier sanitizes traversal and renders frontmatter markdown`() {
        val slug = WorkspaceEditorController.slugifySkillName("../../API & Security Audit!!")
        assertThat(slug).isEqualTo("api-security-audit")
        val md = WorkspaceEditorController.buildSkillMarkdown(slug, "Audit API routes", "Always verify auth.")
        assertThat(md).contains("name: api-security-audit")
        assertThat(md).contains("description: Audit API routes")
        assertThat(md).contains("Always verify auth.")
    }
}
