@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.llm.core

import com.google.common.truth.Truth.assertThat
import dev.antigravity.mobile.llm.models.ImageGenerationResult
import dev.antigravity.mobile.llm.models.MessageChunk
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.models.UIMessageChoice
import dev.antigravity.mobile.llm.models.UIMessagePart
import dev.antigravity.mobile.llm.providers.EmbeddingGenerationParams
import dev.antigravity.mobile.llm.providers.EmbeddingGenerationResult
import dev.antigravity.mobile.llm.providers.ImageEditParams
import dev.antigravity.mobile.llm.providers.ImageGenerationParams
import dev.antigravity.mobile.llm.providers.Model
import dev.antigravity.mobile.llm.providers.Provider
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.llm.providers.TextGenerationParams
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class BaseLlmClientTest {
    @Test
    fun `extractJsonPayload strips markdown fences and recovers valid json`() {
        val raw =
            """
            Sure! Here is the evaluation:
            ```json
            {"is_loop": true, "confidence": 0.95}
            ```
            """
                .trimIndent()
        val extracted = BaseLlmClient.extractJsonPayload(raw)
        assertThat(extracted).isEqualTo("""{"is_loop": true, "confidence": 0.95}""")
    }

    @Test
    fun `generateJsonObject retries transient failure and parses response`() = runBlocking {
        var calls = 0
        val fakeProvider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun getBalance(providerSetting: ProviderSetting): String = ""

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk {
                    calls++
                    if (calls == 1) throw IOException("Transient reset")
                    return MessageChunk(
                        id = "chunk-1",
                        model = params.model.modelId,
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta = null,
                                    finishReason = "stop",
                                    message =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts =
                                                listOf(
                                                    UIMessagePart.Text(
                                                        """
                                                        |```json
                                                        |{"next_speaker":"model"}
                                                        |```
                                                        """
                                                            .trimMargin()
                                                    )
                                                ),
                                        ),
                                )
                            ),
                    )
                }

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> = emptyFlow()

                override suspend fun generateEmbedding(
                    providerSetting: ProviderSetting,
                    params: EmbeddingGenerationParams,
                ): EmbeddingGenerationResult = error("unused")

                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: ImageGenerationParams,
                ): ImageGenerationResult = error("unused")

                override suspend fun editImage(
                    providerSetting: ProviderSetting,
                    params: ImageEditParams,
                ): ImageGenerationResult = error("unused")
            }

        val client = BaseLlmClient(providerResolver = { fakeProvider })
        val setting = ProviderSetting.Google(name = "g", apiKey = "k")
        val model = Model(modelId = "gemini-2.5-flash", displayName = "Flash")
        val result =
            client.generateJsonObject(
                providerSetting = setting,
                model = model,
                messages = listOf(UIMessage.user("check")),
            )

        assertThat(calls).isEqualTo(2)
        assertThat(result["next_speaker"]?.jsonPrimitive?.content).isEqualTo("model")
        assertThat(result.containsKey("next_speaker")).isTrue()
    }
}
