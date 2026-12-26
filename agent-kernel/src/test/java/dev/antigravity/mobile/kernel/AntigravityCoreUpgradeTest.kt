@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel

import com.google.common.truth.Truth.assertThat
import dev.antigravity.mobile.browser.BrowserConsoleEntry
import dev.antigravity.mobile.browser.BrowserUiState
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.services.ModelRouterService
import dev.antigravity.mobile.kernel.skills.SkillManager
import dev.antigravity.mobile.kernel.tools.ToolRegistry
import dev.antigravity.mobile.llm.core.MessageRole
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
import dev.antigravity.mobile.mcp.McpDiscoveredTool
import dev.antigravity.mobile.terminal.runtime.BackgroundServerInfo
import dev.antigravity.mobile.terminal.runtime.ShellMode
import dev.antigravity.mobile.terminal.runtime.ShellResult
import dev.antigravity.mobile.workspace.GitEngine
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AntigravityCoreUpgradeTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `ToolRegistry parseArgsObject repairs markdown fences and prose-wrapped JSON`() {
        val fenced = "```json\n{\"focus\":\"Running unit tests\",\"count\":3}\n```"
        val parsedFenced = ToolRegistry.parseArgsObject(fenced)
        assertThat(parsedFenced["focus"]?.toString()).contains("Running unit tests")

        val noisy = "Here are the arguments: {\"file_path\": \"src/Main.kt\"} thanks!"
        val parsedNoisy = ToolRegistry.parseArgsObject(noisy)
        assertThat(parsedNoisy["file_path"]?.toString()).contains("src/Main.kt")
    }

    @Test
    fun `ModelRouterService forSubagentOverride resolves matching or explicit model override`() {
        val primaryModel = Model(modelId = "gemini-2.5-pro", displayName = "Gemini Pro")
        val fastModel = Model(modelId = "gemini-2.5-flash", displayName = "Gemini Flash")
        val providerSetting =
            ProviderSetting.Google(name = "Google", apiKey = "k", models = listOf(primaryModel, fastModel))
        val router = ModelRouterService(providerSetting, primaryModel)

        assertThat(router.forSubagentOverride(null).selectActiveTarget(ApprovalMode.DEFAULT).model.modelId)
            .isEqualTo("gemini-2.5-pro")
        assertThat(
                router
                    .forSubagentOverride("gemini-2.5-flash")
                    .selectActiveTarget(ApprovalMode.DEFAULT)
                    .model
                    .displayName
            )
            .isEqualTo("Gemini Flash")
        assertThat(
                router
                    .forSubagentOverride("gemini-2.5-flash-lite")
                    .selectActiveTarget(ApprovalMode.DEFAULT)
                    .model
                    .modelId
            )
            .isEqualTo("gemini-2.5-flash-lite")
    }

    @Test
    fun `SkillManager exposes built-in workflow skills including brainstorming, frontend-ui-craft, and code-review`() {
        val ws = tempFolder.newFolder("ws_skills")
        val mgr = SkillManager({ ws })
        val names = mgr.discoverSkills().map { it.name }
        assertThat(names)
            .containsAtLeast(
                "systematic-debugging",
                "verification-before-completion",
                "android-mobile-engineering",
                "brainstorming-and-planning",
                "frontend-ui-craft",
                "code-review",
            )
    }

    @Test
    fun `chronological timeline splits pre-tool and post-tool prose, reuses TaskBoardEntry in place, updates focus, and enforces verification gate`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_chrono")
            val repoDir = tempFolder.newFolder("repo_chrono")
            File(ws, "App.kt").writeText("fun greet() = \"hi\"\n")

            val stepRequests = mutableListOf<List<UIMessage>>()
            var shellRan = false

            val provider = buildFakeProvider { messages, _ ->
                val idx = stepRequests.size
                stepRequests.add(messages)
                when (idx) {
                    0 ->
                        listOf(
                            UIMessagePart.Text("Let me inspect App.kt and initialize steps."),
                            UIMessagePart.Tool(
                                toolCallId = "f1",
                                toolName = "update_focus",
                                input = """{"focus":"Inspecting App source file"}""",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "t1",
                                toolName = "write_todos",
                                input =
                                    """{"todos":[{"title":"Inspect App.kt","state":"in_progress"},{"title":"Edit and verify","state":"pending"}]}""",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "r1",
                                toolName = "read_file",
                                input = """{"file_path":"App.kt"}""",
                            ),
                        )
                    1 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "t2",
                                toolName = "write_todos",
                                input =
                                    """{"todos":[{"title":"Inspect App.kt","state":"completed"},{"title":"Edit and verify","state":"in_progress"}]}""",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "w1",
                                toolName = "write_file",
                                input = """{"file_path":"App.kt","content":"fun greet() = \"hello\"\n"}""",
                            ),
                        )
                    // Model prematurely tries to finish without running verification after editing App.kt!
                    2 -> listOf(UIMessagePart.Text("Edited App.kt."))
                    // Verification gate nudge triggers turn 3: model now runs shell verification.
                    3 -> {
                        val lastUser =
                            messages
                                .lastOrNull { it.role == MessageRole.USER }
                                ?.parts
                                ?.filterIsInstance<UIMessagePart.Text>()
                                ?.joinToString("\n") { it.text }
                                .orEmpty()
                        assertThat(lastUser).contains("Verification gate:")
                        assertThat(lastUser).contains("App.kt")
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "t3",
                                toolName = "write_todos",
                                input =
                                    """{"todos":[{"title":"Inspect App.kt","state":"completed"},{"title":"Edit and verify","state":"completed"}]}""",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "sh1",
                                toolName = "run_shell_command",
                                input = """{"command":"echo PASS_CHECK","description":"Verify edit"}""",
                            ),
                        )
                    }
                    else -> listOf(UIMessagePart.Text("Verified App.kt with PASS_CHECK."))
                }
            }

            val (kernel, repo) = buildTestKernel(ws, repoDir, provider, onShell = { shellRan = true })
            val mission = repo.createMission("w1", "Chrono & Gate")
            val cfg =
                AgentRunConfig(
                    providerSetting = ProviderSetting.Google(name = "g", apiKey = "k"),
                    model = Model(modelId = "gemini-2.5-flash", displayName = "Gemini Flash"),
                    mode = AgentMode.AUTONOMOUS,
                    autonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
                    enabledGroups = ToolCapabilityGroup.entries.toSet(),
                    thinkingMode = AgentThinkingMode.OFF,
                    approvalModeOverride = ApprovalMode.AUTO_EDIT,
                    enableNextSpeakerCheck = false,
                    enableVerificationGate = true,
                )

            kernel.startTurn(mission.id, "Update greet()", emptyList(), emptyList(), cfg)
            repeat(100) {
                val cur = repo.getMission(mission.id)
                if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
                delay(40)
            }

            val done = repo.getMission(mission.id)!!
            assertThat(shellRan).isTrue()
            val boards = done.timeline.filterIsInstance<TimelineEntry.TaskBoardEntry>()
            assertThat(boards).hasSize(1)
            assertThat(boards.single().tasks.map { it.state }).containsExactly(TaskState.COMPLETED, TaskState.COMPLETED)

            val narratives = done.timeline.filterIsInstance<TimelineEntry.NarrativeEntry>()
            assertThat(narratives.size).isAtLeast(2)
            assertThat(narratives.first().markdown).contains("Let me inspect App.kt")
            assertThat(narratives.last().markdown).contains("Verified App.kt with PASS_CHECK.")

            val shIdx =
                done.timeline.indexOfLast { it is TimelineEntry.ToolStepEntry && it.toolName == "run_shell_command" }
            val finalNarIdx = done.timeline.indexOfLast { it is TimelineEntry.NarrativeEntry }
            assertThat(finalNarIdx).isGreaterThan(shIdx)

            val readStep = done.timeline.filterIsInstance<TimelineEntry.ToolStepEntry>().first { it.toolCallId == "r1" }
            assertThat(readStep.inputJson).contains("App.kt")
        }

    @Test
    fun `dispatch_parallel_agents executes read-only subagents concurrently with distinct timeline entries and reads browser_console_logs`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_parallel")
            val repoDir = tempFolder.newFolder("repo_parallel")
            File(ws, "index.html").writeText("<html><body><h1>Hi</h1></body></html>")

            val logs =
                listOf(
                    BrowserConsoleEntry("LOG", "Loaded boot script", "app.js", 4, "12:00:01"),
                    BrowserConsoleEntry("ERROR", "Uncaught ReferenceError: foo", "app.js", 12, "12:00:02"),
                )
            val consoleSeen = mutableListOf<String>()
            var parentTurn = 0

            val provider = buildFakeProvider { messages, params ->
                val sysText =
                    messages
                        .filter { it.role == MessageRole.SYSTEM }
                        .flatMap { it.parts }
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                when {
                    sysText.contains("Codebase Investigator") ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "sub_ci_${System.nanoTime()}",
                                toolName = "complete_task",
                                input = """{"report":"Mapped index.html DOM structure cleanly."}""",
                            )
                        )
                    sysText.contains("Researcher") ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "sub_res_${System.nanoTime()}",
                                toolName = "complete_task",
                                input = """{"report":"Verified semantic headings and contrast standards."}""",
                            )
                        )
                    else -> {
                        when (parentTurn++) {
                            0 ->
                                listOf(
                                    UIMessagePart.Tool(
                                        toolCallId = "par_1",
                                        toolName = "dispatch_parallel_agents",
                                        input =
                                            """{"tasks":[{"agent_name":"codebase_investigator","prompt":"Map index.html"},{"agent_name":"researcher","prompt":"Check web standards"}]}""",
                                    ),
                                    UIMessagePart.Tool(
                                        toolCallId = "con_1",
                                        toolName = "browser_console_logs",
                                        input = """{"level":"ERROR","limit":10}""",
                                    ),
                                )
                            else -> {
                                messages
                                    .flatMap { it.parts }
                                    .filterIsInstance<UIMessagePart.Tool>()
                                    .flatMap { it.output }
                                    .filterIsInstance<UIMessagePart.Text>()
                                    .forEach { consoleSeen.add(it.text) }
                                listOf(UIMessagePart.Text("Parallel research and console audit completed."))
                            }
                        }
                    }
                }
            }

            val (kernel, repo) = buildTestKernel(ws, repoDir, provider, browserLogs = logs)
            val mission = repo.createMission("w1", "Parallel Subagents")
            val cfg =
                AgentRunConfig(
                    providerSetting = ProviderSetting.Google(name = "g", apiKey = "k"),
                    model = Model(modelId = "gemini-2.5-flash", displayName = "Gemini Flash"),
                    mode = AgentMode.AUTONOMOUS,
                    autonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
                    enabledGroups = ToolCapabilityGroup.entries.toSet(),
                    thinkingMode = AgentThinkingMode.OFF,
                    approvalModeOverride = ApprovalMode.AUTO_EDIT,
                    enableNextSpeakerCheck = false,
                    enableVerificationGate = false,
                )

            kernel.startTurn(mission.id, "Audit HTML and console", emptyList(), emptyList(), cfg)
            repeat(100) {
                val cur = repo.getMission(mission.id)
                if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
                delay(40)
            }

            val done = repo.getMission(mission.id)!!
            val subEntries = done.timeline.filterIsInstance<TimelineEntry.SubagentEntry>()
            assertThat(subEntries.map { it.role }).containsExactly("codebase_investigator", "researcher")
            assertThat(subEntries.map { it.runId }.distinct()).hasSize(2)
            assertThat(consoleSeen.joinToString("\n")).contains("Uncaught ReferenceError: foo")
            assertThat(consoleSeen.joinToString("\n")).contains("Mapped index.html DOM structure cleanly.")
            assertThat(consoleSeen.joinToString("\n")).contains("Verified semantic headings")
        }

    private fun buildFakeProvider(
        onStream: (List<UIMessage>, TextGenerationParams) -> List<UIMessagePart>
    ): Provider<ProviderSetting> =
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

            override suspend fun getBalance(providerSetting: ProviderSetting): String = ""

            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): MessageChunk =
                MessageChunk(
                    id = "txt",
                    model = params.model.modelId,
                    choices =
                        listOf(
                            UIMessageChoice(
                                0,
                                null,
                                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("{}"))),
                                "stop",
                            )
                        ),
                )

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<MessageChunk> {
                val parts = onStream(messages, params)
                val finishReason = if (parts.any { it is UIMessagePart.Tool }) "tool_calls" else "stop"
                return flowOf(
                    MessageChunk(
                        id = "s_${System.nanoTime()}",
                        model = params.model.modelId,
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta = UIMessage(role = MessageRole.ASSISTANT, parts = parts),
                                    message = null,
                                    finishReason = finishReason,
                                )
                            ),
                    )
                )
            }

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

    private fun buildTestKernel(
        ws: File,
        repoDir: File,
        provider: Provider<ProviderSetting>,
        onShell: (suspend (String) -> Unit)? = null,
        browserLogs: List<BrowserConsoleEntry> = emptyList(),
    ): Pair<DynamicAgentKernel, MissionRepository> {
        val shell =
            object : ShellBridge {
                override val preferredMode = ShellMode.HOST_SH
                override val backgroundServers = emptyList<BackgroundServerInfo>()

                override fun getRecentTranscript(lines: Int) = ""

                override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult {
                    onShell?.invoke(command)
                    return ShellResult(output = "executed: $command", error = "", exitCode = 0, timedOut = false)
                }

                override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                    BackgroundServerInfo("bg1", name, command, workDir.absolutePath, true, emptyList())

                override fun stopBackgroundServer(id: String) {}
            }
        val browser =
            object : BrowserBridge {
                override val state = BrowserUiState(consoleLogs = browserLogs)

                override fun ensurePreviewStarted() = "http://127.0.0.1:8080"

                override suspend fun agentNavigate(url: String) = "ok"

                override suspend fun agentEvaluateJs(script: String, statusLabel: String) = "ok"
            }
        val mcp =
            object : McpBridge {
                override fun getDiscoveredTools() = emptyList<McpDiscoveredTool>()

                override fun buildLlmTools() = emptyList<dev.antigravity.mobile.llm.models.Tool>()
            }
        val repo = MissionRepository(repoDir)
        val gitEngine = GitEngine()
        val toolHub = DynamicToolHub({ ws }, shell, browser, gitEngine, mcp, OkHttpClient())
        val kernel = DynamicAgentKernel({ provider }, repo, toolHub, { ws }, gitEngine, shell, browser, mcp)
        return kernel to repo
    }
}
