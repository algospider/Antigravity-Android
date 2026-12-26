@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.kernel.core.GeminiEvent
import dev.algospider.agent.kernel.core.Turn
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.ImageGenerationParams
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.TextGenerationParams
import dev.algospider.agent.mcp.McpDiscoveredTool
import dev.algospider.agent.terminal.runtime.BackgroundServerInfo
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.ShellResult
import dev.algospider.agent.workspace.GitEngine
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreStabilityRegressionTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class FakeShellBridge : ShellBridge {
        override val preferredMode: ShellMode = ShellMode.HOST_SH
        override val backgroundServers: List<BackgroundServerInfo> = emptyList()

        override fun getRecentTranscript(lines: Int): String = ""

        override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
            ShellResult(output = "ok", error = "", exitCode = 0, timedOut = false)

        override suspend fun startBackgroundServer(name: String, command: String, workDir: File): BackgroundServerInfo =
            BackgroundServerInfo(id = "srv-1", name = name, command = command, workDir = workDir.absolutePath)

        override fun stopBackgroundServer(id: String) = Unit
    }

    private class FakeBrowserBridge : BrowserBridge {
        override val state: BrowserUiState = BrowserUiState()

        override fun ensurePreviewStarted(): String = "http://127.0.0.1:8080/"

        override suspend fun agentNavigate(url: String): String = "Navigated to $url"

        override suspend fun agentEvaluateJs(script: String, statusLabel: String): String = "{}"
    }

    private class FakeMcpBridge : McpBridge {
        override fun getDiscoveredTools(): List<McpDiscoveredTool> = emptyList()

        override fun buildLlmTools(): List<Tool> = emptyList()
    }

    private fun buildKernel(
        workspaceDir: File,
        repoDir: File,
        onStream: (attempt: Int, messages: List<UIMessage>) -> List<MessageChunk>,
        onGenerate: (attempt: Int, messages: List<UIMessage>) -> MessageChunk = { _, _ ->
            MessageChunk(
                id = "gen-default",
                model = "fake-model",
                choices =
                    listOf(
                        UIMessageChoice(
                            index = 0,
                            delta = null,
                            message =
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts =
                                        listOf(
                                            UIMessagePart.Text(
                                                """{"goal":"complete task","progress":"done","findings":"ok","next_steps":"reply"}"""
                                            )
                                        ),
                                ),
                            finishReason = "stop",
                        )
                    ),
            )
        },
    ): Triple<DynamicAgentKernel, MissionRepository, MutableList<List<UIMessage>>> {
        val seenStreamRequests = mutableListOf<List<UIMessage>>()
        val streamAttempt = AtomicInteger(0)
        val genAttempt = AtomicInteger(0)
        val provider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk = onGenerate(genAttempt.getAndIncrement(), messages)

                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: ImageGenerationParams,
                ): ImageGenerationResult = error("unused")

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> = flow {
                    seenStreamRequests.add(messages)
                    val chunks = onStream(streamAttempt.getAndIncrement(), messages)
                    chunks.forEach { emit(it) }
                }
            }

        val missionRepo = MissionRepository(contextDir = repoDir)
        val gitEngine = GitEngine()
        val shellBridge = FakeShellBridge()
        val browserBridge = FakeBrowserBridge()
        val mcpBridge = FakeMcpBridge()
        val toolHub =
            DynamicToolHub(
                workspaceRootProvider = { workspaceDir },
                shellBridge = shellBridge,
                browserBridge = browserBridge,
                gitEngine = gitEngine,
                mcpBridge = mcpBridge,
                httpClient = OkHttpClient(),
            )
        val kernel =
            DynamicAgentKernel(
                providerResolver = { provider },
                missionRepo = missionRepo,
                toolHub = toolHub,
                workspaceRootProvider = { workspaceDir },
                gitEngine = gitEngine,
                shellBridge = shellBridge,
                browserBridge = browserBridge,
                mcpBridge = mcpBridge,
            )
        return Triple(kernel, missionRepo, seenStreamRequests)
    }

    private fun autoConfig(mode: AgentMode = AgentMode.FAST): AgentRunConfig =
        AgentRunConfig(
            providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
            model = Model(modelId = "fake-model", displayName = "Fake Model"),
            mode = mode,
            autonomyPolicy = AutonomyPolicy.FULL_AUTO,
            enabledGroups = ToolCapabilityGroup.entries.toSet(),
            thinkingMode = AgentThinkingMode.OFF,
            maxSteps = 8,
        )

    private fun textChunk(id: String, text: String, finishReason: String? = "stop"): MessageChunk =
        MessageChunk(
            id = id,
            model = "fake-model",
            choices =
                listOf(
                    UIMessageChoice(
                        index = 0,
                        delta = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))),
                        message = null,
                        finishReason = finishReason,
                    )
                ),
            usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
        )

    private fun toolChunk(id: String, callId: String, toolName: String, argsJson: String): MessageChunk =
        MessageChunk(
            id = id,
            model = "fake-model",
            choices =
                listOf(
                    UIMessageChoice(
                        index = 0,
                        delta =
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts =
                                    listOf(
                                        UIMessagePart.Tool(toolCallId = callId, toolName = toolName, input = argsJson)
                                    ),
                            ),
                        message = null,
                        finishReason = "tool_calls",
                    )
                ),
            usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
        )

    private suspend fun awaitTurnDone(repo: MissionRepository, missionId: String) {
        withTimeout(6_000) {
            while (true) {
                val m = repo.getMission(missionId)
                if (m != null && !m.isRunning && m.statusLabel != "Idle") break
                delay(15)
            }
        }
    }

    @Test
    fun `turn finalizeStream annotates malformed tool call truncated by MAX_TOKENS`() {
        val turn = Turn("prompt-trunc")
        turn.consumeChunk(
            MessageChunk(
                id = "c1",
                model = "fake-model",
                choices =
                    listOf(
                        UIMessageChoice(
                            index = 0,
                            delta =
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts =
                                        listOf(
                                            UIMessagePart.Tool(
                                                toolCallId = "call_trunc",
                                                toolName = "write_file",
                                                input = """{"file_path":"Main.kt","content":"incomplete""",
                                            )
                                        ),
                                ),
                            message = null,
                            finishReason = "MAX_TOKENS",
                        )
                    ),
            )
        )
        val finished = turn.finalizeStream() as GeminiEvent.Finished
        assertThat(finished.pendingCalls).hasSize(1)
        assertThat(finished.pendingCalls.single().parseError).contains("token limit mid-tool-call")
        assertThat(finished.pendingCalls.single().parseError).contains("Malformed JSON")
    }

    @Test
    fun `kernel surfaces malformed tool JSON and missing required args back to model instead of silent empty object`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_val")
            val repoDir = tempFolder.newFolder("repo_val")
            val (kernel, repo, seenRequests) =
                buildKernel(
                    workspaceDir = ws,
                    repoDir = repoDir,
                    onStream = { attempt, _ ->
                        when (attempt) {
                            0 -> listOf(toolChunk("c0", "call_bad_json", "read_file", """{"file_path":"""))
                            1 -> listOf(toolChunk("c1", "call_missing_arg", "read_file", """{}"""))
                            else -> listOf(textChunk("c2", "Understood validation errors."))
                        }
                    },
                )

            val mission = repo.createMission(workspaceId = "ws1", mode = AgentMode.FAST)
            kernel.startTurn(mission.id, "Read broken", emptyList(), emptyList(), autoConfig())
            awaitTurnDone(repo, mission.id)

            val finalMission = repo.getMission(mission.id)!!
            assertThat(finalMission.statusLabel).isEqualTo("Completed")
            assertThat(seenRequests).hasSize(3)
            val afterBadJson = seenRequests[1].flatMap { it.parts }.joinToString("\n") { it.toString() }
            assertThat(afterBadJson).contains("Malformed JSON")
            val afterMissingArg = seenRequests[2].flatMap { it.parts }.joinToString("\n") { it.toString() }
            assertThat(afterMissingArg).contains("file_path")
        }

    @Test
    fun `kernel auto compacts and retries seamlessly on CONTEXT_OVERFLOW instead of aborting`() = runBlocking {
        val ws = tempFolder.newFolder("ws_ovf")
        val repoDir = tempFolder.newFolder("repo_ovf")
        File(ws, "App.kt").writeText("fun app() = 1\n")
        File(ws, "Notes.kt").writeText("fun notes() = 2\n")

        val (kernel, repo, seenRequests) =
            buildKernel(
                workspaceDir = ws,
                repoDir = repoDir,
                onStream = { attempt, _ ->
                    when (attempt) {
                        0 -> listOf(toolChunk("c0", "r1", "read_file", """{"file_path":"App.kt"}"""))
                        1 -> listOf(toolChunk("c1", "r2", "read_file", """{"file_path":"Notes.kt"}"""))
                        2 ->
                            throw RuntimeException(
                                "HTTP 400: This model's maximum context length is 8192 tokens. Please reduce the length of the messages."
                            )
                        else -> listOf(textChunk("c3", "Recovered after compaction."))
                    }
                },
            )

        val mission = repo.createMission(workspaceId = "ws2", mode = AgentMode.FAST)
        kernel.startTurn(mission.id, "Inspect files", emptyList(), emptyList(), autoConfig())
        awaitTurnDone(repo, mission.id)

        val finalMission = repo.getMission(mission.id)!!
        assertThat(finalMission.statusLabel).isEqualTo("Completed")
        assertThat(seenRequests.size).isAtLeast(4)
        val outputs =
            finalMission.timeline.filterIsInstance<TimelineEntry.NarrativeEntry>().joinToString("\n") { it.markdown }
        assertThat(outputs).contains("Recovered after compaction.")
    }

    @Test
    fun `kernel updates live todo state so write_todos completed mid turn skips extra NextSpeakerChecker LLM call`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_todo")
            val repoDir = tempFolder.newFolder("repo_todo")
            val generateCalls = AtomicInteger(0)

            val (kernel, repo, _) =
                buildKernel(
                    workspaceDir = ws,
                    repoDir = repoDir,
                    onStream = { attempt, _ ->
                        when (attempt) {
                            0 ->
                                listOf(
                                    toolChunk(
                                        "c0",
                                        "t1",
                                        "write_todos",
                                        """{"todos":[{"title":"Finish verification","state":"completed"}]}""",
                                    )
                                )
                            // Short response (< 400 chars) would trigger NextSpeakerChecker if todos still looked
                            // pending.
                            else -> listOf(textChunk("c1", "Done."))
                        }
                    },
                    onGenerate = { _, _ ->
                        generateCalls.incrementAndGet()
                        error("NextSpeakerChecker LLM call must not fire when live todos are all completed")
                    },
                )

            val mission = repo.createMission(workspaceId = "ws3", mode = AgentMode.FAST)
            repo.update(mission.id) {
                it.copy(
                    tasks =
                        listOf(TaskItem(id = "task-1", title = "Finish verification", state = TaskState.IN_PROGRESS))
                )
            }

            kernel.startTurn(mission.id, "Wrap up tasks", emptyList(), emptyList(), autoConfig())
            awaitTurnDone(repo, mission.id)

            val finalMission = repo.getMission(mission.id)!!
            assertThat(finalMission.statusLabel).isEqualTo("Completed")
            assertThat(generateCalls.get()).isEqualTo(0)
        }
}
