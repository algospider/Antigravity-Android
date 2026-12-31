@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.llm.core.KeyCooldownTracker
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.PromptCachePolicy
import dev.algospider.agent.llm.core.RateLimitHeaders
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.models.encodeBase64
import dev.algospider.agent.llm.providers.providers.ClaudeProvider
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
import okhttp3.Headers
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

    @Test
    fun `openAiChat streamText merges interleaved parallel tool calls by streamIndex`() =
        kotlinx.coroutines.runBlocking {
            val sse =
                listOf(
                        """data: {"id":"c1","model":"gpt-4o","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_0","type":"function","function":{"name":"read_file","arguments":"{\"file_path\":"}}]}}]}""",
                        """data: {"id":"c2","model":"gpt-4o","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_1","type":"function","function":{"name":"glob","arguments":"{\"pattern\":"}}]}}]}""",
                        """data: {"id":"c3","model":"gpt-4o","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"a.kt\"}"}}]}}]}""",
                        """data: {"id":"c4","model":"gpt-4o","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\"*.kt\"}"}}]}}]}""",
                        """data: {"id":"c5","model":"gpt-4o","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
                        "data: [DONE]",
                    )
                    .joinToString("\n\n", postfix = "\n\n")
            val (client, _) = capturingClient { _, _, _ -> Triple(200, "text/event-stream", sse) }
            val provider = dev.algospider.agent.llm.providers.providers.OpenAIProvider(client)
            val setting =
                dev.algospider.agent.llm.providers.ProviderSetting.OpenAI(
                    apiKey = "test-key",
                    baseUrl = "https://api.openai.com/v1",
                    useResponseApi = false,
                )

            val chunks = mutableListOf<dev.algospider.agent.llm.models.MessageChunk>()
            provider
                .streamText(
                    setting,
                    listOf(UIMessage.user("inspect")),
                    TextGenerationParams(model = Model(modelId = "gpt-4o", abilities = listOf(ModelAbility.TOOL))),
                )
                .collect { chunks.add(it) }

            var assembled = UIMessage.assistant("")
            chunks.forEach { assembled += it }
            val tools = assembled.parts.filterIsInstance<dev.algospider.agent.llm.models.UIMessagePart.Tool>()
            assertThat(tools).hasSize(2)
            assertThat(tools[0].toolCallId).isEqualTo("call_0")
            assertThat(tools[0].toolName).isEqualTo("read_file")
            assertThat(tools[0].input).isEqualTo("""{"file_path":"a.kt"}""")
            assertThat(tools[1].toolCallId).isEqualTo("call_1")
            assertThat(tools[1].toolName).isEqualTo("glob")
            assertThat(tools[1].input).isEqualTo("""{"pattern":"*.kt"}""")
            assertThat(chunks.last().choices.first().finishReason).isEqualTo("tool_calls")
        }

    @Test
    fun `claudeProvider streamText separates parallel tool_use by index and propagates stop_reason`() =
        kotlinx.coroutines.runBlocking {
            val sse =
                listOf(
                        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-sonnet-4\",\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}",
                        "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_0\",\"name\":\"read_file\",\"input\":{}}}",
                        "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"list_directory\",\"input\":{}}}",
                        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"file_path\\\":\"}}",
                        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"dir_path\\\":\\\"src\\\"}\"}}",
                        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"Main.kt\\\"}\"}}",
                        "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":20}}",
                        "event: message_stop\ndata: {\"type\":\"message_stop\"}",
                    )
                    .joinToString("\n\n", postfix = "\n\n")
            val (client, _) = capturingClient { _, _, _ -> Triple(200, "text/event-stream", sse) }
            val provider = dev.algospider.agent.llm.providers.providers.ClaudeProvider(client)
            val setting =
                dev.algospider.agent.llm.providers.ProviderSetting.Claude(
                    apiKey = "test-key",
                    baseUrl = "https://api.anthropic.com/v1",
                )

            val chunks = mutableListOf<dev.algospider.agent.llm.models.MessageChunk>()
            provider
                .streamText(
                    setting,
                    listOf(UIMessage.user("inspect")),
                    TextGenerationParams(
                        model = Model(modelId = "claude-sonnet-4", abilities = listOf(ModelAbility.TOOL))
                    ),
                )
                .collect { chunks.add(it) }

            var assembled = UIMessage.assistant("")
            chunks.forEach { assembled += it }
            val tools = assembled.parts.filterIsInstance<dev.algospider.agent.llm.models.UIMessagePart.Tool>()
            assertThat(tools).hasSize(2)
            assertThat(tools[0].toolCallId).isEqualTo("toolu_0")
            assertThat(tools[0].toolName).isEqualTo("read_file")
            assertThat(tools[0].input).isEqualTo("""{"file_path":"Main.kt"}""")
            assertThat(tools[1].toolCallId).isEqualTo("toolu_1")
            assertThat(tools[1].toolName).isEqualTo("list_directory")
            assertThat(tools[1].input).isEqualTo("""{"dir_path":"src"}""")
            assertThat(chunks.any { it.choices.firstOrNull()?.finishReason == "tool_use" }).isTrue()
        }

    @Test
    fun `googleProvider keeps enum in tool schema and retries HTTP 400 without thinkingConfig`() =
        kotlinx.coroutines.runBlocking {
            val (client, captured) =
                capturingClient { _, _, attempt ->
                    if (attempt == 0) {
                        Triple(
                            400,
                            "application/json",
                            """{"error":{"message":"Thinking is not enabled for this model"}}""",
                        )
                    } else {
                        Triple(
                            200,
                            "application/json",
                            """{"candidates":[{"content":{"role":"model","parts":[{"text":"done"}]},"finishReason":"STOP"}]}""",
                        )
                    }
                }
            val provider = dev.algospider.agent.llm.providers.providers.GoogleProvider(client)
            val setting =
                dev.algospider.agent.llm.providers.ProviderSetting.Google(
                    apiKey = "test-key",
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                )
            val schemaProps =
                dev.algospider.agent.llm.streaming.json
                    .parseToJsonElement("""{"mode":{"type":"string","enum":["fast","safe"]}}""")
                    .jsonObject
            val modeTool =
                dev.algospider.agent.llm.models.Tool(
                    name = "set_mode",
                    description = "Select mode",
                    parameters = {
                        dev.algospider.agent.llm.models.InputSchema.Obj(
                            properties = schemaProps,
                            required = listOf("mode"),
                        )
                    },
                )

            val response =
                provider.generateText(
                    setting,
                    listOf(UIMessage.user("choose")),
                    TextGenerationParams(
                        model =
                            Model(
                                modelId = "gemini-2.5-flash",
                                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                            ),
                        reasoningLevel = ReasoningLevel.AUTO,
                        tools = listOf(modeTool),
                    ),
                )

            assertThat(response.choices.first().message!!.toText()).isEqualTo("done")
            assertThat(captured).hasSize(2)
            assertThat(captured[0].second!!["generationConfig"]!!.jsonObject.containsKey("thinkingConfig")).isTrue()
            assertThat(captured[1].second!!["generationConfig"]!!.jsonObject.containsKey("thinkingConfig")).isFalse()

            val toolsArr = captured[0].second!!["tools"] as kotlinx.serialization.json.JsonArray
            val fnDecls = toolsArr[0].jsonObject["functionDeclarations"] as kotlinx.serialization.json.JsonArray
            val enumValues =
                (fnDecls[0]
                        .jsonObject["parameters"]!!
                        .jsonObject["properties"]!!
                        .jsonObject["mode"]!!
                        .jsonObject["enum"]!!
                        as kotlinx.serialization.json.JsonArray)
                    .map { it.jsonPrimitive.contentOrNull }
            assertThat(enumValues).containsExactly("fast", "safe").inOrder()
        }

    @Test
    fun `openAiResponseApi streamText tracks call_id and replaces arguments on done`() =
        kotlinx.coroutines.runBlocking {
            val sse =
                listOf(
                        """event: response.output_item.added${'\n'}data: {"type":"response.output_item.added","item":{"id":"fc_item_1","type":"function_call","call_id":"call_resp_1","name":"read_file","arguments":""}}""",
                        """event: response.function_call_arguments.delta${'\n'}data: {"type":"response.function_call_arguments.delta","item_id":"fc_item_1","delta":"{\"file_path\":"}""",
                        """event: response.function_call_arguments.delta${'\n'}data: {"type":"response.function_call_arguments.delta","item_id":"fc_item_1","delta":"\"Main.kt\"}"}""",
                        """event: response.function_call_arguments.done${'\n'}data: {"type":"response.function_call_arguments.done","item_id":"fc_item_1","call_id":"call_resp_1","name":"read_file","arguments":"{\"file_path\":\"Main.kt\"}"}""",
                        """event: response.completed${'\n'}data: {"type":"response.completed","response":{"id":"resp_1","status":"completed"}}""",
                    )
                    .joinToString("\n\n", postfix = "\n\n")
            val (client, _) = capturingClient { _, _, _ -> Triple(200, "text/event-stream", sse) }
            val provider = dev.algospider.agent.llm.providers.providers.OpenAIProvider(client)
            val setting =
                dev.algospider.agent.llm.providers.ProviderSetting.OpenAI(
                    apiKey = "test-key",
                    baseUrl = "https://api.openai.com/v1",
                    useResponseApi = true,
                )

            val chunks = mutableListOf<dev.algospider.agent.llm.models.MessageChunk>()
            provider
                .streamText(
                    setting,
                    listOf(UIMessage.user("read")),
                    TextGenerationParams(model = Model(modelId = "gpt-4.1", abilities = listOf(ModelAbility.TOOL))),
                )
                .collect { chunks.add(it) }

            var assembled = UIMessage.assistant("")
            chunks.forEach { assembled += it }
            val tools = assembled.parts.filterIsInstance<dev.algospider.agent.llm.models.UIMessagePart.Tool>()
            assertThat(tools).hasSize(1)
            assertThat(tools[0].toolCallId).isEqualTo("call_resp_1")
            assertThat(tools[0].toolName).isEqualTo("read_file")
            assertThat(tools[0].input).isEqualTo("""{"file_path":"Main.kt"}""")
            assertThat(chunks.last().choices.first().finishReason).isEqualTo("stop")
        }

    @Test
    fun `kilo keyless streaming handles processing keepalive reasoning and tool call deltas without auth`(): Unit =
        runBlocking {
            var capturedAuthHeader: String? = "unset"
            var capturedBody: JsonObject? = null
            val ssePayload =
                listOf(
                        ": KILO PROCESSING",
                        "",
                        """data: {"id":"k1","choices":[{"index":0,"delta":{"role":"assistant","reasoning":"Plan: inspect build"}}]}""",
                        "",
                        """data: {"id":"k1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_kilo_1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"build"}}]}}]}""",
                        "",
                        """data: {"id":"k1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":".gradle.kts\"}"}}]},"finish_reason":"tool_calls"}]}""",
                        "",
                        """data: {"id":"k1","choices":[],"usage":{"prompt_tokens":22,"completion_tokens":14,"total_tokens":36}}""",
                        "",
                        "data: [DONE]",
                        "",
                    )
                    .joinToString("\n")
            val client =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        capturedAuthHeader = req.header("Authorization")
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        capturedBody = json.parseToJsonElement(buf.readUtf8()).jsonObject
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
                            .build()
                    }
                    .build()

            val setting =
                ProviderSetting.OpenAI(name = "Kilo Gateway", apiKey = "", baseUrl = "https://api.kilo.ai/api/gateway")
            val chunks =
                OpenAIProvider(client)
                    .streamText(
                        setting,
                        listOf(UIMessage.user("inspect build.gradle.kts")),
                        TextGenerationParams(
                            model =
                                Model(
                                    modelId = "kilo-auto/free",
                                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                                    isFree = true,
                                ),
                            reasoningLevel = ReasoningLevel.MEDIUM,
                        ),
                    )
                    .toList()

            assertThat(capturedAuthHeader).isNull()
            assertThat(capturedBody?.get("reasoning")?.jsonObject?.get("effort")?.jsonPrimitive?.contentOrNull)
                .isEqualTo("medium")

            var assembled = UIMessage.assistant("")
            chunks.forEach { assembled += it }
            val reasoning = assembled.parts.filterIsInstance<UIMessagePart.Reasoning>()
            val tools = assembled.parts.filterIsInstance<UIMessagePart.Tool>()
            assertThat(reasoning.single().reasoning).isEqualTo("Plan: inspect build")
            assertThat(tools.single().toolCallId).isEqualTo("call_kilo_1")
            assertThat(tools.single().toolName).isEqualTo("read_file")
            assertThat(tools.single().input).isEqualTo("""{"path":"build.gradle.kts"}""")
        }

    @Test
    fun `responseApi merges custom and built-in tools emits prompt_cache_key and chatCompletions honors mid-stream retry`() =
        runBlocking {
            val (client, captured) =
                capturingClient { url, _, attempt ->
                    if (url.endsWith("/chat/completions") && attempt == 0) {
                        Triple(
                            200,
                            "text/event-stream",
                            "data: {\"error\":{\"message\":\"Extra inputs are not permitted: stream_options\"}}\n\n",
                        )
                    } else if (url.endsWith("/chat/completions")) {
                        Triple(
                            200,
                            "text/event-stream",
                            "data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Retried OK\"},\"finish_reason\":\"stop\"}]}\n\n" +
                                "data: [DONE]\n\n",
                        )
                    } else {
                        Triple(
                            200,
                            "text/event-stream",
                            "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}\n\n",
                        )
                    }
                }
            val provider = OpenAIProvider(client)
            val customTool =
                Tool(
                    name = "read_file",
                    description = "Read file",
                    parameters = { InputSchema.Obj(kotlinx.serialization.json.JsonObject(emptyMap()), emptyList()) },
                )

            // Response API must keep both custom function tools and built-in web_search in one array +
            // prompt_cache_key.
            provider
                .streamText(
                    ProviderSetting.OpenAI(
                        name = "OpenAI",
                        apiKey = "sk-test",
                        baseUrl = "https://api.openai.com/v1",
                        useResponseApi = true,
                    ),
                    listOf(UIMessage.user("search")),
                    TextGenerationParams(
                        model =
                            Model(
                                modelId = "gpt-4.1",
                                abilities = listOf(ModelAbility.TOOL),
                                tools = setOf(BuiltInTools.Search),
                            ),
                        tools = listOf(customTool),
                        promptCacheKey = "mission-42",
                    ),
                )
                .toList()

            val respPayload = captured.last().second!!
            val respTools = respPayload["tools"]!!.jsonArray
            assertThat(respTools).hasSize(2)
            assertThat(respTools[0].jsonObject["type"]?.jsonPrimitive?.contentOrNull).isEqualTo("function")
            assertThat(respTools[1].jsonObject["type"]?.jsonPrimitive?.contentOrNull).isEqualTo("web_search")
            assertThat(respPayload["prompt_cache_key"]?.jsonPrimitive?.contentOrNull).isEqualTo("mission-42")

            // ChatCompletions mid-stream compat retry should recover cleanly via SseStreamRunner.
            val chatChunks =
                provider
                    .streamText(
                        ProviderSetting.OpenAI(
                            name = "OpenAI",
                            apiKey = "sk-test",
                            baseUrl = "https://api.openai.com/v1",
                            useResponseApi = false,
                        ),
                        listOf(UIMessage.user("hi")),
                        TextGenerationParams(model = Model(modelId = "gpt-4o")),
                    )
                    .toList()
            assertThat(chatChunks.last().choices.first().delta!!.toText()).isEqualTo("Retried OK")
        }

    @Test
    fun `rate limit headers prompt cache policy and file encoder handle cooldowns raw base64 and 4-slot cap`() =
        runBlocking {
            val headers =
                Headers.Builder().add("retry-after-ms", "2200").add("x-ratelimit-remaining-requests", "0").build()
            val info = RateLimitHeaders.parse(headers)
            assertThat(info.retryAfterMs).isEqualTo(2_200L)
            assertThat(info.remainingRequests).isEqualTo(0)

            KeyCooldownTracker.clear()
            KeyCooldownTracker.markCooldown("p1", "key-a", 10_000L, nowMs = 1_000L)
            assertThat(KeyCooldownTracker.isCoolingDown("p1", "key-a", nowMs = 5_000L)).isTrue()
            assertThat(KeyCooldownTracker.isCoolingDown("p1", "key-a", nowMs = 12_000L)).isFalse()

            val sys = json.parseToJsonElement("""[{"type":"text","text":"sys"}]""").jsonArray
            val tools = json.parseToJsonElement("""[{"name":"t1"}]""").jsonArray
            val msgs =
                json
                    .parseToJsonElement(
                        """[{"role":"user","content":[{"type":"text","text":"u1"}]},{"role":"assistant","content":[{"type":"text","text":"a1"}]},{"role":"user","content":[{"type":"text","text":"u2"}]}]"""
                    )
                    .jsonArray
            val plan =
                PromptCachePolicy.applyAnthropicBreakpoints(
                    sys,
                    tools,
                    msgs,
                    json.parseToJsonElement("""{"type":"ephemeral"}""").jsonObject,
                )
            assertThat(plan.usedBreakpoints).isAtMost(PromptCachePolicy.MAX_ANTHROPIC_BREAKPOINTS)

            val rawBytes =
                ByteArray(24) { it.toByte() }
                    .apply {
                        this[0] = 0xFF.toByte()
                        this[1] = 0xD8.toByte()
                    }
            val rawB64 = java.util.Base64.getEncoder().encodeToString(rawBytes)
            val enc = UIMessagePart.Image(url = rawB64).encodeBase64(withPrefix = true).getOrThrow()
            assertThat(enc.base64).startsWith("data:image/jpeg;base64,")

            val claudeProvider =
                ClaudeProvider(capturingClient { _, _, _ -> Triple(200, "application/json", "{}") }.first)
            assertThat(claudeProvider).isNotNull()
            assertThat(ModelRegistry.resolveAbilitiesOrNull("black-forest-labs/flux-image")).isEmpty()
        }

    @Test
    fun `chatCompletions sends tool_choice and parallel_tool_calls and falls back cleanly on 400 rejection`() =
        runBlocking {
            val (client, captured) =
                capturingClient { _, _, attempt ->
                    if (attempt == 0) {
                        Triple(
                            400,
                            "application/json",
                            """{"error":{"message":"Unrecognized field parallel_tool_calls"}}""",
                        )
                    } else {
                        Triple(
                            200,
                            "application/json",
                            """{"id":"c1","model":"x","choices":[{"index":0,"message":{"role":"assistant","content":"Clean"},"finish_reason":"stop"}]}""",
                        )
                    }
                }
            val tool =
                Tool(
                    name = "read_file",
                    description = "Read",
                    parameters = { InputSchema.Obj(kotlinx.serialization.json.JsonObject(emptyMap()), emptyList()) },
                )
            val result =
                OpenAIProvider(client)
                    .generateText(
                        ProviderSetting.OpenAI(
                            name = "OpenCode Zen",
                            apiKey = "sk-test",
                            baseUrl = "https://opencode.ai/zen/v1",
                        ),
                        listOf(UIMessage.user("inspect")),
                        TextGenerationParams(
                            model =
                                Model(
                                    modelId = "deepseek-v4",
                                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                                ),
                            tools = listOf(tool),
                            reasoningLevel = ReasoningLevel.HIGH,
                        ),
                    )
            assertThat(captured).hasSize(2)
            val first = captured[0].second!!
            assertThat(first["tool_choice"]?.jsonPrimitive?.contentOrNull).isEqualTo("auto")
            assertThat(first["parallel_tool_calls"]!!.jsonPrimitive.boolean).isTrue()
            assertThat(first["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.contentOrNull).isEqualTo("high")
            val second = captured[1].second!!
            assertThat(second["parallel_tool_calls"]).isNull()
            assertThat(second["tool_choice"]).isNull()
            assertThat(result.choices.single().message!!.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                .isEqualTo("Clean")
        }

    @Test
    fun `gpt5 plus and gpt6 omit temperature use max_completion_tokens responseApi compat retry and claude respects cache write flag`() =
        runBlocking {
            val (client, captured) =
                capturingClient { url, body, _ ->
                    if (url.endsWith("/responses") && body?.containsKey("text") == true) {
                        Triple(400, "application/json", """{"error":{"message":"Unsupported parameter: verbosity"}}""")
                    } else if (url.endsWith("/responses")) {
                        Triple(
                            200,
                            "application/json",
                            """{"id":"r1","model":"gpt-6.3-astra","output":[{"type":"message","content":[{"type":"output_text","text":"OK"}]}]}""",
                        )
                    } else if (url.endsWith("/messages")) {
                        Triple(
                            200,
                            "application/json",
                            """{"id":"m1","model":"claude-sonnet-4-6","content":[{"type":"text","text":"Done"}],"stop_reason":"end_turn"}""",
                        )
                    } else {
                        Triple(
                            200,
                            "application/json",
                            """{"id":"c1","model":"gpt-5.2","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}""",
                        )
                    }
                }
            val openAi = OpenAIProvider(client)
            openAi.generateText(
                ProviderSetting.OpenAI(name = "OpenAI", apiKey = "sk-test", baseUrl = "https://api.openai.com/v1"),
                listOf(UIMessage.user("check")),
                TextGenerationParams(
                    model = Model(modelId = "gpt-5.2", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
                    temperature = 0.7f,
                    topP = 0.9f,
                    maxTokens = 4096,
                    reasoningLevel = ReasoningLevel.MEDIUM,
                ),
            )
            val gpt52Body = captured[0].second!!
            assertThat(gpt52Body["temperature"]).isNull()
            assertThat(gpt52Body["top_p"]).isNull()
            assertThat(gpt52Body["max_completion_tokens"]?.jsonPrimitive?.int).isEqualTo(4096)
            assertThat(gpt52Body["max_tokens"]).isNull()

            val respOut =
                openAi.generateText(
                    ProviderSetting.OpenAI(
                        name = "OpenAI",
                        apiKey = "sk-test",
                        baseUrl = "https://api.openai.com/v1",
                        useResponseApi = true,
                    ),
                    listOf(UIMessage.user("ship")),
                    TextGenerationParams(
                        model =
                            Model(
                                modelId = "gpt-6.3-astra",
                                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                            ),
                        temperature = 0.5f,
                        reasoningLevel = ReasoningLevel.MEDIUM,
                    ),
                )
            assertThat(captured[1].second!!["temperature"]).isNull()
            assertThat(captured[1].second!!["text"]?.jsonObject?.get("verbosity")?.jsonPrimitive?.contentOrNull)
                .isEqualTo("low")
            assertThat(captured[2].second!!["text"]).isNull()
            assertThat(respOut.choices.single().message!!.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                .isEqualTo("OK")

            val claude = ClaudeProvider(client)
            claude.generateText(
                ProviderSetting.Claude(name = "Claude", apiKey = "sk-ant-test", promptCaching = true),
                listOf(
                    UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("sys"))),
                    UIMessage.user("title"),
                ),
                TextGenerationParams(
                    model = Model(modelId = "claude-sonnet-4-6", abilities = listOf(ModelAbility.TOOL)),
                    allowPromptCacheWrite = false,
                ),
            )
            val claudeSysBlock = captured[3].second!!["system"]!!.jsonArray[0].jsonObject
            assertThat(claudeSysBlock["cache_control"]).isNull()
            assertThat(ModelRegistry.MODEL_ABILITIES.getData("gpt-6.3-astra"))
                .containsExactly(ModelAbility.TOOL, ModelAbility.REASONING)
            assertThat(TokenLimits.outputTokenLimit("gpt-6.3-astra")).isEqualTo(100_000)
        }
}
