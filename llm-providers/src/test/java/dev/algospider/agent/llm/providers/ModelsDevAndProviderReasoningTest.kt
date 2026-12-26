@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.providers.GoogleProvider
import dev.algospider.agent.llm.providers.providers.OpenAIProvider
import dev.algospider.agent.llm.providers.registry.ModelRegistry
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Test

class ModelsDevAndProviderReasoningTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun capturingClient(
        handler: (url: String, body: JsonObject?, attemptIndex: Int) -> Triple<Int, String, String>
    ): Pair<OkHttpClient, MutableList<Pair<String, JsonObject?>>> {
        val captured = mutableListOf<Pair<String, JsonObject?>>()
        var attempt = 0
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    val rawBody =
                        req.body?.let { body ->
                            val buf = Buffer()
                            body.writeTo(buf)
                            buf.readUtf8()
                        }
                    val parsedBody = rawBody?.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it).jsonObject }
                    captured.add(url to parsedBody)
                    val (code, mediaType, respBody) = handler(url, parsedBody, attempt++)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code in 200..299) "OK" else "Error")
                        .body(respBody.toResponseBody(mediaType.toMediaType()))
                        .build()
                }
                .build()
        return client to captured
    }

    @Test
    fun `models dev catalog parser extracts providers, capabilities, and limits and caches lookup`() {
        val sampleCatalog =
            """
            {
              "${'$'}schema": "https://models.dev/schema.json",
              "nvidia": {
                "id": "nvidia",
                "name": "NVIDIA NIM",
                "api": "https://integrate.api.nvidia.com/v1",
                "models": {
                  "nvidia/nemotron-3-ultra-550b-a55b": {
                    "id": "nvidia/nemotron-3-ultra-550b-a55b",
                    "name": "Nemotron 3 Ultra 550B",
                    "reasoning": true,
                    "tool_call": true,
                    "modalities": {"input": ["text"], "output": ["text"]},
                    "limit": {"context": 262144, "output": 32768}
                  },
                  "black-forest-labs/flux-image": {
                    "id": "black-forest-labs/flux-image",
                    "name": "Flux Image",
                    "reasoning": false,
                    "tool_call": false,
                    "modalities": {"input": ["text"], "output": ["image"]}
                  },
                  "meta/llama-3.3-70b-instruct": {
                    "id": "meta/llama-3.3-70b-instruct",
                    "name": "Llama 3.3 70B",
                    "reasoning": false,
                    "tool_call": true,
                    "limit": {"context": 131072, "output": 8192}
                  }
                }
              }
            }
            """
                .trimIndent()

        val parsed = ModelsDevCatalog.parseCatalogJson(sampleCatalog)
        assertThat(parsed).hasSize(1)
        val nvidia = parsed.first()
        assertThat(nvidia.id).isEqualTo("nvidia")
        assertThat(nvidia.apiBaseUrl).isEqualTo("https://integrate.api.nvidia.com/v1")
        assertThat(nvidia.models).hasSize(3)
        // Tool + reasoning chat model must sort ahead of image-only models.
        assertThat(nvidia.models.first().id).isEqualTo("nvidia/nemotron-3-ultra-550b-a55b")
        assertThat(nvidia.models.last().textOutput).isFalse()

        ModelsDevCatalog.cache(parsed)
        assertThat(ModelsDevCatalog.lookupAbilities("nvidia/nemotron-3-ultra-550b-a55b"))
            .containsExactly(ModelAbility.TOOL, ModelAbility.REASONING)
        assertThat(ModelsDevCatalog.lookupContextLimit("nvidia/nemotron-3-ultra-550b-a55b")).isEqualTo(262_144)
        assertThat(TokenLimits.tokenLimit("nvidia/nemotron-3-ultra-550b-a55b")).isEqualTo(262_144)
        assertThat(ModelRegistry.MODEL_ABILITIES.getData("nvidia/nemotron-3-ultra-550b-a55b"))
            .containsExactly(ModelAbility.TOOL, ModelAbility.REASONING)
    }

    @Test
    fun `nvidia nim nemotron-3 sends chat_template_kwargs enable_thinking and strips reasoning_effort and assistant reasoning_content`() =
        runBlocking {
            val (client, captured) =
                capturingClient { _, _, _ ->
                    Triple(
                        200,
                        "application/json",
                        """{"id":"cmpl-1","model":"nvidia/nemotron-3-ultra-550b-a55b","choices":[{"index":0,"message":{"role":"assistant","content":"Done"},"finish_reason":"stop"}]}""",
                    )
                }
            val provider = OpenAIProvider(client)
            val setting =
                ProviderSetting.OpenAI(
                    name = "NVIDIA NIM",
                    apiKey = "nvapi-test",
                    baseUrl = "https://integrate.api.nvidia.com/v1",
                )
            val model =
                Model(
                    modelId = "nvidia/nemotron-3-ultra-550b-a55b",
                    displayName = "Nemotron 3",
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                )
            val history =
                listOf(
                    UIMessage.user("Plan step"),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts =
                            listOf(
                                UIMessagePart.Reasoning("prior internal thoughts"),
                                UIMessagePart.Text("Initial answer"),
                            ),
                    ),
                    UIMessage.user("Continue"),
                )

            provider.generateText(
                setting,
                history,
                TextGenerationParams(model = model, reasoningLevel = ReasoningLevel.MEDIUM),
            )

            val payload = captured.single().second!!
            assertThat(payload["reasoning_effort"]).isNull()
            assertThat(payload["chat_template_kwargs"]!!.jsonObject["enable_thinking"]!!.jsonPrimitive.boolean).isTrue()
            val assistantMsg = payload["messages"]!!.jsonArray[1].jsonObject
            assertThat(assistantMsg["reasoning_content"]).isNull()
        }

    @Test
    fun `nvidia nim deepseek-v4 sends reasoning_effort while arbitrary custom hosts omit unsolicited reasoning params`() =
        runBlocking {
            val (client, captured) =
                capturingClient { _, _, _ ->
                    Triple(
                        200,
                        "application/json",
                        """{"id":"cmpl-2","model":"x","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}""",
                    )
                }
            val provider = OpenAIProvider(client)

            provider.generateText(
                ProviderSetting.OpenAI(
                    name = "NVIDIA NIM",
                    apiKey = "nvapi-test",
                    baseUrl = "https://integrate.api.nvidia.com/v1",
                ),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(
                    model =
                        Model(
                            modelId = "deepseek-ai/deepseek-v4",
                            displayName = "DeepSeek V4",
                            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                        ),
                    reasoningLevel = ReasoningLevel.HIGH,
                ),
            )

            val nimDsPayload = captured[0].second!!
            assertThat(nimDsPayload["reasoning_effort"]!!.jsonPrimitive.contentOrNull).isEqualTo("high")

            provider.generateText(
                ProviderSetting.OpenAI(
                    name = "Custom Host",
                    apiKey = "sk-test",
                    baseUrl = "https://custom-llm.example.com/v1",
                ),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(
                    model =
                        Model(
                            modelId = "custom-model",
                            displayName = "Custom",
                            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                        ),
                    reasoningLevel = ReasoningLevel.MEDIUM,
                ),
            )

            val customPayload = captured[1].second!!
            assertThat(customPayload["reasoning_effort"]).isNull()
            assertThat(customPayload["chat_template_kwargs"]).isNull()
        }

    @Test
    fun `generateText retries HTTP 422 extra inputs error by stripping optional compat fields`() = runBlocking {
        val (client, captured) =
            capturingClient { _, _, attempt ->
                if (attempt == 0) {
                    Triple(
                        422,
                        "application/json",
                        """{"detail":"Extra inputs are not permitted: chat_template_kwargs"}""",
                    )
                } else {
                    Triple(
                        200,
                        "application/json",
                        """{"id":"cmpl-retry","model":"nvidia/nemotron-3-ultra-550b-a55b","choices":[{"index":0,"message":{"role":"assistant","content":"Recovered"},"finish_reason":"stop"}]}""",
                    )
                }
            }
        val provider = OpenAIProvider(client)
        val result =
            provider.generateText(
                ProviderSetting.OpenAI(
                    name = "NVIDIA NIM",
                    apiKey = "nvapi-test",
                    baseUrl = "https://integrate.api.nvidia.com/v1",
                ),
                listOf(UIMessage.user("Hello")),
                TextGenerationParams(
                    model =
                        Model(
                            modelId = "nvidia/nemotron-3-ultra-550b-a55b",
                            displayName = "Nemotron 3",
                            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                        ),
                    reasoningLevel = ReasoningLevel.HIGH,
                ),
            )

        assertThat(captured).hasSize(2)
        assertThat(captured[0].second!!["chat_template_kwargs"]).isNotNull()
        assertThat(captured[1].second!!["chat_template_kwargs"]).isNull()
        assertThat((result.choices.first().message!!.parts.first() as UIMessagePart.Text).text).isEqualTo("Recovered")
    }

    @Test
    fun `streamText handles null delta final SSE chunk cleanly without crashing`() = runBlocking {
        val sseBody =
            """
            data: {"id":"c1","model":"nemotron-3","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi"},"finish_reason":null}]}

            data: {"id":"c1","model":"nemotron-3","choices":[{"index":0,"delta":null,"finish_reason":"stop"}]}

            data: [DONE]

            """
                .trimIndent() + "\n\n"

        val (client, _) = capturingClient { _, _, _ -> Triple(200, "text/event-stream; charset=utf-8", sseBody) }
        val provider = OpenAIProvider(client)
        val chunks =
            provider
                .streamText(
                    ProviderSetting.OpenAI(
                        name = "NVIDIA NIM",
                        apiKey = "nvapi-test",
                        baseUrl = "https://integrate.api.nvidia.com/v1",
                    ),
                    listOf(UIMessage.user("Say hi")),
                    TextGenerationParams(
                        model = Model(modelId = "nvidia/nemotron-3-ultra-550b-a55b", displayName = "Nemotron 3"),
                        reasoningLevel = ReasoningLevel.OFF,
                    ),
                )
                .toList()

        assertThat(chunks).isNotEmpty()
        assertThat(chunks.last().choices.first().finishReason).isEqualTo("stop")
    }

    @Test
    fun `google provider actively enables balanced thinkingConfig when reasoningLevel is AUTO`() = runBlocking {
        val (client, captured) =
            capturingClient { _, _, _ ->
                Triple(
                    200,
                    "application/json",
                    """{"candidates":[{"content":{"role":"model","parts":[{"text":"OK"}]},"finishReason":"STOP"}]}""",
                )
            }
        val provider = GoogleProvider(client)
        val setting = ProviderSetting.Google(name = "Gemini", apiKey = "gem-key")

        provider.generateText(
            setting,
            listOf(UIMessage.user("Check Gemini 2.5")),
            TextGenerationParams(
                model =
                    Model(
                        modelId = "gemini-2.5-flash",
                        displayName = "Gemini 2.5 Flash",
                        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    ),
                reasoningLevel = ReasoningLevel.AUTO,
            ),
        )
        val gem25Thinking = captured[0].second!!["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(gem25Thinking["includeThoughts"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(gem25Thinking["thinkingBudget"]!!.jsonPrimitive.int).isEqualTo(8192)

        provider.generateText(
            setting,
            listOf(UIMessage.user("Check Gemini 3")),
            TextGenerationParams(
                model =
                    Model(
                        modelId = "gemini-3-flash-preview",
                        displayName = "Gemini 3 Flash",
                        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    ),
                reasoningLevel = ReasoningLevel.AUTO,
            ),
        )
        val gem3Thinking = captured[1].second!!["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(gem3Thinking["includeThoughts"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(gem3Thinking["thinkingLevel"]!!.jsonPrimitive.contentOrNull).isEqualTo("medium")
    }
}
