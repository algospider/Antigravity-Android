@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.core

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.llm.providers.Modality
import dev.algospider.agent.llm.providers.ModelAbility
import dev.algospider.agent.llm.providers.ModelType
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.providers.ClaudeProvider
import dev.algospider.agent.llm.providers.providers.GoogleProvider
import dev.algospider.agent.llm.providers.providers.OpenAIProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

class ProviderUrlNormalizerAndListModelsTest {
    private fun fakeClient(handler: (String) -> Pair<Int, String>): Pair<OkHttpClient, List<String>> {
        val requestedUrls = mutableListOf<String>()
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    requestedUrls.add(url)
                    val (code, body) = handler(url)
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code in 200..299) "OK" else "ERR")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
        return client to requestedUrls
    }

    @Test
    fun `normalizes pasted full endpoint urls across openai google and claude`() {
        assertThat(
                ProviderUrlNormalizer.normalizeOpenAiBaseUrl("https://integrate.api.nvidia.com/v1/chat/completions/")
            )
            .isEqualTo("https://integrate.api.nvidia.com/v1")
        assertThat(ProviderUrlNormalizer.normalizeOpenAiBaseUrl("https://api.openai.com/v1/responses"))
            .isEqualTo("https://api.openai.com/v1")
        assertThat(ProviderUrlNormalizer.normalizeClaudeBaseUrl("https://api.anthropic.com/v1/messages/"))
            .isEqualTo("https://api.anthropic.com/v1")
        assertThat(ProviderUrlNormalizer.normalizeGoogleBaseUrl("https://generativelanguage.googleapis.com"))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta")
        assertThat(
                ProviderUrlNormalizer.normalizeGoogleBaseUrl(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
                )
            )
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta")

        assertThat(
                ProviderUrlNormalizer.buildOpenAiModelListCandidateUrls(
                    "https://integrate.api.nvidia.com/v1/chat/completions"
                )
            )
            .containsExactly("https://integrate.api.nvidia.com/v1/models", "https://integrate.api.nvidia.com/api/tags")
            .inOrder()

        assertThat(ProviderUrlNormalizer.buildOpenAiModelListCandidateUrls("https://api.deepseek.com"))
            .containsExactly(
                "https://api.deepseek.com/models",
                "https://api.deepseek.com/v1/models",
                "https://api.deepseek.com/api/tags",
            )
            .inOrder()
    }

    @Test
    fun `parseOpenAiOrOllamaModels parses standard data ollama models and bare array`() {
        val openai = Json.parseToJsonElement("""{"data":[{"id":"gpt-4o"},{"id":"deepseek-r1","display_name":"R1"}]}""")
        assertThat(ProviderUrlNormalizer.parseOpenAiOrOllamaModels(openai))
            .containsExactly("gpt-4o" to "gpt-4o", "deepseek-r1" to "R1")
            .inOrder()

        val ollama = Json.parseToJsonElement("""{"models":[{"name":"qwen2.5-coder:7b"}]}""")
        assertThat(ProviderUrlNormalizer.parseOpenAiOrOllamaModels(ollama))
            .containsExactly("qwen2.5-coder:7b" to "qwen2.5-coder:7b")

        val array = Json.parseToJsonElement("""[{"id":"meta/llama-3.1-8b-instruct"}]""")
        assertThat(ProviderUrlNormalizer.parseOpenAiOrOllamaModels(array))
            .containsExactly("meta/llama-3.1-8b-instruct" to "meta/llama-3.1-8b-instruct")
    }

    @Test
    fun `openai provider strips chat completions suffix and falls back to ollama api tags`(): Unit = runBlocking {
        val (nimClient, nimUrls) =
            fakeClient { url ->
                if (url == "https://integrate.api.nvidia.com/v1/models") {
                    200 to """{"object":"list","data":[{"id":"nvidia/llama-3.3-nemotron-super-49b-v1"}]}"""
                } else {
                    404 to """{"error":"not found"}"""
                }
            }
        val nimModels =
            OpenAIProvider(nimClient)
                .listModels(
                    ProviderSetting.OpenAI(
                        apiKey = "nvapi-test\n",
                        baseUrl = "https://integrate.api.nvidia.com/v1/chat/completions",
                    )
                )
        assertThat(nimUrls).containsExactly("https://integrate.api.nvidia.com/v1/models")
        assertThat(nimModels.map { it.modelId }).containsExactly("nvidia/llama-3.3-nemotron-super-49b-v1")

        val (ollamaClient, ollamaUrls) =
            fakeClient { url ->
                when (url) {
                    "http://127.0.0.1:11434/api/tags" -> 200 to """{"models":[{"name":"qwen2.5-coder:14b"}]}"""
                    else -> 404 to """{"error":"404"}"""
                }
            }
        val ollamaModels =
            OpenAIProvider(ollamaClient)
                .listModels(ProviderSetting.OpenAI(apiKey = "", baseUrl = "http://127.0.0.1:11434"))
        assertThat(ollamaUrls)
            .containsExactly(
                "http://127.0.0.1:11434/models",
                "http://127.0.0.1:11434/v1/models",
                "http://127.0.0.1:11434/api/tags",
            )
            .inOrder()
        assertThat(ollamaModels.map { it.modelId }).containsExactly("qwen2.5-coder:14b")
    }

    @Test
    fun `google provider handles missing displayName missing methods and nextPageToken pagination`(): Unit =
        runBlocking {
            val (client, urls) =
                fakeClient { url ->
                    if (!url.contains("pageToken=")) {
                        200 to
                            """
                            {
                              "models": [
                                {
                                  "name": "models/gemini-2.5-flash",
                                  "supportedGenerationMethods": ["generateContent"]
                                },
                                {
                                  "name": "models/gemini-aqa",
                                  "displayName": "AQA",
                                  "supportedGenerationMethods": ["generateAnswer"]
                                },
                                {
                                  "name": "publishers/google/models/text-embedding-004",
                                  "supportedGenerationMethods": ["embedContent"]
                                }
                              ],
                              "nextPageToken": "page2"
                            }
                            """
                                .trimIndent()
                    } else {
                        200 to
                            """
                            {
                              "models": [
                                {
                                  "name": "models/gemini-2.5-pro",
                                  "displayName": "Gemini 2.5 Pro"
                                }
                              ]
                            }
                            """
                                .trimIndent()
                    }
                }

            val models =
                GoogleProvider(client)
                    .listModels(
                        ProviderSetting.Google(
                            apiKey = "AIza-test",
                            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
                        )
                    )

            assertThat(urls).hasSize(2)
            assertThat(urls.first()).contains("/v1beta/models?pageSize=100")
            assertThat(urls.last()).contains("pageToken=page2")
            assertThat(models.map { it.modelId to it.type })
                .containsExactly(
                    "gemini-2.5-flash" to ModelType.CHAT,
                    "text-embedding-004" to ModelType.EMBEDDING,
                    "gemini-2.5-pro" to ModelType.CHAT,
                )
                .inOrder()
        }

    @Test
    fun `claude provider normalizes messages url and parses model list`(): Unit = runBlocking {
        val (client, urls) =
            fakeClient { _ ->
                200 to """{"data":[{"id":"claude-sonnet-4-20250514","display_name":"Claude Sonnet 4"}]}"""
            }

        val models =
            ClaudeProvider(client)
                .listModels(
                    ProviderSetting.Claude(apiKey = "sk-ant-test", baseUrl = "https://api.anthropic.com/v1/messages")
                )

        assertThat(urls).containsExactly("https://api.anthropic.com/v1/models")
        assertThat(models.single().displayName).isEqualTo("Claude Sonnet 4")
    }

    @Test
    fun `kilo keyless endpoint detection and model details sort free models first without auth header`(): Unit =
        runBlocking {
            assertThat(ProviderUrlNormalizer.isKeylessEndpoint("https://api.kilo.ai/api/gateway")).isTrue()
            assertThat(ProviderUrlNormalizer.isKeylessEndpoint("https://ai-gateway.kilo.ai/api/v1/chat/completions"))
                .isTrue()
            assertThat(ProviderUrlNormalizer.isKeylessEndpoint("http://127.0.0.1:11434/v1")).isTrue()
            assertThat(ProviderUrlNormalizer.isKeylessEndpoint("https://api.openai.com/v1")).isFalse()

            var authHeaderObserved: String? = null
            var titleHeaderObserved: String? = null
            val client =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        authHeaderObserved = req.header("Authorization")
                        titleHeaderObserved = req.header("X-Title")
                        val payload =
                            """
                            {
                              "data": [
                                {
                                  "id": "google/lyria-4",
                                  "name": "Google: Lyria 4",
                                  "isFree": true,
                                  "architecture": {"output_modalities": ["audio"]}
                                },
                                {
                                  "id": "anthropic/claude-sonnet-4",
                                  "name": "Anthropic: Claude Sonnet 4",
                                  "pricing": {"prompt": "0.000003", "completion": "0.000015"},
                                  "supported_parameters": ["tools", "reasoning"]
                                },
                                {
                                  "id": "upstage/solar-mini-4-5-free",
                                  "name": "Upstage: Solar Mini 4.5 (free)",
                                  "isFree": true,
                                  "pricing": {"prompt": "0", "completion": "0"},
                                  "supported_parameters": ["tools"]
                                },
                                {
                                  "id": "nvidia/nemotron-3.5-super-vl:free",
                                  "name": "NVIDIA: Nemotron 3.5 Super VL (free)",
                                  "isFree": true,
                                  "supported_parameters": ["tools", "reasoning"],
                                  "architecture": {"input_modalities": ["text", "image"]}
                                },
                                {
                                  "id": "kilo-auto/free",
                                  "name": "Kilo Auto (free)",
                                  "isFree": true,
                                  "supported_parameters": ["tools", "reasoning"]
                                }
                              ]
                            }
                            """
                                .trimIndent()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(payload.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    .build()

            val models =
                OpenAIProvider(client)
                    .listModels(
                        ProviderSetting.OpenAI(
                            name = "Kilo Gateway",
                            apiKey = "",
                            baseUrl = "https://api.kilo.ai/api/gateway",
                        )
                    )

            assertThat(authHeaderObserved).isNull()
            assertThat(titleHeaderObserved).isEqualTo("Botix")
            assertThat(models.map { it.modelId })
                .containsExactly(
                    "kilo-auto/free",
                    "upstage/solar-mini-4-5-free",
                    "nvidia/nemotron-3.5-super-vl:free",
                    "anthropic/claude-sonnet-4",
                    "google/lyria-4",
                )
                .inOrder()
            assertThat(models[0].isFree).isTrue()
            assertThat(models[2].inputModalities).contains(Modality.IMAGE)
            assertThat(models[2].abilities).containsAtLeast(ModelAbility.TOOL, ModelAbility.REASONING)
            assertThat(models[3].isFree).isFalse()
        }
}
