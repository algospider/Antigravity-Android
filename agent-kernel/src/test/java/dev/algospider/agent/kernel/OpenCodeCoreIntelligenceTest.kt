@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.kernel.core.GeminiChat
import dev.algospider.agent.kernel.core.GeminiEvent
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.prompts.PromptProvider
import dev.algospider.agent.kernel.services.GoalReviewer
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.services.NextSpeakerChecker
import dev.algospider.agent.kernel.services.SessionTitleGenerator
import dev.algospider.agent.kernel.tools.ModelToolPolicy
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.ImageGenerationParams
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeCoreIntelligenceTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class ScriptedTextProvider(private val replies: List<String>) : Provider<ProviderSetting> {
        val requests = mutableListOf<List<UIMessage>>()
        private var index = 0

        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): MessageChunk {
            requests.add(messages)
            val reply = replies.getOrElse(index) { replies.last() }
            index++
            return MessageChunk(
                id = "txt-$index",
                model = params.model.modelId,
                choices =
                    listOf(
                        UIMessageChoice(
                            0,
                            null,
                            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(reply))),
                            "stop",
                        )
                    ),
            )
        }

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<MessageChunk> = flowOf()

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): ImageGenerationResult = error("unused")
    }

    private fun textMessages(messages: List<UIMessage>): String =
        messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Test
    fun `compression service updates previous checkpoint instead of re-summarizing from scratch`() = runBlocking {
        val provider =
            ScriptedTextProvider(
                listOf(
                    "<state_snapshot>\n<overall_goal>Ship feature X with tests</overall_goal>\n" +
                        "<task_state>Active: login tests; Next: wire session</task_state>\n</state_snapshot>"
                )
            )
        val service = ChatCompressionService(BaseLlmClient({ provider }))
        val previousSummary =
            HistoryTurn(
                role = TurnRole.USER,
                parts =
                    listOf(
                        HistoryPart.Text(
                            "[Compressed Earlier Conversation State Snapshot]\n" +
                                "<state_snapshot>\n<overall_goal>Ship feature X</overall_goal>\n" +
                                "<task_state>Active: auth flow; Next: add tests</task_state>\n</state_snapshot>"
                        )
                    ),
                isUserTurnBoundary = true,
                isCompactedSummary = true,
            )
        val ack = HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Understood.")))
        val u1 =
            HistoryTurn(
                role = TurnRole.USER,
                parts = listOf(HistoryPart.Text("Implement auth")),
                isUserTurnBoundary = true,
            )
        val m1 = HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Auth flow implemented.")))
        val u2 =
            HistoryTurn(
                role = TurnRole.USER,
                parts = listOf(HistoryPart.Text("Now add exhaustive login tests and run them. ".repeat(40))),
                isUserTurnBoundary = true,
            )
        val m2 =
            HistoryTurn(
                role = TurnRole.MODEL,
                parts = listOf(HistoryPart.Text("Login tests added and passing. ".repeat(40))),
            )

        val result =
            service.compressHistory(
                turns = listOf(previousSummary, ack, u1, m1, u2, m2),
                providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
                model = Model(modelId = "gpt-5", displayName = "Fake"),
                compressionSystemPrompt = "BASE COMPRESSION PROMPT",
                force = true,
            )

        assertThat(result.status).isEqualTo(ChatCompressionService.CompressionStatus.COMPRESSED)
        assertThat(result.updateMode).isTrue()
        assertThat(provider.requests).hasSize(1)
        val systemText = textMessages(provider.requests[0].filter { it.role == MessageRole.SYSTEM })
        val userText = textMessages(provider.requests[0].filter { it.role == MessageRole.USER })
        assertThat(systemText).contains("CHECKPOINT UPDATE MODE")
        assertThat(systemText).contains("Newer history always takes precedence")
        assertThat(userText).contains("PREVIOUS CHECKPOINT")
        assertThat(userText).contains("Active: auth flow")
        val compressed = result.newHistory
        assertThat(compressed.count { it.isCompactedSummary }).isEqualTo(1)
        assertThat(compressed.first().plainText()).contains("Ship feature X with tests")
        assertThat(compressed.first().plainText()).contains("login tests")
    }

    @Test
    fun `compression service nudges once when reply misses snapshot tags then recovers`() = runBlocking {
        val provider =
            ScriptedTextProvider(
                listOf(
                    """{"oops":"not a snapshot"}""",
                    "<state_snapshot><overall_goal>Recovered state</overall_goal><task_state>Active: verify</task_state></state_snapshot>",
                )
            )
        val service = ChatCompressionService(BaseLlmClient({ provider }))
        val u1 =
            HistoryTurn(role = TurnRole.USER, parts = listOf(HistoryPart.Text("Start work")), isUserTurnBoundary = true)
        val m1 = HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Work started.")))
        val u2 =
            HistoryTurn(
                role = TurnRole.USER,
                parts = listOf(HistoryPart.Text("Continue with large details. ".repeat(50))),
                isUserTurnBoundary = true,
            )
        val m2 =
            HistoryTurn(
                role = TurnRole.MODEL,
                parts = listOf(HistoryPart.Text("More large details recorded. ".repeat(50))),
            )

        val result =
            service.compressHistory(
                turns = listOf(u1, m1, u2, m2),
                providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
                model = Model(modelId = "gemini-2.5-pro", displayName = "Fake"),
                compressionSystemPrompt = "BASE COMPRESSION PROMPT",
                force = true,
            )

        assertThat(result.status).isEqualTo(ChatCompressionService.CompressionStatus.COMPRESSED)
        assertThat(result.nudged).isTrue()
        assertThat(provider.requests).hasSize(2)
        val nudgeText = textMessages(provider.requests[1])
        assertThat(nudgeText).contains("did not fill in the required")
        assertThat(result.snapshotXml).contains("Recovered state")
    }

    @Test
    fun `model tool policy mirrors opencode patch vs edit routing`() {
        assertThat(ModelToolPolicy.usesPatch("gpt-5-codex")).isTrue()
        assertThat(ModelToolPolicy.usesPatch("openai/gpt-5.2")).isTrue()
        assertThat(ModelToolPolicy.usesPatch("gpt-4o")).isFalse()
        assertThat(ModelToolPolicy.usesPatch("gpt-oss-120b")).isFalse()
        assertThat(ModelToolPolicy.usesPatch("claude-sonnet-4-5")).isFalse()
        assertThat(ModelToolPolicy.usesPatch("gemini-2.5-pro")).isFalse()

        val gptSurface = ModelToolPolicy.surfaceFor("gpt-5-codex")
        assertThat(gptSurface.hidden).containsAtLeast("write_file", "replace")
        assertThat(gptSurface.hidden).doesNotContain("apply_patch")

        val geminiSurface = ModelToolPolicy.surfaceFor("gemini-2.5-pro")
        assertThat(geminiSurface.hidden).contains("apply_patch")
        assertThat(geminiSurface.hidden).doesNotContain("write_file")
        assertThat(geminiSurface.hidden).doesNotContain("replace")

        val codeModeSurface =
            ModelToolPolicy.surfaceFor("gemini-2.5-pro", webSearchAvailable = false, fullCodeMode = true)
        assertThat(codeModeSurface.hidden).containsAtLeast("glob", "grep_search", "google_web_search", "apply_patch")
    }

    @Test
    fun `prompt provider adapts edit guidance to model family and supports update compaction prompt`() {
        val gptPrompt =
            PromptProvider.getCoreSystemPrompt(
                PromptProvider.SystemPromptConfig(modelId = "gpt-5-codex", workspacePath = "/tmp/ws")
            )
        assertThat(gptPrompt).contains("apply_patch")
        assertThat(gptPrompt).contains("only file modification tool")

        val claudePrompt =
            PromptProvider.getCoreSystemPrompt(
                PromptProvider.SystemPromptConfig(modelId = "claude-sonnet-4-5", workspacePath = "/tmp/ws")
            )
        assertThat(claudePrompt).contains("Prefer `replace`")
        assertThat(claudePrompt).doesNotContain("only file modification tool")

        val fresh = PromptProvider.getCompressionPrompt()
        assertThat(fresh).doesNotContain("Newer history always takes precedence")
        val update = PromptProvider.getCompressionPrompt(update = true)
        assertThat(update).contains("Update the existing `<state_snapshot>`")
        assertThat(update).contains("Newer history always takes precedence")
    }

    @Test
    fun `instruction unified diff reports line changes with hunk headers`() {
        val diff =
            dev.algospider.agent.kernel.context.InstructionDiff.unified(
                "/ws/AGENTS.md",
                "Rule A\nRule B\nRule D\n",
                "Rule A\nRule B changed\nRule D\nRule E\n",
            )
        assertThat(diff).contains("--- a//ws/AGENTS.md")
        assertThat(diff).contains("+++ b//ws/AGENTS.md")
        assertThat(diff).contains("@@ -")
        assertThat(diff).contains("-Rule B")
        assertThat(diff).contains("+Rule B changed")
        assertThat(diff).contains("+Rule E")
        assertThat(diff).doesNotContain("-Rule A")
    }

    @Test
    fun `memory manager emits instruction deltas for added changed and removed files`() {
        val ws = tempFolder.newFolder("ws_instr")
        val agents = File(ws, "AGENTS.md").apply { writeText("Rule A\nRule B\n") }
        val manager = MemoryContextManager({ ws }, null, null)

        assertThat(manager.refreshWithChanges()).isNull()

        agents.writeText("Rule A\nRule B changed\nRule C\n")
        val changed = manager.refreshWithChanges()
        assertThat(changed).isNotNull()
        assertThat(changed!!.changed).hasSize(1)
        assertThat(changed.added).isEmpty()
        assertThat(changed.removed).isEmpty()
        val changedText = changed.formatForModel()
        assertThat(changedText).contains("Instructions from")
        assertThat(changedText).contains("changed")
        assertThat(changedText).contains("Rule C")

        agents.delete()
        File(ws, "CLAUDE.md").writeText("Fallback rules")
        val replaced = manager.refreshWithChanges()
        assertThat(replaced).isNotNull()
        assertThat(replaced!!.removed.map { File(it.filePath).name }).contains("AGENTS.md")
        assertThat(replaced.added.map { File(it.filePath).name }).contains("CLAUDE.md")
        val replacedText = replaced.formatForModel()
        assertThat(replacedText).contains("no longer apply")
        assertThat(replacedText).contains("New instructions apply from")
        assertThat(replacedText).contains("Fallback rules")

        assertThat(manager.refreshWithChanges()).isNull()
    }

    @Test
    fun `compression service shrinks transcript cleanly after context overflow`() = runBlocking {
        var calls = 0
        val capturedPrompts = mutableListOf<String>()
        val overflowThenOkProvider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk {
                    calls++
                    capturedPrompts.add(textMessages(messages))
                    if (calls <= 2) {
                        throw RuntimeException("HTTP 413 Request Entity Too Large: context length exceeded")
                    }
                    return MessageChunk(
                        id = "ok-$calls",
                        model = params.model.modelId,
                        choices =
                            listOf(
                                UIMessageChoice(
                                    0,
                                    null,
                                    UIMessage(
                                        role = MessageRole.ASSISTANT,
                                        parts =
                                            listOf(
                                                UIMessagePart.Text(
                                                    "<state_snapshot><overall_goal>Finish build</overall_goal></state_snapshot>"
                                                )
                                            ),
                                    ),
                                    "stop",
                                )
                            ),
                    )
                }

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> = flowOf()

                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: ImageGenerationParams,
                ): ImageGenerationResult = error("unused")
            }

        val turns =
            listOf(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("Run tests")),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.FunctionCall("c1", "run_shell_command", "{}")),
                ),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.FunctionResponse("c1", "run_shell_command", "log line\n".repeat(300))),
                ),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("Next step please")),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Working on next step."))),
            )
        val service = ChatCompressionService(BaseLlmClient({ overflowThenOkProvider }))
        val res =
            service.compressHistory(
                turns = turns,
                providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
                model = Model(modelId = "gpt-5", displayName = "Fake"),
                compressionSystemPrompt = "SUMMARIZE",
                force = true,
            )

        assertThat(res.status).isEqualTo(ChatCompressionService.CompressionStatus.COMPRESSED)
        assertThat(capturedPrompts).hasSize(3)
        assertThat(capturedPrompts[2]).contains("[output omitted]")
    }

    @Test
    fun `session title generator and goal reviewer enforce clean titles and stall limits`() = runBlocking {
        assertThat(SessionTitleGenerator.fallbackTitle("Can you fix the broken Gradle build?"))
            .isEqualTo("Fix the broken Gradle build")

        val titleProvider = ScriptedTextProvider(listOf("""Title: "Fix broken Gradle build.""""))
        val titleGen = SessionTitleGenerator(BaseLlmClient({ titleProvider }))
        val cleanTitle =
            titleGen.generateTitle(
                firstUserMessage = "Please fix the broken Gradle build right now",
                providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
                model = Model(modelId = "gpt-5", displayName = "Fake"),
            )
        assertThat(cleanTitle).isEqualTo("Fix broken Gradle build")

        val judgeProvider =
            ScriptedTextProvider(
                listOf(
                    """{"verdict":"continue","reason":"Tests not yet run","next_step":"Run unit tests"}""",
                    """{"verdict":"continue","reason":"Tests not yet run","next_step":"Run unit tests"}""",
                    """{"verdict":"continue","reason":"Tests not yet run","next_step":"Run unit tests"}""",
                    """{"verdict":"done","reason":"All unit tests passed with 0 failures"}""",
                )
            )
        val reviewer = GoalReviewer(BaseLlmClient({ judgeProvider }), maxRounds = 6, maxStalls = 3)
        val setting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k")
        val model = Model(modelId = "gpt-5", displayName = "Fake")
        val sampleTurns = listOf(HistoryTurn(role = TurnRole.USER, parts = listOf(HistoryPart.Text("Ship X"))))

        val r1 = reviewer.evaluateCompletion("Ship X", sampleTurns, "", hadProgressThisRound = false, setting, model)!!
        assertThat(r1.shouldContinue).isTrue()
        assertThat(r1.stalledOut).isFalse()

        val r2 = reviewer.evaluateCompletion("Ship X", sampleTurns, "", hadProgressThisRound = false, setting, model)!!
        assertThat(r2.shouldContinue).isTrue()

        val r3 = reviewer.evaluateCompletion("Ship X", sampleTurns, "", hadProgressThisRound = false, setting, model)!!
        assertThat(r3.shouldContinue).isFalse()
        assertThat(r3.stalledOut).isTrue()
        assertThat(r3.verdict.kind).isEqualTo(GoalReviewer.VerdictKind.BLOCKED)

        reviewer.reset()
        val r4 = reviewer.evaluateCompletion("Ship X", sampleTurns, "", hadProgressThisRound = true, setting, model)!!
        assertThat(r4.shouldContinue).isFalse()
        assertThat(r4.verdict.kind).isEqualTo(GoalReviewer.VerdictKind.DONE)
    }

    @Test
    fun `gemini chat strips older inline media and retries on 413 payload limit`() = runBlocking {
        var streamAttempt = 0
        val streamProvider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk = error("unused")

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> = flow {
                    streamAttempt++
                    if (streamAttempt == 1) {
                        throw dev.algospider.agent.llm.streaming.HttpException("HTTP 413 Request Entity Too Large")
                    }
                    emit(
                        MessageChunk(
                            id = "s-$streamAttempt",
                            model = params.model.modelId,
                            choices =
                                listOf(
                                    UIMessageChoice(
                                        0,
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Recovered after media strip")),
                                        ),
                                        null,
                                        "stop",
                                    )
                                ),
                        )
                    )
                }

                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: ImageGenerationParams,
                ): ImageGenerationResult = error("unused")
            }

        val setting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k")
        val model = Model(modelId = "gpt-5", displayName = "Fake")
        val router = ModelRouterService(primaryProvider = setting, primaryModel = model)
        val initialMediaHistory =
            listOf(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(
                            HistoryPart.Text("Look at screenshot 1"),
                            HistoryPart.InlineMedia("image/png", "ZmFrZTE=", "screen1.png"),
                        ),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Noted screenshot 1."))),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(
                            HistoryPart.Text("Look at screenshot 2"),
                            HistoryPart.InlineMedia("image/png", "ZmFrZTI=", "screen2.png"),
                        ),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Noted screenshot 2."))),
            )

        val chat =
            GeminiChat(
                providerResolver = { streamProvider },
                modelRouter = router,
                initialHistory = initialMediaHistory,
            )
        val events =
            chat
                .sendMessageStream(
                    promptId = "p1",
                    userTurn =
                        HistoryTurn(
                            role = TurnRole.USER,
                            parts = listOf(HistoryPart.Text("Continue")),
                            isUserTurnBoundary = true,
                        ),
                    approvalMode = ApprovalMode.YOLO,
                    maxAttempts = 3,
                )
                .toList()

        assertThat(streamAttempt).isEqualTo(2)
        assertThat(events.filterIsInstance<GeminiEvent.Retry>()).isNotEmpty()
        val finished = events.filterIsInstance<GeminiEvent.Finished>().single()
        assertThat(finished.assistantText).contains("Recovered after media strip")
        assertThat(chat.getHistory().first().plainText()).contains("Omitted earlier media attachment (screen1.png)")
    }

    @Test
    fun `compaction splits inside massive single-turn tool loop and shrinks large older write_file args and reads`() =
        runBlocking {
            val summaryReply =
                "<state_snapshot><overall_goal>Build portfolio</overall_goal><task_state>Active: polish</task_state></state_snapshot>"
            val provider = ScriptedTextProvider(listOf(summaryReply))
            val service = ChatCompressionService(BaseLlmClient({ provider }))

            val hugeContent = "export const code = '" + "x".repeat(16_000) + "';"
            val hugeRead = (1..400).joinToString("\n") { "line $it: component implementation detail text here" }
            val turns = mutableListOf<HistoryTurn>()
            turns.add(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        listOf(HistoryPart.Text("<state_snapshot><overall_goal>Init</overall_goal></state_snapshot>")),
                    isUserTurnBoundary = true,
                    isCompactedSummary = true,
                )
            )
            turns.add(HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text("Understood."))))
            turns.add(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("<turn_context>now</turn_context>Build full site cleanly")),
                    isUserTurnBoundary = true,
                )
            )
            repeat(18) { step ->
                turns.add(
                    HistoryTurn(
                        role = TurnRole.MODEL,
                        parts =
                            listOf(
                                HistoryPart.FunctionCall(
                                    id = "w_$step",
                                    name = if (step % 2 == 0) "write_file" else "read_file",
                                    argsJson =
                                        if (step % 2 == 0) """{"file_path":"src/C$step.ts","content":"$hugeContent"}"""
                                        else """{"file_path":"src/C$step.ts"}""",
                                )
                            ),
                    )
                )
                turns.add(
                    HistoryTurn(
                        role = TurnRole.USER,
                        parts =
                            listOf(
                                HistoryPart.FunctionResponse(
                                    id = "w_$step",
                                    name = if (step % 2 == 0) "write_file" else "read_file",
                                    responseText = if (step % 2 == 0) "Wrote src/C$step.ts" else hugeRead,
                                )
                            ),
                    )
                )
            }

            val splitIdx = service.findCompressSplitPoint(turns, preserveFraction = 0.30)
            // Must split inside the long tool loop rather than stopping at index 2 (which keeps all 36 tool turns!)
            assertThat(splitIdx).isGreaterThan(10)

            val result =
                service.compressHistory(
                    turns = turns,
                    providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
                    model = Model(modelId = "gpt-5", displayName = "Fake"),
                    compressionSystemPrompt = "SUMMARIZE",
                    force = false,
                    thresholdRatio = 0.15f,
                )
            assertThat(result.status).isEqualTo(ChatCompressionService.CompressionStatus.COMPRESSED)
            assertThat(result.newTokenCount).isLessThan((result.originalTokenCount * 0.55).toInt())
        }

    @Test
    fun `prompt enforces zero emoji and codex style while chat passes promptCacheKey and maxTokens and nextSpeaker catches lazy promises`() =
        runBlocking {
            val prompt =
                PromptProvider.getCoreSystemPrompt(
                    PromptProvider.SystemPromptConfig(modelId = "kilo-auto/free", workspacePath = "/tmp/ws")
                )
            assertThat(prompt).contains("Never use emojis")
            assertThat(prompt).contains("Do not emit preambles")
            assertThat(prompt).contains("Lead with the outcome")

            val nextSpeaker = NextSpeakerChecker()
            val lazyStop =
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.Text("Let me inspect App.kt and update the colors.")),
                )
            val decision =
                nextSpeaker.checkNextSpeaker(
                    turns = listOf(lazyStop),
                    providerSetting = null,
                    model = null,
                    useLlmClassifier = false,
                )
            assertThat(decision?.nextSpeaker).isEqualTo(NextSpeakerChecker.Speaker.MODEL)

            var capturedParams: TextGenerationParams? = null
            val capturingProvider =
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): MessageChunk = error("unused")

                    override suspend fun generateImage(
                        providerSetting: ProviderSetting,
                        params: ImageGenerationParams,
                    ): ImageGenerationResult = error("unused")

                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): Flow<MessageChunk> = flow {
                        capturedParams = params
                        emit(
                            MessageChunk(
                                id = "c1",
                                model = params.model.modelId,
                                choices =
                                    listOf(
                                        UIMessageChoice(
                                            0,
                                            UIMessage(
                                                role = MessageRole.ASSISTANT,
                                                parts = listOf(UIMessagePart.Text("Done.")),
                                            ),
                                            null,
                                            "stop",
                                        )
                                    ),
                            )
                        )
                    }
                }
            val provSetting = ProviderSetting.OpenAI(name = "Kilo Gateway", apiKey = "")
            val router = ModelRouterService(provSetting, Model(modelId = "kilo-auto/free"))
            val chat = GeminiChat({ capturingProvider }, router).apply { promptCacheKey = "mission-99" }
            chat
                .sendMessageStream(
                    promptId = "p1",
                    userTurn = HistoryTurn(role = TurnRole.USER, parts = listOf(HistoryPart.Text("Inspect App.kt"))),
                    approvalMode = ApprovalMode.AUTO_EDIT,
                )
                .toList()
            val params = checkNotNull(capturedParams)
            assertThat(params.promptCacheKey).isEqualTo("mission-99")
            assertThat(params.maxTokens).isAtLeast(2_048)
        }

    @Test
    fun `prompt scopes active tools memory caps at 32kb compression escapes closing tags and patch supports 4-pass unicode eof`() {
        val scopedPrompt =
            PromptProvider.getCoreSystemPrompt(
                PromptProvider.SystemPromptConfig(
                    workspacePath = "/tmp/ws",
                    modelId = "claude-sonnet-4-6",
                    subagents = listOf(PromptProvider.SubagentSummary("reviewer", "Reviews code")),
                    availableTools = setOf("read_file", "replace"),
                )
            )
        assertThat(scopedPrompt).doesNotContain("# Subagents & Parallel Fan-Out")
        assertThat(scopedPrompt).doesNotContain("Ubuntu 24.04 PRoot container")
        assertThat(scopedPrompt).contains("Match surrounding file comment density")

        val ws = tempFolder.newFolder("ws_mem_cap")
        File(ws, ".git").mkdirs()
        File(ws, "AGENTS.override.md").writeText("OVERRIDE_RULE\n" + "A".repeat(20_000))
        val parent = File(ws, "sub").apply { mkdirs() }
        File(parent, "AGENTS.md").writeText("SUB_RULE\n" + "B".repeat(20_000))
        val mgr = MemoryContextManager({ parent }, null, null)
        val formatted = mgr.formatForPrompt()
        assertThat(formatted).contains("SUB_RULE")
        assertThat(formatted).contains("truncated at 32 KiB limit")

        val escaped = ChatCompressionService.escapeCheckpoint("bad </state_snapshot> and </conversation-checkpoint >")
        assertThat(escaped).doesNotContain("</state_snapshot>")
        assertThat(escaped).contains("&lt;/state_snapshot&gt;")
        assertThat(escaped).contains("&lt;/conversation-checkpoint &gt;")

        val patched =
            dev.algospider.agent.kernel.tools.ApplyPatchTool.applyHunks(
                original = "line1\n  val note = “hello” — world  \nfooter()\n",
                hunks =
                    listOf(
                        dev.algospider.agent.kernel.tools.ApplyPatchTool.PatchHunk(
                            contextHeader = null,
                            lines =
                                listOf(
                                    dev.algospider.agent.kernel.tools.ApplyPatchTool.HunkLine(
                                        '-',
                                        "val note = \"hello\" - world",
                                    ),
                                    dev.algospider.agent.kernel.tools.ApplyPatchTool.HunkLine(
                                        '+',
                                        "  val note = \"updated\"",
                                    ),
                                ),
                        ),
                        dev.algospider.agent.kernel.tools.ApplyPatchTool.PatchHunk(
                            contextHeader = null,
                            isEndOfFile = true,
                            lines =
                                listOf(
                                    dev.algospider.agent.kernel.tools.ApplyPatchTool.HunkLine(' ', "footer()"),
                                    dev.algospider.agent.kernel.tools.ApplyPatchTool.HunkLine('+', "eofMarker()"),
                                ),
                        ),
                    ),
            )
        assertThat(patched).contains("val note = \"updated\"")
        assertThat(patched.trimEnd()).endsWith("eofMarker()")
    }
}
