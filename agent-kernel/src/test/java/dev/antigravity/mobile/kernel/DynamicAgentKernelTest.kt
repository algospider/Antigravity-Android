@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel

import com.google.common.truth.Truth.assertThat
import dev.antigravity.mobile.browser.BrowserUiState
import dev.antigravity.mobile.llm.core.MessageRole
import dev.antigravity.mobile.llm.core.TokenUsage
import dev.antigravity.mobile.llm.models.ImageGenerationResult
import dev.antigravity.mobile.llm.models.MessageChunk
import dev.antigravity.mobile.llm.models.Tool
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.models.UIMessageChoice
import dev.antigravity.mobile.llm.models.UIMessagePart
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

    private fun testRunConfig(): AgentRunConfig =
        AgentRunConfig(
            providerSetting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k"),
            model = Model(modelId = "fake-model", displayName = "Fake Model"),
            mode = AgentMode.AUTONOMOUS,
            autonomyPolicy = AutonomyPolicy.ASK_MUTATIONS,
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
}
