@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.agents.LocalAgentExecutor
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.ExperienceCard
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.RepoMapService
import dev.algospider.agent.kernel.context.StructuralCodeAnalyzer
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.fs.InlinePostEditVerifier
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.services.HookDecision
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.LoopDetectionService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.services.WorkspaceHookLoader
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.CoreToolRegistrar
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.ToolRegistry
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
import dev.algospider.agent.mcp.McpDiscoveredPrompt
import dev.algospider.agent.mcp.McpDiscoveredPromptArg
import dev.algospider.agent.mcp.McpDiscoveredResource
import dev.algospider.agent.mcp.McpDiscoveredTool
import dev.algospider.agent.terminal.runtime.BackgroundServerInfo
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.ShellResult
import dev.algospider.agent.workspace.GitEngine
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopAgentUpgradeTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private class StubShellBridge : ShellBridge {
        override val preferredMode: ShellMode = ShellMode.HOST_SH
        override val backgroundServers: List<BackgroundServerInfo> = emptyList()

        override fun getRecentTranscript(lines: Int): String = ""

        override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
            ShellResult(output = "hook ok", error = "", exitCode = 0, timedOut = false)

        override suspend fun startBackgroundServer(name: String, command: String, workDir: File): BackgroundServerInfo =
            BackgroundServerInfo(id = "srv", name = name, command = command, workDir = workDir.absolutePath)

        override fun stopBackgroundServer(id: String) = Unit
    }

    private class StubBrowserBridge : BrowserBridge {
        override val state: BrowserUiState = BrowserUiState()

        override fun ensurePreviewStarted(): String = "http://127.0.0.1:8080/"

        override suspend fun agentNavigate(url: String): String = "ok"

        override suspend fun agentEvaluateJs(script: String, statusLabel: String): String = "ok"
    }

    private class RichMcpBridge : McpBridge {
        override fun getDiscoveredTools(): List<McpDiscoveredTool> = emptyList()

        override fun buildLlmTools(): List<Tool> = emptyList()

        override fun getDiscoveredResources(): List<McpDiscoveredResource> =
            listOf(
                McpDiscoveredResource(
                    serverId = "docs",
                    serverName = "DocsMCP",
                    uri = "docs://arch/spec",
                    name = "Architecture Spec",
                    description = "System architecture doc",
                    mimeType = "text/markdown",
                )
            )

        override fun getDiscoveredPrompts(): List<McpDiscoveredPrompt> =
            listOf(
                McpDiscoveredPrompt(
                    serverId = "docs",
                    serverName = "DocsMCP",
                    name = "audit_api",
                    title = "Audit API",
                    description = "Audit API endpoint",
                    arguments = listOf(McpDiscoveredPromptArg(name = "target", required = true)),
                )
            )

        override suspend fun readResource(serverId: String, uri: String): Result<String> =
            Result.success("# Resource $uri from $serverId")

        override suspend fun getPrompt(
            serverId: String,
            promptName: String,
            arguments: Map<String, String>,
        ): Result<String> = Result.success("Run MCP audit on ${arguments["target"] ?: "workspace"}")
    }

    @Test
    fun `structural analyzer extracts Kotlin and Python AST nodes and chunks via cAST`() {
        val ktFile = File(tempFolder.root, "Sample.kt")
        val ktSource =
            """
            package demo

            class Calculator {
                fun add(a: Int, b: Int): Int {
                    val note = "not a } brace"
                    return a + b
                }

                fun multiply(a: Int, b: Int): Int {
                    return a * b
                }
            }
            """
                .trimIndent()
        val nodes = StructuralCodeAnalyzer.extractNodes(ktFile, ktSource)
        assertThat(nodes.map { it.name }).containsAtLeast("Calculator", "add", "multiply")

        val pyFile = File(tempFolder.root, "worker.py")
        val pySource =
            """
            class Worker:
                def run_task(self, count):
                    return count + 1
            """
                .trimIndent()
        val pyNodes = StructuralCodeAnalyzer.extractNodes(pyFile, pySource)
        assertThat(pyNodes.map { it.name }).containsAtLeast("Worker", "run_task")

        val chunks = StructuralCodeAnalyzer.chunkFileWithAst(ktFile.name, ktSource, maxChunkChars = 140)
        assertThat(chunks).isNotEmpty()
        assertThat(chunks.all { it.text.length <= 220 }).isTrue()
    }

    @Test
    fun `inline post edit verifier flags malformed json and unclosed delimiters`() {
        val validJson = File(tempFolder.root, "ok.json").apply { writeText("""{"ok": true, "items": [1, 2]}""") }
        assertThat(InlinePostEditVerifier.verifyFile(validJson).passed).isTrue()

        val badJson = File(tempFolder.root, "bad.json").apply { writeText("""{"ok": true, """) }
        val jsonReport = InlinePostEditVerifier.verifyFile(badJson)
        assertThat(jsonReport.passed).isFalse()
        assertThat(jsonReport.formatToolSuffix()).contains("Inline syntax diagnostics")

        val brokenKt =
            File(tempFolder.root, "Broken.kt").apply { writeText("fun broken(a: Int) {\n    val x = (a + 1\n}\n") }
        val ktReport = InlinePostEditVerifier.verifyFile(brokenKt)
        assertThat(ktReport.passed).isFalse()
        assertThat(ktReport.diagnostics.joinToString("\n")).contains("Mismatched delimiter")
    }

    @Test
    fun `workspace hook loader enforces regex BeforeTool blocks from agent hooks json`() = runBlocking {
        val ws = tempFolder.newFolder("ws-hooks")
        File(ws, ".agent").mkdirs()
        File(ws, ".agent/hooks.json")
            .writeText(
                """
                {
                  "hooks": {
                    "BeforeTool": [
                      {
                        "matcher": "run_shell_command",
                        "type": "regex",
                        "pattern": "rm -rf /",
                        "description": "Block root wipe command"
                      }
                    ]
                  }
                }
                """
                    .trimIndent()
            )
        val hooks = HookSystem()
        val count = WorkspaceHookLoader.populateHooks(hooks, ws, null, StubShellBridge())
        assertThat(count).isAtLeast(1)

        val blocked = hooks.fireBeforeTool("run_shell_command", """{"command":"rm -rf /"}""")
        assertThat(blocked).isInstanceOf(HookDecision.Block::class.java)

        val allowed = hooks.fireBeforeTool("run_shell_command", """{"command":"ls -la"}""")
        assertThat(allowed).isEqualTo(HookDecision.Continue)
    }

    @Test
    fun `REM experience cards persist and rank via BM25 search`() {
        val ws = tempFolder.newFolder("ws-rem")
        val globalDir = tempFolder.newFolder("global-rem")
        val mgr = MemoryContextManager({ ws }, globalDir)
        mgr.saveExperienceCard(
            ExperienceCard(
                title = "Worktree merge conflict check",
                problem = "Concurrent parallel edits clobbered Main.kt",
                rootCause = "Missing worktree isolation on writable parallel agents",
                verifiedSolution = "Use git merge-tree --write-tree and per-agent worktrees",
                tags = listOf("git", "worktree", "parallel"),
            )
        )
        val hits = mgr.searchExperienceCards("worktree conflict", limit = 3)
        assertThat(hits).isNotEmpty()
        assertThat(hits.first().item.title).contains("Worktree merge conflict")
        assertThat(mgr.formatForPrompt()).contains("VERIFIED_EXPERIENCE_INDEX")
    }

    @Test
    fun `loop detector flags zero novelty stagnant outputs even with varied arguments`() {
        val detector = LoopDetectionService()
        var lastResult: LoopDetectionService.LoopDetectionResult? = null
        repeat(4) { idx ->
            lastResult =
                detector.recordToolCallAndCheck(
                    toolName = "grep_search",
                    canonicalArgsJson = """{"query":"attempt_$idx"}""",
                    isError = false,
                    outputSnippet = "No matches found anywhere in the repository.",
                )
        }
        assertThat(lastResult?.detected).isTrue()
        assertThat(lastResult?.reason).contains("identical")
    }

    @Test
    fun `dynamic context assembler combines custom workflows, MCP prompts, args and confines at-file mentions`() =
        runBlocking {
            val ws = tempFolder.newFolder("ws-cmds")
            File(ws, ".agent/workflows").mkdirs()
            File(ws, ".agent/workflows/ship.md").writeText("Review @{src/App.kt} and prepare release for {{args}}")
            File(ws, "src").mkdirs()
            File(ws, "src/App.kt").writeText("fun main() { println(\"hi\") }")
            val outsideSecret = File(tempFolder.root, "secret.txt").apply { writeText("TOP_SECRET") }

            val mcp = RichMcpBridge()
            val allActions = DynamicContextAssembler.buildAllSlashActions(ws, null, mcp.getDiscoveredPrompts())
            assertThat(allActions.map { it.command }).containsAtLeast("/verify", "/ship", "/mcp:docsmcp:audit_api")

            val expandedWorkflow = DynamicContextAssembler.expandSlashCommand("/ship v1.2", ws, null, mcp)
            assertThat(expandedWorkflow).contains("fun main()")
            assertThat(expandedWorkflow).contains("release for v1.2")

            val expandedMcp = DynamicContextAssembler.expandSlashCommand("/mcp:docsmcp:audit_api /users", ws, null, mcp)
            assertThat(expandedMcp).contains("Run MCP audit on /users")

            val traversal =
                DynamicContextAssembler.expandSlashCommand("Read @{../${outsideSecret.name}}", ws, null, mcp)
            assertThat(traversal).doesNotContain("TOP_SECRET")
            assertThat(traversal).contains("not found in workspace")
        }

    @Test
    fun `local agent executor runs inside isolated worktree without dirtying main workspace`() = runBlocking {
        val ws = tempFolder.newFolder("ws-wt")
        File(ws, "src").mkdirs()
        File(ws, "src/Note.txt").writeText("original main content\n")

        val model = Model(modelId = "stub-model", displayName = "Stub")
        val setting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k")
        val step =
            listOf(
                MessageChunk(
                    id = "c0",
                    model = "stub-model",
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
                                                    toolCallId = "tc0",
                                                    toolName = "read_file",
                                                    input = """{"file_path":"src/Note.txt"}""",
                                                )
                                            ),
                                    ),
                                message = null,
                                finishReason = "tool_calls",
                            )
                        ),
                ),
                MessageChunk(
                    id = "c1",
                    model = "stub-model",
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
                                                    toolCallId = "tc1",
                                                    toolName = "write_file",
                                                    input = """{"path":"src/Note.txt","content":"worktree updated\n"}""",
                                                )
                                            ),
                                    ),
                                message = null,
                                finishReason = "tool_calls",
                            )
                        ),
                ),
                MessageChunk(
                    id = "c2",
                    model = "stub-model",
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
                                                    toolCallId = "tc2",
                                                    toolName = "complete_task",
                                                    input = """{"report":"Updated Note.txt in isolated worktree."}""",
                                                )
                                            ),
                                    ),
                                message = null,
                                finishReason = "tool_calls",
                            )
                        ),
                ),
            )
        var callCount = 0
        val provider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = listOf(model)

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
                    val idx = callCount++
                    emit(step[idx])
                }
            }

        val stateDir = tempFolder.newFolder("wt-state")
        val policy = PolicyEngine(ApprovalMode.YOLO)
        val agentReg = AgentRegistry({ ws }, null).apply { refresh(ApprovalMode.YOLO) }
        lateinit var reg: ToolRegistry
        val router = ModelRouterService(setting, model)
        reg = CoreToolRegistrar.buildDefaultRegistry(agentReg, { LocalAgentExecutor({ provider }, reg, router) })

        val createdWorktrees = CopyOnWriteArrayList<MissionWorktreeRecord>()
        val parentCtx =
            ToolExecutionContext(
                missionId = "m-wt",
                workspaceRootProvider = { ws },
                plansDir = File(stateDir, "plans"),
                globalConfigDir = stateDir,
                shellBridge = StubShellBridge(),
                browserBridge = StubBrowserBridge(),
                gitEngine = GitEngine(),
                mcpBridge = RichMcpBridge(),
                memoryManager = MemoryContextManager({ ws }, stateDir),
                contextArchive = ContextArchive(File(stateDir, "archive.jsonl")),
                topicState = TopicState(),
                trackerService = TrackerService(File(stateDir, "tracker")),
                skillManager = SkillManager({ ws }, stateDir),
                policyEngine = policy,
                messageBus = MessageBus(policy),
                injectionService = InjectionService(),
                fileObservationTracker = FileObservationTracker(),
                repoMapService = RepoMapService { ws },
                onWorktreeCreated = { createdWorktrees.add(it) },
            )

        val executor = LocalAgentExecutor({ provider }, reg, router)
        val outcome =
            executor.run(
                definition =
                    LocalAgentDefinition(
                        name = "worker",
                        displayName = "Worker",
                        description = "Edits files",
                        systemPrompt = "Edit Note.txt and call complete_task",
                        maxTurns = 4,
                        isReadOnly = false,
                    ),
                prompt = "Update src/Note.txt",
                parentContext = parentCtx,
                isolationOverride = "worktree",
            )

        assertThat(outcome.terminateMode).isEqualTo(LocalAgentExecutor.TerminateMode.GOAL)
        assertThat(File(ws, "src/Note.txt").readText()).isEqualTo("original main content\n")
        assertThat(outcome.worktreeRecord).isNotNull()
        assertThat(createdWorktrees).hasSize(1)
        assertThat(File(outcome.worktreeRecord!!.worktreePath, "src/Note.txt").readText()).contains("worktree updated")
    }

    @Test
    fun `kernel rewind and fork preserve turn checkpoints, history prefix, cache and cost telemetry`() = runBlocking {
        val repoDir = tempFolder.newFolder("mission-repo")
        val ws = tempFolder.newFolder("ws-rewind")
        val targetFile = File(ws, "config.txt").apply { writeText("v0\n") }

        val scripted =
            mutableListOf(
                // Turn 0 step 0: observe existing config.txt first
                listOf(
                    MessageChunk(
                        id = "t0-0",
                        model = "stub-model",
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
                                                        toolCallId = "r0",
                                                        toolName = "read_file",
                                                        input = """{"file_path":"config.txt"}""",
                                                    )
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                    )
                ),
                // Turn 0 step 1: write v1
                listOf(
                    MessageChunk(
                        id = "t0-1",
                        model = "stub-model",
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
                                                        toolCallId = "w1",
                                                        toolName = "write_file",
                                                        input = """{"path":"config.txt","content":"v1\n"}""",
                                                    )
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                        usage =
                            TokenUsage(
                                promptTokens = 100,
                                completionTokens = 20,
                                cachedTokens = 40,
                                totalTokens = 120,
                                cacheWriteTokens = 15,
                                reasoningTokens = 10,
                                costUsd = 0.012,
                            ),
                    )
                ),
                // Turn 0 step 2: done
                listOf(
                    MessageChunk(
                        id = "t0-2",
                        model = "stub-model",
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Wrote v1.")),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                    )
                ),
                // Turn 1 step 1: write v2
                listOf(
                    MessageChunk(
                        id = "t1-1",
                        model = "stub-model",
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
                                                        toolCallId = "w2",
                                                        toolName = "write_file",
                                                        input = """{"path":"config.txt","content":"v2\n"}""",
                                                    )
                                                ),
                                        ),
                                    message = null,
                                    finishReason = "tool_calls",
                                )
                            ),
                    )
                ),
                // Turn 1 step 2: done
                listOf(
                    MessageChunk(
                        id = "t1-2",
                        model = "stub-model",
                        choices =
                            listOf(
                                UIMessageChoice(
                                    index = 0,
                                    delta =
                                        UIMessage(
                                            role = MessageRole.ASSISTANT,
                                            parts = listOf(UIMessagePart.Text("Wrote v2.")),
                                        ),
                                    message = null,
                                    finishReason = "stop",
                                )
                            ),
                    )
                ),
            )
        val model = Model(modelId = "stub-model", displayName = "Stub")
        val setting = ProviderSetting.OpenAI(name = "Fake", apiKey = "k")
        val provider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = listOf(model)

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
                ): Flow<MessageChunk> = flow { scripted.removeAt(0).forEach { emit(it) } }
            }

        val missionRepo = MissionRepository(repoDir)
        val gitEngine = GitEngine()
        val toolHub =
            DynamicToolHub(
                workspaceRootProvider = { ws },
                shellBridge = StubShellBridge(),
                browserBridge = StubBrowserBridge(),
                gitEngine = gitEngine,
                mcpBridge = RichMcpBridge(),
                httpClient = OkHttpClient(),
            )
        val kernel =
            DynamicAgentKernel(
                providerResolver = { provider },
                missionRepo = missionRepo,
                toolHub = toolHub,
                workspaceRootProvider = { ws },
                gitEngine = gitEngine,
                shellBridge = StubShellBridge(),
                browserBridge = StubBrowserBridge(),
                mcpBridge = RichMcpBridge(),
            )

        val mission = missionRepo.createMission("ws-id", "Rewind Test", AgentMode.FAST)
        val cfg =
            AgentRunConfig(
                providerSetting = setting,
                model = model,
                mode = AgentMode.FAST,
                autonomyPolicy = AutonomyPolicy.FULL_AUTO,
                enabledGroups = ToolCapabilityGroup.entries.toSet(),
                thinkingMode = AgentThinkingMode.OFF,
                enableNextSpeakerCheck = false,
                enableVerificationGate = false,
            )

        kernel.startTurn(mission.id, "Write v1", emptyList(), emptyList(), cfg)
        withTimeout(10_000) {
            while (
                missionRepo.getMission(mission.id)?.isRunning == true ||
                    missionRepo.getMission(mission.id)?.timeline?.none { it is TimelineEntry.NarrativeEntry } == true
            ) {
                delay(25)
            }
        }
        assertThat(targetFile.readText()).isEqualTo("v1\n")

        kernel.startTurn(mission.id, "Write v2", emptyList(), emptyList(), cfg)
        withTimeout(10_000) {
            while (
                missionRepo.getMission(mission.id)?.isRunning == true ||
                    missionRepo.getMission(mission.id)?.timeline?.count { it is TimelineEntry.NarrativeEntry } != 2
            ) {
                delay(25)
            }
        }
        assertThat(targetFile.readText()).isEqualTo("v2\n")

        val afterTwoTurns = missionRepo.getMission(mission.id)!!
        assertThat(afterTwoTurns.cacheWriteTokens).isEqualTo(15)
        assertThat(afterTwoTurns.reasoningTokens).isEqualTo(10)
        assertThat(afterTwoTurns.costUsd).isWithin(0.0001).of(0.012)

        val prompts = afterTwoTurns.timeline.filterIsInstance<TimelineEntry.PromptEntry>()
        assertThat(prompts).hasSize(2)
        assertThat(prompts[1].checkpointId).isNotNull()

        // Fork at Turn 0
        val forked = kernel.forkMission(mission.id, prompts[0].id)
        assertThat(forked).isNotNull()
        assertThat(forked!!.parentMissionId).isEqualTo(mission.id)
        assertThat(forked.timeline.filterIsInstance<TimelineEntry.PromptEntry>()).hasSize(1)

        // Background notice delivery doesn't throw and records steering notice
        kernel.notifyBackgroundProcessEvent("Dev server ready on 8080", mission.id)
        assertThat(
                missionRepo.getMission(mission.id)!!.timeline.filterIsInstance<TimelineEntry.SteeringEntry>().any {
                    it.text.contains("Dev server ready")
                }
            )
            .isTrue()

        // Rewind Turn 1 (restore files & conversation) -> config.txt rolls back to v1!
        val rewindRes = kernel.rewindMission(mission.id, prompts[1].id, RewindMode.REWIND_FILES_AND_CONVERSATION)
        assertThat(rewindRes.prefillPrompt).isEqualTo("Write v2")
        assertThat(targetFile.readText()).isEqualTo("v1\n")
        val rewoundMission = missionRepo.getMission(mission.id)!!
        assertThat(rewoundMission.timeline.filterIsInstance<TimelineEntry.PromptEntry>()).hasSize(1)
    }
}
