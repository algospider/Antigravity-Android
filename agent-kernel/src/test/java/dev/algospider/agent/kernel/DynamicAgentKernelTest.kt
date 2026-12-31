@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.browser.BrowserUiState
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DynamicAgentKernelTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private class FakeShellBridge : ShellBridge {
        override val preferredMode: ShellMode = ShellMode.HOST_SH
        override val backgroundServers: List<BackgroundServerInfo> = emptyList()

        override fun getRecentTranscript(lines: Int): String = "READY_PORT_8080\n"

        override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
            ShellResult(output = "ok: $command", error = "", exitCode = 0, timedOut = false)

        override suspend fun startBackgroundServer(name: String, command: String, workDir: File): BackgroundServerInfo =
            BackgroundServerInfo(id = "srv-1", name = name, command = command, workDir = workDir.absolutePath)

        override fun stopBackgroundServer(id: String) = Unit
    }

    private class FakeBrowserBridge : BrowserBridge {
        override val state: BrowserUiState = BrowserUiState(currentUrl = "http://127.0.0.1:8080/")

        override fun ensurePreviewStarted(): String = "http://127.0.0.1:8080/"

        override suspend fun agentNavigate(url: String): String = "Navigated to $url"

        override suspend fun agentEvaluateJs(script: String, statusLabel: String): String = """{"ok":true}"""
    }

    private class FakeMcpBridge : McpBridge {
        override fun getDiscoveredTools(): List<McpDiscoveredTool> = emptyList()

        override fun buildLlmTools(): List<Tool> = emptyList()
    }

    private fun createKernel(
        workspaceDir: File,
        repoDir: File,
        scriptedSteps: MutableList<List<MessageChunk>>,
    ): Triple<DynamicAgentKernel, MissionRepository, List<List<UIMessage>>> {
        val seenRequests = mutableListOf<List<UIMessage>>()
        val fakeProvider =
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
                    seenRequests.add(messages)
                    val chunks = scriptedSteps.removeAt(0)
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
                providerResolver = { fakeProvider },
                missionRepo = missionRepo,
                toolHub = toolHub,
                workspaceRootProvider = { workspaceDir },
                gitEngine = gitEngine,
                shellBridge = shellBridge,
                browserBridge = browserBridge,
                mcpBridge = mcpBridge,
            )
        return Triple(kernel, missionRepo, seenRequests)
    }

    private fun testRunConfig(
        mode: AgentMode = AgentMode.FAST,
        autonomyPolicy: AutonomyPolicy = AutonomyPolicy.ASK_MUTATIONS,
    ): AgentRunConfig =
        AgentRunConfig(
            providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
            model = Model(modelId = "fake-model", displayName = "Fake Model"),
            mode = mode,
            autonomyPolicy = autonomyPolicy,
            enabledGroups = ToolCapabilityGroup.entries.toSet(),
            thinkingMode = AgentThinkingMode.AUTO,
            maxSteps = 6,
        )

    @Test
    fun startTurn_suspendsOnNeedsYouGate_executesApprovedEdit_publishesArtifact_andPersists() {
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws_approve")
            val repoDir = tempFolder.newFolder("repo_approve")

            val step1Chunks =
                listOf(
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
                                                    UIMessagePart.Reasoning("Planning the file update."),
                                                    UIMessagePart.Tool(
                                                        toolCallId = "call_write_1",
                                                        toolName = "write_file",
                                                        input =
                                                            """{"path":"app.txt","content":"hello antigravity\nline two\n"}""",
                                                    ),
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                        usage = TokenUsage(promptTokens = 10, completionTokens = 20, totalTokens = 30),
                    )
                )
            val step2Chunks =
                listOf(
                    MessageChunk(
                        id = "c2",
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
                                                        toolCallId = "call_art_1",
                                                        toolName = "publish_artifact",
                                                        input =
                                                            """{"kind":"WALKTHROUGH","title":"Done Summary","markdown":"## Verified\nWrote app.txt"}""",
                                                    ),
                                                    UIMessagePart.Text("Created app.txt and published walkthrough."),
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                        usage = TokenUsage(promptTokens = 15, completionTokens = 10, totalTokens = 25),
                    )
                )
            val step3Chunks =
                listOf(
                    MessageChunk(
                        id = "c3",
                        model = "fake-model",
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Mission complete.")),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                        usage = TokenUsage(promptTokens = 5, completionTokens = 5, totalTokens = 10),
                    )
                )

            val (kernel, repo, seenRequests) =
                createKernel(
                    workspaceDir = workspaceDir,
                    repoDir = repoDir,
                    scriptedSteps = mutableListOf(step1Chunks, step2Chunks, step3Chunks),
                )
            val mission = repo.createMission(workspaceId = "ws1", title = "Test", mode = AgentMode.AUTONOMOUS)

            kernel.startTurn(
                missionId = mission.id,
                promptText = "Create app.txt",
                attachments = emptyList(),
                extraParts = emptyList(),
                config = testRunConfig(),
            )

            // Kernel must pause on NeedsYou before touching disk
            val gate =
                withTimeout(5_000) {
                    while (kernel.needsYouGates.value.isEmpty()) {
                        delay(15)
                    }
                    kernel.needsYouGates.value.first()
                }
            assertThat(gate).isInstanceOf(NeedsYouGate.ToolApproval::class.java)
            val toolGate = gate as NeedsYouGate.ToolApproval
            assertThat(toolGate.toolName).isEqualTo("write_file")
            assertThat(toolGate.diffPreview).contains("+hello antigravity")
            assertThat(File(workspaceDir, "app.txt").exists()).isFalse()

            kernel.submitDecision(gate.gateId, ApprovalDecision.ApproveOnce)

            val completedMission =
                withTimeout(5_000) {
                    while (true) {
                        val m = repo.getMission(mission.id)
                        if (m != null && !m.isRunning && m.statusLabel == "Completed") return@withTimeout m
                        delay(15)
                    }
                    error("unreachable")
                }

            assertThat(File(workspaceDir, "app.txt").readText()).contains("hello antigravity")
            assertThat(completedMission.artifacts).hasSize(1)
            assertThat(completedMission.artifacts.first().kind).isEqualTo(ArtifactKind.WALKTHROUGH)
            assertThat(completedMission.totalTokens).isEqualTo(65)
            assertThat(seenRequests).hasSize(3)

            // JSON persistence roundtrip
            val reloadedRepo = MissionRepository(contextDir = repoDir)
            val reloaded = reloadedRepo.getMission(mission.id)
            assertThat(reloaded).isNotNull()
            assertThat(reloaded!!.statusLabel).isEqualTo("Completed")
            assertThat(reloaded.artifacts.map { it.title }).containsExactly("Done Summary")
        }
    }

    @Test
    fun startTurn_denyingNeedsYouGate_skipsDiskWriteAndRecordsDeniedStep() {
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws_deny")
            val repoDir = tempFolder.newFolder("repo_deny")

            val step1Chunks =
                listOf(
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
                                                        toolCallId = "call_write_deny",
                                                        toolName = "write_file",
                                                        input =
                                                            """{"path":"blocked.txt","content":"should not exist"}""",
                                                    )
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                    )
                )
            val step2Chunks =
                listOf(
                    MessageChunk(
                        id = "c2",
                        model = "fake-model",
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Understood, skipped write.")),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                    )
                )

            val (kernel, repo, _) =
                createKernel(
                    workspaceDir = workspaceDir,
                    repoDir = repoDir,
                    scriptedSteps = mutableListOf(step1Chunks, step2Chunks),
                )
            val mission = repo.createMission(workspaceId = "ws2", title = "DenyTest", mode = AgentMode.PLANNING)

            kernel.startTurn(
                missionId = mission.id,
                promptText = "Try write",
                attachments = emptyList(),
                extraParts = emptyList(),
                config = testRunConfig(),
            )

            val gate =
                withTimeout(5_000) {
                    while (kernel.needsYouGates.value.isEmpty()) delay(15)
                    kernel.needsYouGates.value.first()
                }
            kernel.submitDecision(gate.gateId, ApprovalDecision.Deny("User blocked mutation"))

            val finished =
                withTimeout(5_000) {
                    while (true) {
                        val m = repo.getMission(mission.id)
                        if (m != null && !m.isRunning && m.statusLabel == "Completed") return@withTimeout m
                        delay(15)
                    }
                    error("unreachable")
                }

            assertThat(File(workspaceDir, "blocked.txt").exists()).isFalse()
            val toolSteps = finished.timeline.filterIsInstance<TimelineEntry.ToolStepEntry>()
            assertThat(toolSteps).hasSize(1)
            assertThat(toolSteps.first().status).isEqualTo(ToolStepStatus.DENIED)
        }
    }

    @Test
    fun contextAssembler_expandsSlashPromptsAndAttachments() {
        val expanded = DynamicContextAssembler.expandSlashPrompt("/plan Add OAuth callback")
        assertThat(expanded).contains("publish_artifact")
        assertThat(expanded).contains("Add OAuth callback")

        val bundled =
            DynamicContextAssembler.buildPromptWithContext(
                userText = "Check build",
                attachments =
                    listOf(
                        ContextAttachment("1", ContextAttachmentKind.FILE, "Main.kt", refPath = "Main.kt"),
                        ContextAttachment("2", ContextAttachmentKind.TERMINAL, "Terminal"),
                    ),
                readFile = { "fun main() = Unit" },
                readTerminal = { "\u001B[31mFAIL\u001B[0m exit 1" },
                readBrowserState = { "" },
                readGitSummary = { null },
            )
        assertThat(bundled).contains("<attached_context>")
        assertThat(bundled).contains("fun main() = Unit")
        assertThat(bundled).contains("FAIL exit 1")
    }

    @Test
    fun autonomousMode_autoApprovesAllToolsWithoutAskingUser() {
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws_auto")
            val repoDir = tempFolder.newFolder("repo_auto")

            val step1Chunks =
                listOf(
                    MessageChunk(
                        id = "a1",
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
                                                        toolCallId = "call_auto_write",
                                                        toolName = "write_file",
                                                        input = """{"path":"auto.txt","content":"zero prompt edit"}""",
                                                    ),
                                                    UIMessagePart.Tool(
                                                        toolCallId = "call_auto_shell",
                                                        toolName = "run_shell_command",
                                                        input = """{"command":"echo auto_shell_ok"}""",
                                                    ),
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                    )
                )
            val step2Chunks =
                listOf(
                    MessageChunk(
                        id = "a2",
                        model = "fake-model",
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Autonomous work complete.")),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                    )
                )

            val (kernel, repo, _) =
                createKernel(
                    workspaceDir = workspaceDir,
                    repoDir = repoDir,
                    scriptedSteps = mutableListOf(step1Chunks, step2Chunks),
                )
            val mission = repo.createMission(workspaceId = "ws_auto", title = "Auto", mode = AgentMode.AUTONOMOUS)

            kernel.startTurn(
                missionId = mission.id,
                promptText = "Create auto.txt and run echo",
                attachments = emptyList(),
                extraParts = emptyList(),
                config = testRunConfig(mode = AgentMode.AUTONOMOUS, autonomyPolicy = AutonomyPolicy.ASK_MUTATIONS),
            )

            val done =
                withTimeout(5_000) {
                    while (true) {
                        val m = repo.getMission(mission.id)
                        assertThat(kernel.needsYouGates.value).isEmpty()
                        if (m != null && !m.isRunning && m.statusLabel == "Completed") return@withTimeout m
                        delay(15)
                    }
                    error("unreachable")
                }

            assertThat(File(workspaceDir, "auto.txt").readText()).isEqualTo("zero prompt edit")
            val steps = done.timeline.filterIsInstance<TimelineEntry.ToolStepEntry>()
            assertThat(steps).hasSize(2)
            assertThat(steps.all { it.status == ToolStepStatus.COMPLETED }).isTrue()
        }
    }

    @Test
    fun queuedPrompts_runSequentiallyInOrder_andSecondMissionRunsConcurrently() {
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws_q")
            val repoDir = tempFolder.newFolder("repo_q")
            val turnGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val turnCounter = java.util.concurrent.atomic.AtomicInteger(0)

            val gatedProvider =
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): MessageChunk =
                        MessageChunk(
                            id = "g-txt",
                            model = "fake-model",
                            choices =
                                listOf(
                                    UIMessageChoice(
                                        0,
                                        null,
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts =
                                                listOf(
                                                    UIMessagePart.Text("""{"next_speaker":"user","reasoning":"done"}""")
                                                ),
                                        ),
                                        "stop",
                                    )
                                ),
                        )

                    override suspend fun generateImage(
                        providerSetting: ProviderSetting,
                        params: ImageGenerationParams,
                    ): ImageGenerationResult = error("unused")

                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): Flow<MessageChunk> = flow {
                        val idx = turnCounter.incrementAndGet()
                        val lastUser =
                            messages
                                .lastOrNull { it.role == MessageRole.USER }
                                ?.parts
                                ?.filterIsInstance<UIMessagePart.Text>()
                                ?.joinToString(" ") { it.text }
                                .orEmpty()
                        if (lastUser.contains("First task")) {
                            firstStarted.complete(Unit)
                            turnGate.await()
                        }
                        emit(
                            MessageChunk(
                                id = "q$idx",
                                model = "fake-model",
                                choices =
                                    listOf(
                                        UIMessageChoice(
                                            index = 0,
                                            delta =
                                                UIMessage(
                                                    role = MessageRole.ASSISTANT,
                                                    parts = listOf(UIMessagePart.Text("Handled turn $idx")),
                                                ),
                                            message = null,
                                            finishReason = "stop",
                                        )
                                    ),
                            )
                        )
                    }
                }

            val repo = MissionRepository(contextDir = repoDir)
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
                    providerResolver = { gatedProvider },
                    missionRepo = repo,
                    toolHub = toolHub,
                    workspaceRootProvider = { workspaceDir },
                    gitEngine = gitEngine,
                    shellBridge = shellBridge,
                    browserBridge = browserBridge,
                    mcpBridge = mcpBridge,
                )

            val m1 = repo.createMission(workspaceId = "ws_q", title = "Chat 1", mode = AgentMode.AUTONOMOUS)
            val m2 = repo.createMission(workspaceId = "ws_q", title = "Chat 2", mode = AgentMode.AUTONOMOUS)
            val autoCfg = testRunConfig(mode = AgentMode.AUTONOMOUS, autonomyPolicy = AutonomyPolicy.FULL_AUTO)

            kernel.startTurn(m1.id, "First task", emptyList(), emptyList(), autoCfg)
            withTimeout(4_000) { firstStarted.await() }
            // Enqueue follow-up messages while Mission 1 is actively running
            kernel.startTurn(m1.id, "Queued second", emptyList(), emptyList(), autoCfg)
            kernel.startTurn(m1.id, "Queued third", emptyList(), emptyList(), autoCfg)
            assertThat(kernel.queuedPrompts.value[m1.id]).hasSize(2)

            // Launch Mission 2 concurrently in background while Mission 1 is blocked on turnGate!
            kernel.startTurn(m2.id, "Parallel second chat", emptyList(), emptyList(), autoCfg)
            withTimeout(4_000) { while (repo.getMission(m2.id)?.statusLabel != "Completed") delay(15) }
            // Mission 1 is still running independently in background!
            assertThat(repo.getMission(m1.id)?.isRunning).isTrue()

            // Release Mission 1 and verify both queued messages execute sequentially in FIFO order
            turnGate.complete(Unit)
            withTimeout(6_000) {
                while (
                    kernel.queuedPrompts.value[m1.id]?.isNotEmpty() == true ||
                        repo.getMission(m1.id)?.isRunning == true ||
                        (repo.getMission(m1.id)?.timeline?.count { it is TimelineEntry.PromptEntry } ?: 0) < 3
                ) {
                    delay(20)
                }
            }
            val promptOrder =
                repo.getMission(m1.id)!!.timeline.filterIsInstance<TimelineEntry.PromptEntry>().map { it.text }
            assertThat(promptOrder).containsExactly("First task", "Queued second", "Queued third").inOrder()
        }
    }

    @Test
    fun `timeline tracker preserves elapsed reasoning duration across content and tool boundaries`() {
        val tracker = TimelineSegmentTracker(turnStartMs = System.currentTimeMillis() - 50L)
        assertThat(tracker.markReasoningAdded()).isFalse()
        Thread.sleep(30)
        val closed = tracker.completeActiveReasoning()
        assertThat(closed).isNotNull()
        assertThat(closed!!.second).isAtLeast(25L)

        // Second reasoning segment rotated at tool boundary also preserves elapsed duration rather than resetting to 0
        assertThat(tracker.markReasoningAdded()).isFalse()
        Thread.sleep(25)
        tracker.markNarrativeAdded()
        val rotation = tracker.rotateAtToolBoundary()
        assertThat(rotation.closingReasoningId).isNotNull()
        assertThat(rotation.closingNarrativeId).isNotNull()
        assertThat(rotation.reasoningElapsedMs).isAtLeast(20L)
    }
}
