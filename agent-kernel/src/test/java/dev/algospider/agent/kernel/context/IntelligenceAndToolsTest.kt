@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.context

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentRunConfig
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.ApprovalDecision
import dev.algospider.agent.kernel.AutonomyPolicy
import dev.algospider.agent.kernel.BrowserBridge
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.DynamicToolHub
import dev.algospider.agent.kernel.McpBridge
import dev.algospider.agent.kernel.MissionRepository
import dev.algospider.agent.kernel.NeedsYouGate
import dev.algospider.agent.kernel.ShellBridge
import dev.algospider.agent.kernel.ToolCapabilityGroup
import dev.algospider.agent.kernel.core.GeminiEvent
import dev.algospider.agent.kernel.core.Turn
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.RecordedSessionMetadata
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessageChoice
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.EmbeddingGenerationParams
import dev.algospider.agent.llm.providers.EmbeddingGenerationResult
import dev.algospider.agent.llm.providers.ImageEditParams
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IntelligenceAndToolsTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `bm25 search splits camelCase and snake_case identifiers accurately`() {
        val docs =
            listOf(
                Bm25Search.Document(
                    "OAuthPkceHandler.kt",
                    "class OAuthPkceHandler { fun build_authorization_url() {} }",
                    titleBoostText = "OAuthPkceHandler.kt",
                ),
                Bm25Search.Document(
                    "ThemePalette.kt",
                    "object ThemePalette { val accentHex = 0xFFFFFF }",
                    titleBoostText = "ThemePalette.kt",
                ),
            )
        val ranked = Bm25Search.rankDocuments("oauth pkce authorization", docs, limit = 2)
        assertThat(ranked).hasSize(1)
        assertThat(ranked.first().item).isEqualTo("OAuthPkceHandler.kt")
    }

    @Test
    fun `repo map generates PageRank summary, outlines symbols, finds references, and runs semantic search`() {
        val ws = tempFolder.newFolder("ws_repo_map")
        File(ws, "src/core").mkdirs()
        val authFile = File(ws, "src/core/AuthManager.kt")
        authFile.writeText(
            """
            package demo.core
            import demo.net.HttpClient

            class AuthManager(private val client: HttpClient) {
                fun authenticateUser(token: String): Boolean {
                    return token.isNotBlank()
                }
            }
            """
                .trimIndent()
        )
        val entryFile = File(ws, "src/Main.kt")
        entryFile.writeText(
            """
            package demo
            import demo.core.AuthManager

            fun runSession(mgr: AuthManager) {
                mgr.authenticateUser("abc")
            }
            """
                .trimIndent()
        )
        val pyFile = File(ws, "scripts/helper.py")
        pyFile.parentFile?.mkdirs()
        pyFile.writeText(
            """
            def verify_checksum(payload):
                return len(payload) > 0
            """
                .trimIndent()
        )

        val svc = RepoMapService { ws }
        val map = svc.generateRepoMap(focusFiles = listOf("src/Main.kt"), maxChars = 2000)
        assertThat(map).contains("Repository Map")
        assertThat(map).contains("AuthManager")
        assertThat(map).contains("verify_checksum")

        val outline = svc.extractFileOutline(authFile, ws)
        assertThat(outline.imports).containsExactly("import demo.net.HttpClient")
        assertThat(outline.symbols.map { it.name }).containsExactly("AuthManager", "authenticateUser")

        val refs = svc.findReferences("authenticateUser")
        assertThat(refs.any { it.isDefinition && it.file == "src/core/AuthManager.kt" }).isTrue()
        assertThat(refs.any { !it.isDefinition && it.file == "src/Main.kt" }).isTrue()

        val searchHits = svc.semanticSearch("authenticate user token")
        assertThat(searchHits).isNotEmpty()
        assertThat(searchHits.first().item).startsWith("src/core/AuthManager.kt")
    }

    @Test
    fun `checkpoint service captures pre-edit snapshots, restores modified files, and deletes post-checkpoint files`() {
        val ws = tempFolder.newFolder("ws_ckpt")
        val stateDir = tempFolder.newFolder("ckpt_state")
        val cfgFile = File(ws, "config.json").apply { writeText("""{"port":8080}""") }
        val service = CheckpointService({ ws }, stateDir)

        val autoCp = service.captureAutoBeforeEdit("write_file", listOf("config.json", "created_later.txt"), "Edit cfg")
        assertThat(autoCp).isNotNull()

        cfgFile.writeText("""{"port":9999}""")
        val newFile = File(ws, "created_later.txt").apply { writeText("temporary scratch") }

        val listed = service.formatCheckpointList()
        assertThat(listed).contains(autoCp!!.id)
        assertThat(listed).contains("Pre-write_file")

        val restored = service.restoreCheckpoint(autoCp.id)
        assertThat(restored.restoredFiles).containsExactly("config.json")
        assertThat(restored.deletedNewFiles).containsExactly("created_later.txt")
        assertThat(cfgFile.readText()).isEqualTo("""{"port":8080}""")
        assertThat(newFile.exists()).isFalse()
    }

    @Test
    fun `turn splits inline think tags streamed across partial chunk boundaries cleanly into Thought events`() {
        val turn = Turn("prompt-inline-think")
        val chunks = listOf("<thi", "nk>Checking repository **structure**", " now</thi", "nk>Final answer is ready.")
        val emitted = mutableListOf<GeminiEvent>()
        chunks.forEachIndexed { idx, piece ->
            val chunk =
                MessageChunk(
                    id = "c-$idx",
                    model = "nvidia/nemotron-3-ultra-550b-a55b",
                    choices =
                        listOf(
                            UIMessageChoice(
                                index = 0,
                                delta =
                                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(piece))),
                                message = null,
                                finishReason = if (idx == chunks.lastIndex) "stop" else null,
                            )
                        ),
                )
            emitted.addAll(turn.consumeChunk(chunk))
        }
        val finished = turn.finalizeStream() as GeminiEvent.Finished
        assertThat(finished.reasoningText).contains("Checking repository **structure** now")
        assertThat(finished.assistantText).isEqualTo("Final answer is ready.")
        assertThat(finished.assistantText).doesNotContain("<think>")
        assertThat(emitted.filterIsInstance<GeminiEvent.Thought>()).isNotEmpty()
    }

    @Test
    fun `kernel integrates auto-checkpoint rollback, semantic search, and run_diagnostics stack detection end to end`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws_integ")
            val repoDir = tempFolder.newFolder("repo_integ")
            val mainPy = File(ws, "app.py").apply { writeText("def greet():\n    return 'v1'\n") }
            val capturedShell = mutableListOf<String>()
            val toolOutputs = mutableListOf<String>()
            var turnIndex = 0
            var autoCheckpointId = ""
            var wroteBrokenVersion = false

            val fakeProvider =
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                    override suspend fun getBalance(providerSetting: ProviderSetting): String = ""

                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): MessageChunk =
                        MessageChunk(
                            id = "g",
                            model = params.model.modelId,
                            choices =
                                listOf(
                                    UIMessageChoice(
                                        0,
                                        null,
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("{}")),
                                        ),
                                        "stop",
                                    )
                                ),
                        )

                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): Flow<MessageChunk> {
                        messages
                            .flatMap { it.parts }
                            .filterIsInstance<UIMessagePart.Tool>()
                            .flatMap { it.output }
                            .filterIsInstance<UIMessagePart.Text>()
                            .forEach { part ->
                                val text = part.text
                                toolOutputs.add(text)
                                val match = Regex("""(cp_[a-z0-9_]+)""").find(text)
                                if (match != null) autoCheckpointId = match.groupValues[1]
                            }

                        if (turnIndex == 2) {
                            wroteBrokenVersion = mainPy.readText().contains("broken")
                        }

                        val parts =
                            when (turnIndex++) {
                                0 -> listOf(UIMessagePart.Tool("t0", "read_file", """{"file_path":"app.py"}"""))
                                1 ->
                                    listOf(
                                        UIMessagePart.Tool(
                                            "t1",
                                            "write_file",
                                            """{"file_path":"app.py","content":"def greet():\n    return 'broken'\n"}""",
                                        )
                                    )
                                2 -> listOf(UIMessagePart.Tool("t2", "checkpoint_list", """{}"""))
                                3 ->
                                    listOf(
                                        UIMessagePart.Tool(
                                            "t3",
                                            "checkpoint_restore",
                                            """{"checkpoint_id":"$autoCheckpointId"}""",
                                        )
                                    )
                                4 ->
                                    listOf(
                                        UIMessagePart.Tool(
                                            "t4",
                                            "semantic_code_search",
                                            """{"query":"greet function"}""",
                                        ),
                                        UIMessagePart.Tool(
                                            "t4b",
                                            "search_past_missions",
                                            """{"query":"PostgreSQL connection pool timeout"}""",
                                        ),
                                        UIMessagePart.Tool("t5", "run_diagnostics", """{}"""),
                                    )
                                else ->
                                    listOf(
                                        UIMessagePart.Text(
                                            "Verified rollback, past mission recall, and Python diagnostics."
                                        )
                                    )
                            }
                        return flowOf(
                            MessageChunk(
                                id = "s-$turnIndex",
                                model = params.model.modelId,
                                choices =
                                    listOf(
                                        UIMessageChoice(
                                            0,
                                            UIMessage(role = MessageRole.ASSISTANT, parts = parts),
                                            null,
                                            "stop",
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
                        capturedShell.add(command)
                        return ShellResult("Python check OK", "", 0, false)
                    }

                    override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                        BackgroundServerInfo("bg", name, command, workDir.absolutePath, true, emptyList())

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

                    override fun buildLlmTools() = emptyList<dev.algospider.agent.llm.models.Tool>()
                }

            val repo = MissionRepository(repoDir)
            val gitEngine = GitEngine()
            val hub = DynamicToolHub({ ws }, shell, browser, gitEngine, mcp, OkHttpClient())
            val kernel = DynamicAgentKernel({ fakeProvider }, repo, hub, { ws }, gitEngine, shell, browser, mcp)
            val priorSession = ChatRecordingService(File(repoDir, "kernel-state/sessions/old_mission_42.jsonl"))
            priorSession.recordMetadata(
                RecordedSessionMetadata(missionId = "old_mission_42", topicTitle = "DB Pool Fix")
            )
            priorSession.recordTurn(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("Fix PostgreSQL connection pool timeout in HikariCP")),
                    topicTitle = "DB Pool Fix",
                )
            )
            priorSession.recordTurn(
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.Text("Increased maxLifetime=1800000 and leakDetectionThreshold=5000.")),
                    topicTitle = "DB Pool Fix",
                )
            )
            val mission = repo.createMission("w1", "Intelligence Integration")
            val cfg =
                AgentRunConfig(
                    providerSetting = ProviderSetting.Google(name = "g", apiKey = "k"),
                    model = Model(modelId = "gemini-2.5-flash", displayName = "Gemini Flash"),
                    mode = AgentMode.AUTONOMOUS,
                    autonomyPolicy = AutonomyPolicy.AUTO_WORKSPACE,
                    enabledGroups = ToolCapabilityGroup.entries.toSet(),
                    thinkingMode = AgentThinkingMode.MEDIUM,
                    approvalModeOverride = ApprovalMode.AUTO_EDIT,
                    enableNextSpeakerCheck = false,
                    enableVerificationGate = true,
                )

            kernel.startTurn(
                mission.id,
                "Update app.py then restore and run diagnostics",
                emptyList(),
                emptyList(),
                cfg,
            )
            repeat(120) {
                kernel.needsYouGates.value.filterIsInstance<NeedsYouGate.ToolApproval>().forEach { gate ->
                    kernel.submitDecision(gate.gateId, ApprovalDecision.ApproveOnce)
                }
                val cur = repo.getMission(mission.id)
                if (cur?.isRunning == false && cur.statusLabel == "Completed") return@repeat
                delay(40)
            }

            val done = repo.getMission(mission.id)!!
            assertThat(wroteBrokenVersion).isTrue()
            assertThat(done.statusLabel).isEqualTo("Completed")
            assertThat(mainPy.readText()).contains("return 'v1'")
            assertThat(capturedShell.any { it.contains("python3 -m compileall") }).isTrue()
            val joinedOutputs = toolOutputs.joinToString("\n")
            assertThat(joinedOutputs).contains("app.py")
            assertThat(joinedOutputs).contains("HikariCP")
            assertThat(joinedOutputs).contains("old_mission_42")
        }
}
