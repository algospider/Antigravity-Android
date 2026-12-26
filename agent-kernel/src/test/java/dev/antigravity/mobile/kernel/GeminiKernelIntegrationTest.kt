@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile.kernel

import com.google.common.truth.Truth.assertThat
import dev.antigravity.mobile.browser.BrowserUiState
import dev.antigravity.mobile.kernel.policy.ApprovalMode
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

class GeminiKernelIntegrationTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private fun buildHarness(
        ws: File,
        repoDir: File,
        onShellExecute: (suspend (String) -> Unit)? = null,
        finishReasonProvider: (Int) -> String = { "stop" },
        scriptedTurns: (Int, List<UIMessage>) -> List<UIMessagePart>,
    ): Triple<DynamicAgentKernel, MissionRepository, MutableList<List<UIMessage>>> {
        val capturedRequests = mutableListOf<List<UIMessage>>()
        var callIndex = 0
        val fakeProvider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun getBalance(providerSetting: ProviderSetting): String = ""

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk {
                    capturedRequests.add(messages)
                    val sysText =
                        messages
                            .filter { it.role == MessageRole.SYSTEM }
                            .flatMap { it.parts }
                            .filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n") { it.text }
                    val replyText =
                        if (sysText.contains("state_snapshot")) {
                            "<state_snapshot><overall_goal>Condensed state</overall_goal></state_snapshot>"
                        } else {
                            """{"next_speaker":"user","reasoning":"done"}"""
                        }
                    val parts = listOf(UIMessagePart.Text(replyText))
                    return MessageChunk(
                        id = "txt-${callIndex}",
                        model = params.model.modelId,
                        choices =
                            listOf(
                                UIMessageChoice(0, null, UIMessage(role = MessageRole.ASSISTANT, parts = parts), "stop")
                            ),
                    )
                }

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> {
                    capturedRequests.add(messages)
                    val idx = callIndex++
                    val parts = scriptedTurns(idx, messages)
                    return flowOf(
                        MessageChunk(
                            id = "stream-$idx",
                            model = params.model.modelId,
                            choices =
                                listOf(
                                    UIMessageChoice(
                                        index = 0,
                                        delta = UIMessage(role = MessageRole.ASSISTANT, parts = parts),
                                        message = null,
                                        finishReason = finishReasonProvider(idx),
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

        val shell =
            object : ShellBridge {
                override val preferredMode = ShellMode.HOST_SH
                override val backgroundServers = emptyList<BackgroundServerInfo>()

                override fun getRecentTranscript(lines: Int) = ""

                override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult {
                    onShellExecute?.invoke(command)
                    return ShellResult(output = "executed: $command", error = "", exitCode = 0, timedOut = false)
                }

                override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                    BackgroundServerInfo("bg1", name, command, workDir.absolutePath, true, emptyList())

                override fun stopBackgroundServer(id: String) {}
            }
        val browser =
            object : BrowserBridge {
                override val state = BrowserUiState()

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
        val kernel = DynamicAgentKernel({ fakeProvider }, repo, toolHub, { ws }, gitEngine, shell, browser, mcp)
        return Triple(kernel, repo, capturedRequests)
    }

    private fun runCfg(mode: ApprovalMode = ApprovalMode.AUTO_EDIT) =
        AgentRunConfig(
            providerSetting = ProviderSetting.Google(name = "g", apiKey = "k"),
            model = Model(modelId = "gemini-2.5-flash", displayName = "Gemini Flash"),
            mode = AgentMode.AUTONOMOUS,
            autonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
            enabledGroups = ToolCapabilityGroup.entries.toSet(),
            thinkingMode = AgentThinkingMode.OFF,
            approvalModeOverride = mode,
            enableNextSpeakerCheck = false,
        )

    @Test
    fun `gemini kernel preserves full tool history across user turns without amnesia`() = runBlocking {
        val ws = tempFolder.newFolder("ws_hist")
        val repoDir = tempFolder.newFolder("repo_hist")
        File(ws, "README.md").writeText("Hello Antigravity")

        val (kernel, repo, requests) =
            buildHarness(ws, repoDir) { idx, _ ->
                when (idx) {
                    0 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "rf_1",
                                toolName = "read_file",
                                input = """{"file_path":"README.md"}""",
                            )
                        )
                    1 -> listOf(UIMessagePart.Text("README says Hello Antigravity."))
                    else -> listOf(UIMessagePart.Text("Confirmed from earlier read: README.md."))
                }
            }

        val mission = repo.createMission("w1", "History Test")
        kernel.startTurn(mission.id, "Read README", emptyList(), emptyList(), runCfg())
        repeat(60) {
            if (
                repo.getMission(mission.id)?.isRunning == false &&
                    repo.getMission(mission.id)?.timeline?.any { it is TimelineEntry.NarrativeEntry } == true
            )
                return@repeat
            delay(40)
        }

        // Second user turn MUST still see the earlier `read_file` tool execution inside provider history!
        kernel.startTurn(mission.id, "What file did you read earlier?", emptyList(), emptyList(), runCfg())
        repeat(60) {
            val timeline = repo.getMission(mission.id)?.timeline.orEmpty()
            if (
                repo.getMission(mission.id)?.isRunning == false &&
                    timeline.count { it is TimelineEntry.NarrativeEntry } >= 2
            )
                return@repeat
            delay(40)
        }

        assertThat(requests.size).isAtLeast(3)
        val thirdReqMessages = requests[2]
        val hasToolHistory =
            thirdReqMessages.any { msg -> msg.parts.any { p -> p is UIMessagePart.Tool && p.toolName == "read_file" } }
        assertThat(hasToolHistory).isTrue()
    }

    @Test
    fun `plan mode workflow allows plan file and transitions to auto_edit on exit_plan_mode approval`() = runBlocking {
        val ws = tempFolder.newFolder("ws_plan")
        val repoDir = tempFolder.newFolder("repo_plan")
        val plansDir = File(repoDir, "kernel-state/plans")

        val (kernel, repo, _) =
            buildHarness(ws, repoDir) { idx, _ ->
                when (idx) {
                    0 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "p1",
                                toolName = "write_file",
                                input =
                                    """{"file_path":"${File(plansDir, "m_plan/feature.md").absolutePath}","content":"# Plan\n1. Build"}""",
                            )
                        )
                    1 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "p2",
                                toolName = "exit_plan_mode",
                                input = """{"plan_filename":"feature.md"}""",
                            )
                        )
                    else -> listOf(UIMessagePart.Text("Plan approved and active!"))
                }
            }

        val mission =
            repo.createMission("w1", "Plan Flow").let {
                val custom = it.copy(id = "m_plan")
                repo.upsert(custom)
                custom
            }
        kernel.startTurn(mission.id, "Plan feature", emptyList(), emptyList(), runCfg(ApprovalMode.PLAN))

        var gate: NeedsYouGate.PlanApproval? = null
        repeat(80) {
            gate = kernel.needsYouGates.value.filterIsInstance<NeedsYouGate.PlanApproval>().firstOrNull()
            if (gate != null) return@repeat
            delay(40)
        }
        val resolvedGate = gate ?: error("Expected PlanApproval gate")
        assertThat(resolvedGate.planMarkdown).contains("# Plan")

        kernel.submitDecision(resolvedGate.gateId, ApprovalDecision.ApprovePlan(ApprovalMode.AUTO_EDIT))
        repeat(60) {
            val cur = repo.getMission(mission.id)
            if (cur?.isRunning == false && cur.approvalMode == ApprovalMode.AUTO_EDIT) return@repeat
            delay(40)
        }

        val doneMission = repo.getMission(mission.id)!!
        assertThat(doneMission.approvalMode).isEqualTo(ApprovalMode.AUTO_EDIT)
        assertThat(doneMission.artifacts.any { it.kind == ArtifactKind.IMPLEMENTATION_PLAN }).isTrue()
    }

    @Test
    fun `ask_user structured questions, update_topic, and subagent delegation execute cleanly end to end`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_rich")
            val repoDir = tempFolder.newFolder("repo_rich")
            File(ws, "Core.kt").writeText("object Core { fun ping() = \"pong\" }")

            val (kernel, repo, _) =
                buildHarness(ws, repoDir) { idx, _ ->
                    when (idx) {
                        0 ->
                            listOf(
                                UIMessagePart.Tool(
                                    toolCallId = "t1",
                                    toolName = "update_topic",
                                    input =
                                        """{"title":"Architecture Audit","summary":"Auditing Core","strategic_intent":"Verify symbols"}""",
                                ),
                                UIMessagePart.Tool(
                                    toolCallId = "q1",
                                    toolName = "ask_user",
                                    input =
                                        """{"questions":[{"question":"Which library?","header":"Auth","type":"choice","options":[{"label":"Ktor","description":"Native"},{"label":"OkHttp","description":"Fast"}]}]}""",
                                ),
                            )
                        1 ->
                            listOf(
                                UIMessagePart.Tool(
                                    toolCallId = "ag1",
                                    toolName = "delegate_to_agent",
                                    input = """{"agent_name":"codebase_investigator","prompt":"Find ping()"}""",
                                )
                            )
                        // Subagent turn calling complete_task cleanly
                        2 ->
                            listOf(
                                UIMessagePart.Tool(
                                    toolCallId = "sub1",
                                    toolName = "complete_task",
                                    input = """{"report":"Found Core.ping() in Core.kt"}""",
                                )
                            )
                        else -> listOf(UIMessagePart.Text("Verified Core.ping() with Ktor choice."))
                    }
                }

            val mission = repo.createMission("w1", "Rich Turn")
            kernel.startTurn(mission.id, "Audit Core", emptyList(), emptyList(), runCfg(ApprovalMode.AUTO_EDIT))

            var questionGate: NeedsYouGate.UserQuestion? = null
            repeat(80) {
                questionGate = kernel.needsYouGates.value.filterIsInstance<NeedsYouGate.UserQuestion>().firstOrNull()
                if (questionGate != null) return@repeat
                delay(40)
            }
            val resolvedQ = questionGate ?: error("Expected AskUser gate")
            assertThat(resolvedQ.questions).hasSize(1)
            assertThat(resolvedQ.questions.first().options.map { it.label }).containsExactly("Ktor", "OkHttp")

            kernel.submitDecision(resolvedQ.gateId, ApprovalDecision.Answer("Ktor"))
            repeat(80) {
                val cur = repo.getMission(mission.id)
                if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
                delay(40)
            }

            val done = repo.getMission(mission.id)!!
            assertThat(done.activeTopicTitle).isEqualTo("Architecture Audit")
            assertThat(done.timeline.any { it is TimelineEntry.TopicEntry }).isTrue()
            assertThat(done.timeline.any { it is TimelineEntry.SubagentEntry }).isTrue()
            assertThat(done.timeline.filterIsInstance<TimelineEntry.NarrativeEntry>().last().markdown)
                .contains("Core.ping()")
        }

    @Test
    fun `live steering injects user guidance mid-run and records steering entry`() = runBlocking {
        val ws = tempFolder.newFolder("ws_steer")
        val repoDir = tempFolder.newFolder("repo_steer")
        lateinit var kernelRef: DynamicAgentKernel
        lateinit var missionId: String

        val (kernel, repo, requests) =
            buildHarness(
                ws = ws,
                repoDir = repoDir,
                onShellExecute = { kernelRef.steerMission(missionId, "PIVOT_TO_MINIMAL_API") },
            ) { idx, _ ->
                when (idx) {
                    0 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "sh_1",
                                toolName = "run_shell_command",
                                input = """{"command":"echo step1"}""",
                            )
                        )
                    else -> listOf(UIMessagePart.Text("Steered response delivered."))
                }
            }
        kernelRef = kernel
        val mission = repo.createMission("w1", "Steering Test")
        missionId = mission.id

        kernel.startTurn(missionId, "Run check", emptyList(), emptyList(), runCfg(ApprovalMode.YOLO))
        repeat(80) {
            val cur = repo.getMission(missionId)
            if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
            delay(40)
        }

        val done = repo.getMission(missionId)!!
        assertThat(done.timeline.filterIsInstance<TimelineEntry.SteeringEntry>().map { it.text })
            .contains("PIVOT_TO_MINIMAL_API")
        val secondTurnText =
            requests[1].flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertThat(secondTurnText).contains("PIVOT_TO_MINIMAL_API")
    }

    @Test
    fun `compressMissionContext archives evicted turns and read_earlier recovers verbatim history`() = runBlocking {
        val ws = tempFolder.newFolder("ws_comp")
        val repoDir = tempFolder.newFolder("repo_comp")

        val (kernel, repo, requests) =
            buildHarness(ws, repoDir) { idx, _ ->
                when (idx) {
                    0 ->
                        listOf(UIMessagePart.Text("Initial architecture decision: use token UNIQUE_ARCHIVE_TOKEN_987."))
                    1 -> listOf(UIMessagePart.Text("Follow-up step completed cleanly without issues."))
                    2 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "re_1",
                                toolName = "read_earlier",
                                input = """{"query":"UNIQUE_ARCHIVE_TOKEN_987"}""",
                            )
                        )
                    else -> listOf(UIMessagePart.Text("Recovered UNIQUE_ARCHIVE_TOKEN_987 from archive."))
                }
            }

        val mission = repo.createMission("w1", "Compression Test")
        kernel.startTurn(mission.id, "Establish goal UNIQUE_ARCHIVE_TOKEN_987", emptyList(), emptyList(), runCfg())
        repeat(60) {
            if (
                repo.getMission(mission.id)?.isRunning == false &&
                    repo.getMission(mission.id)?.timeline?.any { it is TimelineEntry.NarrativeEntry } == true
            )
                return@repeat
            delay(40)
        }

        kernel.startTurn(mission.id, "Continue to phase 2", emptyList(), emptyList(), runCfg())
        repeat(60) {
            val tl = repo.getMission(mission.id)?.timeline.orEmpty()
            if (repo.getMission(mission.id)?.isRunning == false && tl.count { it is TimelineEntry.NarrativeEntry } >= 2)
                return@repeat
            delay(40)
        }

        val compressed = kernel.compressMissionContext(mission.id)
        assertThat(compressed).isTrue()
        assertThat(repo.getMission(mission.id)!!.timeline.any { it is TimelineEntry.ContextCompressedEntry }).isTrue()

        kernel.startTurn(mission.id, "Recall old token", emptyList(), emptyList(), runCfg())
        repeat(60) {
            val tl = repo.getMission(mission.id)?.timeline.orEmpty()
            if (repo.getMission(mission.id)?.isRunning == false && tl.count { it is TimelineEntry.NarrativeEntry } >= 3)
                return@repeat
            delay(40)
        }

        val toolResponseText =
            requests
                .last()
                .flatMap { it.parts }
                .filterIsInstance<UIMessagePart.Tool>()
                .flatMap { it.output.orEmpty() }
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
        assertThat(toolResponseText).contains("UNIQUE_ARCHIVE_TOKEN_987")
    }

    @Test
    fun `loop detection warns on repeated tool failures and halts cleanly if unrecovered`() = runBlocking {
        val ws = tempFolder.newFolder("ws_loop")
        val repoDir = tempFolder.newFolder("repo_loop")

        val (kernel, repo, requests) =
            buildHarness(ws, repoDir) { idx, _ ->
                listOf(
                    UIMessagePart.Tool(
                        toolCallId = "rf_err_$idx",
                        toolName = "read_file",
                        input = """{"file_path":"DOES_NOT_EXIST.txt"}""",
                    )
                )
            }

        val mission = repo.createMission("w1", "Loop Guard")
        kernel.startTurn(mission.id, "Read missing file", emptyList(), emptyList(), runCfg())
        repeat(80) {
            val cur = repo.getMission(mission.id)
            if (cur?.isRunning == false && cur.timeline.any { it is TimelineEntry.NarrativeEntry }) return@repeat
            delay(40)
        }

        val done = repo.getMission(mission.id)!!
        // 3 failures -> recovery warning injected for turn 4 -> 4th failure halts cleanly (not 20+ maxTurns!).
        assertThat(requests.size).isEqualTo(4)
        val fourthTurnPrompt =
            requests[3].flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertThat(fourthTurnPrompt).contains("SYSTEM LOOP RECOVERY NOTICE")
        assertThat(done.timeline.filterIsInstance<TimelineEntry.NarrativeEntry>().last().markdown)
            .contains("repeated execution loop")
    }

    @Test
    fun `custom workspace subagent recovers cleanly on max_turns exhaustion via grace turn`() = runBlocking {
        val ws = tempFolder.newFolder("ws_grace")
        val repoDir = tempFolder.newFolder("repo_grace")
        File(ws, "README.md").writeText("GraceTurnContent")
        File(ws, ".gemini/agents").mkdirs()
        File(ws, ".gemini/agents/short_probe.md")
            .writeText(
                """
                ---
                name: short_probe
                display_name: Short Probe
                description: Minimal subagent with 1-turn budget
                max_turns: 1
                tools: read_file, complete_task
                ---
                Inspect README concisely.
                """
                    .trimIndent()
            )

        val (kernel, repo, requests) =
            buildHarness(ws, repoDir) { idx, _ ->
                when (idx) {
                    0 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "del_grace",
                                toolName = "delegate_to_agent",
                                input = """{"agent_name":"short_probe","prompt":"Check README"}""",
                            )
                        )
                    1 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "sub_read",
                                toolName = "read_file",
                                input = """{"file_path":"README.md"}""",
                            )
                        )
                    2 ->
                        listOf(
                            UIMessagePart.Tool(
                                toolCallId = "sub_complete",
                                toolName = "complete_task",
                                input = """{"report":"Grace turn verified GraceTurnContent"}""",
                            )
                        )
                    else -> listOf(UIMessagePart.Text("Parent finished with subagent grace report."))
                }
            }

        val mission = repo.createMission("w1", "Grace Subagent")
        kernel.startTurn(mission.id, "Delegate check", emptyList(), emptyList(), runCfg(ApprovalMode.AUTO_EDIT))
        repeat(80) {
            val cur = repo.getMission(mission.id)
            if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
            delay(40)
        }

        val graceTurnText =
            requests[2].flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertThat(graceTurnText).contains("FINAL GRACE TURN")
        val parentFinalTool =
            requests[3]
                .flatMap { it.parts }
                .filterIsInstance<UIMessagePart.Tool>()
                .flatMap { it.output.orEmpty() }
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
        assertThat(parentFinalTool).contains("Grace turn verified GraceTurnContent")
    }

    @Test
    fun `shell output populates timeline ToolStepEntry outputText and apply_patch edits multi-file after read`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_patch_out")
            val repoDir = tempFolder.newFolder("repo_patch_out")
            File(ws, "Alpha.kt").writeText("fun a() = 1\nfun b() = 2\n")

            val (kernel, repo, _) =
                buildHarness(ws, repoDir) { idx, _ ->
                    when (idx) {
                        0 ->
                            listOf(
                                UIMessagePart.Tool(
                                    toolCallId = "sh1",
                                    toolName = "run_shell_command",
                                    input = """{"command":"echo LINE_1 && echo LINE_2","description":"Probe output"}""",
                                ),
                                UIMessagePart.Tool(
                                    toolCallId = "rf_alpha",
                                    toolName = "read_file",
                                    input = """{"file_path":"Alpha.kt"}""",
                                ),
                            )
                        1 ->
                            listOf(
                                UIMessagePart.Tool(
                                    toolCallId = "p1",
                                    toolName = "apply_patch",
                                    input =
                                        """{"patch_text":"*** Begin Patch\n*** Update File: Alpha.kt\n@@ fun a()\n-fun b() = 2\n+fun b() = 42\n*** Add File: Beta.kt\n+val beta = true\n*** End Patch"}""",
                                )
                            )
                        else -> listOf(UIMessagePart.Text("All edits verified cleanly."))
                    }
                }

            val mission = repo.createMission("w1", "Patch & Tool Output")
            kernel.startTurn(mission.id, "Run & patch", emptyList(), emptyList(), runCfg(ApprovalMode.AUTO_EDIT))
            repeat(80) {
                val cur = repo.getMission(mission.id)
                if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
                delay(40)
            }

            val done = repo.getMission(mission.id)!!
            val steps = done.timeline.filterIsInstance<TimelineEntry.ToolStepEntry>()
            val shStep = steps.first { it.toolCallId == "sh1" }
            assertThat(shStep.outputText).contains("executed: echo LINE_1 && echo LINE_2")
            assertThat(File(ws, "Alpha.kt").readText()).contains("fun b() = 42")
            assertThat(File(ws, "Beta.kt").readText()).contains("val beta = true")
        }

    @Test
    fun `max tokens finish reason triggers seamless auto-continuation without truncation`() = runBlocking {
        val ws = tempFolder.newFolder("ws_max_tok")
        val repoDir = tempFolder.newFolder("repo_max_tok")

        val (kernel, repo, _) =
            buildHarness(
                ws = ws,
                repoDir = repoDir,
                finishReasonProvider = { idx -> if (idx == 0) "MAX_TOKENS" else "stop" },
            ) { idx, _ ->
                when (idx) {
                    0 -> listOf(UIMessagePart.Text("Part one before token limit."))
                    else -> listOf(UIMessagePart.Text("Part two continued seamlessly."))
                }
            }

        val mission = repo.createMission("w1", "Continuation")
        kernel.startTurn(mission.id, "Long explanation", emptyList(), emptyList(), runCfg(ApprovalMode.AUTO_EDIT))
        repeat(80) {
            val cur = repo.getMission(mission.id)
            if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
            delay(40)
        }

        val done = repo.getMission(mission.id)!!
        val fullNarrative =
            done.timeline.filterIsInstance<TimelineEntry.NarrativeEntry>().joinToString("\n") { it.markdown }
        assertThat(fullNarrative).contains("Part one before token limit.")
        assertThat(fullNarrative).contains("Part two continued seamlessly.")
    }
}
