package dev.algospider.agent.kernel.policy

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.browser.BrowserUiState
import dev.algospider.agent.browser.WebResearchEngine
import dev.algospider.agent.kernel.BrowserBridge
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.DynamicToolHub
import dev.algospider.agent.kernel.McpBridge
import dev.algospider.agent.kernel.MissionRepository
import dev.algospider.agent.kernel.ShellBridge
import dev.algospider.agent.kernel.confirmation.BusMessage
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationOutcome
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.fs.TurnDiffTracker
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.BrowserReadArticleTool
import dev.algospider.agent.kernel.tools.ShellTool
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.WebFetchTool
import dev.algospider.agent.kernel.tools.WebResearchTool
import dev.algospider.agent.kernel.tools.WebSearchTool
import dev.algospider.agent.llm.models.ImageGenerationResult
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessage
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
import dev.algospider.agent.workspace.NativeWorkspaceBridge
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeKernelIntegrationTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `tree-sitter shell analysis catches nested wrappers and rejects glob expansions for allowlists`() {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val wrappedLoop = ShellCommandAnalyzer.analyze("bash -lc 'for p in /tmp/x /tmp/y; do rm -r -f \"\$p\"; done'")
        assertThat(wrappedLoop.hasDangerousFlags).isTrue()
        assertThat(wrappedLoop.riskTier.ordinal).isAtLeast(ShellCommandAnalyzer.RiskTier.HIGH.ordinal)

        val quotedRedir = ShellCommandAnalyzer.analyze("echo 'a > b' # > out.txt")
        assertThat(quotedRedir.hasRedirection).isFalse()

        // Word expansions and globs must fail closed for permanent allowlisting.
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("find . -del*")).isNull()
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("echo \"\$HOME\"")).isNull()
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("git status --short")).isEqualTo("git status")
    }

    @Test
    fun `policy engine enforces Starlark rules files across compound commands`() {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val ws = tempFolder.newFolder("policy_ws")
        val rulesDir = File(ws, ".agent/rules").apply { mkdirs() }
        File(rulesDir, "workspace.rules")
            .writeText(
                """
                SAFE_GIT = ["status", "diff", "log"]

                prefix_rule(
                    pattern = ["git", SAFE_GIT],
                    decision = "allow",
                    justification = "Read-only git inspection is pre-approved.",
                    match = ["git status", "git diff --stat"],
                    not_match = ["git push origin main"],
                )

                prefix_rule(
                    pattern = ["rm", "-rf"],
                    decision = "forbidden",
                    justification = "Recursive force deletion is prohibited by workspace rules.",
                )
                """
                    .trimIndent()
            )

        val engine =
            PolicyEngine(
                initialMode = ApprovalMode.DEFAULT,
                starlarkRulesProvider = { WorkspaceDiscovery.discoverExecutionPolicyRuleFiles(ws, null) },
            )

        val allowed =
            engine.evaluate(
                PolicyEvaluationRequest(
                    "run_shell_command",
                    ToolKind.EXECUTE,
                    command = "git status && git diff --stat",
                )
            )
        assertThat(allowed.decision).isEqualTo(PolicyDecision.ALLOW)

        // Compound where second segment is unapproved must NOT auto-allow.
        val partialCompound =
            engine.evaluate(
                PolicyEvaluationRequest("run_shell_command", ToolKind.EXECUTE, command = "git status && npm publish")
            )
        assertThat(partialCompound.decision).isEqualTo(PolicyDecision.ASK_USER)

        val denied =
            engine.evaluate(
                PolicyEvaluationRequest("run_shell_command", ToolKind.EXECUTE, command = "git status && rm -rf build")
            )
        assertThat(denied.decision).isEqualTo(PolicyDecision.DENY)
        assertThat(denied.reason).contains("prohibited")
    }

    @Test
    fun `applyPatch 4-pass matcher and ShellTool apply_patch heredoc routing preserve mixed line endings`() =
        runBlocking {
            assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

            val ws = tempFolder.newFolder("patch_ws")
            val plansDir = File(ws, ".agent/plans").apply { mkdirs() }
            val sub = File(ws, "sub").apply { mkdirs() }
            val targetFile = File(sub, "Demo.kt")
            // Mixed CRLF + LF with typographic Unicode punctuation.
            targetFile.writeBytes("fun hello() {\r\n    // “hi” — world\r\n    println(1)\n}\n".toByteArray())

            val policy = PolicyEngine(ApprovalMode.AUTO_EDIT, plansDirProvider = { plansDir })
            val bus = MessageBus(policy)
            val obs = FileObservationTracker()
            obs.recordObserved(targetFile)

            val dummyShell =
                object : ShellBridge {
                    override val preferredMode = ShellMode.HOST_SH
                    override val backgroundServers: List<BackgroundServerInfo> = emptyList()

                    override fun getRecentTranscript(lines: Int) = ""

                    override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
                        error("Shell subprocess should not run for intercepted apply_patch heredoc")

                    override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                        error("unused")

                    override fun stopBackgroundServer(id: String) = Unit
                }
            val dummyBrowser =
                object : BrowserBridge {
                    override val state = BrowserUiState()

                    override fun ensurePreviewStarted() = ""

                    override suspend fun agentNavigate(url: String) = ""

                    override suspend fun agentEvaluateJs(script: String, statusLabel: String) = ""
                }
            val dummyMcp =
                object : McpBridge {
                    override fun getDiscoveredTools(): List<McpDiscoveredTool> = emptyList()

                    override fun buildLlmTools(): List<Tool> = emptyList()
                }

            val ctx =
                ToolExecutionContext(
                    missionId = "m1",
                    workspaceRootProvider = { ws },
                    plansDir = plansDir,
                    globalConfigDir = null,
                    shellBridge = dummyShell,
                    browserBridge = dummyBrowser,
                    gitEngine = GitEngine(),
                    mcpBridge = dummyMcp,
                    memoryManager = MemoryContextManager({ ws }, null, File(ws, "mem")),
                    contextArchive = ContextArchive(File(ws, "arch.jsonl")),
                    topicState = TopicState(),
                    trackerService = TrackerService(File(ws, "tracker")),
                    skillManager = SkillManager({ ws }, null),
                    policyEngine = policy,
                    messageBus = bus,
                    injectionService = InjectionService(),
                    hookSystem = HookSystem(),
                    fileObservationTracker = obs,
                )

            val shellPatchCmd =
                """
                cd sub && apply_patch <<'EOF'
                *** Begin Patch
                *** Update File: Demo.kt
                @@ fun hello() {
                -    // "hi" - world
                -    println(1)
                +    println(2)
                 }
                *** End of File
                *** End Patch
                EOF
                """
                    .trimIndent()

            val res =
                ShellTool().createInvocation(buildJsonObject { put("command", shellPatchCmd) }, ctx).execute(
                    null,
                    ApprovalMode.AUTO_EDIT,
                ) {}

            assertThat(res.isError).isFalse()
            assertThat(targetFile.readText()).isEqualTo("fun hello() {\r\n    println(2)\r\n}\n")
        }

    @Test
    fun `TurnDiffTracker aggregates multi-edits moves deletes and elides reverted edits`() {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val ws = tempFolder.newFolder("turn_diff_ws")
        val tracker = TurnDiffTracker(ws)

        // New file edited twice -> net status "added"
        val created = File(ws, "src/Created.kt").apply { parentFile!!.mkdirs() }
        tracker.recordEdit(created, beforeExisted = false, beforeContent = "", afterContent = "val v = 1\n")
        tracker.recordEdit(created, beforeExisted = true, beforeContent = "val v = 1\n", afterContent = "val v = 2\n")

        // File modified and then reverted cleanly -> elided from net turn diff
        val reverted = File(ws, "KeepSame.kt")
        tracker.recordEdit(reverted, beforeExisted = true, beforeContent = "line1\n", afterContent = "line1\nline2\n")
        tracker.recordEdit(reverted, beforeExisted = true, beforeContent = "line1\nline2\n", afterContent = "line1\n")

        // File renamed + updated -> preserves renamedFrom
        val oldPath = File(ws, "OldName.kt")
        val newPath = File(ws, "NewName.kt")
        tracker.recordMove(oldPath, newPath, beforeContent = "fun old() = 1\n", afterContent = "fun renamed() = 2\n")

        // File deleted -> deleted status
        val removed = File(ws, "Obsolete.txt")
        tracker.recordDelete(removed, beforeContent = "drop me\n")

        val summary = tracker.buildSummary()!!
        val byPath = summary.files.associateBy { it.relativePath }
        assertThat(byPath.keys).containsExactly("src/Created.kt", "NewName.kt", "Obsolete.txt")
        assertThat(byPath["src/Created.kt"]!!.status).isEqualTo("added")
        assertThat(byPath["NewName.kt"]!!.renamedFrom).isEqualTo("OldName.kt")
        assertThat(byPath["Obsolete.txt"]!!.status).isEqualTo("deleted")
        assertThat(summary.totalAdded).isEqualTo(2)
        assertThat(summary.totalRemoved).isEqualTo(2)
        assertThat(summary.unifiedDiff).contains("diff --git")
        assertThat(summary.unifiedDiff).doesNotContain("KeepSame.kt")
    }

    @Test
    fun `ShellCommandAnalyzer derives semantic Read Search List titles and wrapper canonical keys`() {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val readAnalysis = ShellCommandAnalyzer.analyze("cat src/Main.kt")
        assertThat(readAnalysis.semanticDisplayTitle()).isEqualTo("Read Main.kt")
        assertThat(readAnalysis.primaryReadPathOrNull()).isEqualTo("src/Main.kt")

        val searchAnalysis = ShellCommandAnalyzer.analyze("rg -n handleAuth src/")
        assertThat(searchAnalysis.semanticDisplayTitle()).contains("handleAuth")

        val listAnalysis = ShellCommandAnalyzer.analyze("ls -la app")
        assertThat(listAnalysis.semanticDisplayTitle()).contains("List")

        val plain = ShellCommandAnalyzer.analyze("git status --short")
        val wrapped = ShellCommandAnalyzer.analyze("bash -lc 'git status --short'")
        assertThat(plain.canonicalApprovalKey).isNotEmpty()
        assertThat(wrapped.canonicalApprovalKey).isEqualTo(plain.canonicalApprovalKey)
    }

    @Test
    fun `kernel execution rules CRUD validator simulator and MessageBus amendment work end to end`() = runBlocking {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val ws = tempFolder.newFolder("rules_kernel_ws")
        val repoDir = File(ws, ".missions")
        val fakeProvider =
            object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("unused")

                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: ImageGenerationParams,
                ): ImageGenerationResult = error("unused")

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> = flow {}
            }
        val dummyShell =
            object : ShellBridge {
                override val preferredMode = ShellMode.HOST_SH
                override val backgroundServers: List<BackgroundServerInfo> = emptyList()

                override fun getRecentTranscript(lines: Int) = ""

                override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long) =
                    ShellResult("", "", 0, false)

                override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                    error("unused")

                override fun stopBackgroundServer(id: String) = Unit
            }
        val dummyBrowser =
            object : BrowserBridge {
                override val state = BrowserUiState()

                override fun ensurePreviewStarted() = ""

                override suspend fun agentNavigate(url: String) = ""

                override suspend fun agentEvaluateJs(script: String, statusLabel: String) = ""
            }
        val dummyMcp =
            object : McpBridge {
                override fun getDiscoveredTools(): List<McpDiscoveredTool> = emptyList()

                override fun buildLlmTools(): List<Tool> = emptyList()
            }
        val gitEngine = GitEngine()
        val kernel =
            DynamicAgentKernel(
                providerResolver = { fakeProvider },
                missionRepo = MissionRepository(contextDir = repoDir),
                toolHub = DynamicToolHub({ ws }, dummyShell, dummyBrowser, gitEngine, dummyMcp, OkHttpClient()),
                workspaceRootProvider = { ws },
                gitEngine = gitEngine,
                shellBridge = dummyShell,
                browserBridge = dummyBrowser,
                mcpBridge = dummyMcp,
            )

        // Invalid syntax fails closed cleanly
        val invalidSave = kernel.saveExecutionRules("""prefix_rule(pattern=["git",], decision="bogus")""", ws)
        assertThat(invalidSave.ok).isFalse()
        assertThat(invalidSave.error).isNotNull()

        // Valid rule persists and evaluates accurately in Command Policy Simulator
        val validRules =
            """
            prefix_rule(
                pattern = ["./gradlew", "testDebugUnitTest"],
                decision = "allow",
                justification = "Allow local verification.",
            )
            prefix_rule(
                pattern = ["git", "push"],
                decision = "forbidden",
                justification = "Push blocked by policy.",
            )
            """
                .trimIndent()
        val okSave = kernel.saveExecutionRules(validRules, ws)
        assertThat(okSave.ok).isTrue()
        assertThat(okSave.ruleCount).isEqualTo(2)

        val simAllow = kernel.testExecutionCommandPolicy("./gradlew testDebugUnitTest", null, ws)
        assertThat(simAllow.decision).isEqualTo("ALLOW")
        assertThat(simAllow.allowPrefixPreview).isEqualTo("./gradlew testDebugUnitTest")

        val simRedir = kernel.testExecutionCommandPolicy("./gradlew testDebugUnitTest > out.log", validRules, ws)
        assertThat(simRedir.warningFlags).contains("Redirection")

        val simDeny = kernel.testExecutionCommandPolicy("git push origin main", validRules, ws)
        assertThat(simDeny.decision).isEqualTo("DENY")
        assertThat(simDeny.reason).contains("Push blocked by policy")

        // MessageBus PROCEED_ALWAYS_AND_SAVE amends default.rules cleanly
        val rulesFile = File(ws, ".agent/rules/default.rules")
        val policy = PolicyEngine(ApprovalMode.DEFAULT)
        val bus = MessageBus(policy, rulesAmendFileProvider = { rulesFile })
        val requestedEvent =
            async(start = CoroutineStart.UNDISPATCHED) {
                bus.events.filterIsInstance<BusMessage.ToolConfirmationRequested>().first()
            }
        val reqDeferred = async {
            bus.requestConfirmation(
                PolicyEvaluationRequest("run_shell_command", ToolKind.EXECUTE, command = "cargo test")
            ) { corrId ->
                ConfirmationUiDetails.Execute(
                    correlationId = corrId,
                    toolName = "run_shell_command",
                    title = "Run cargo test",
                    subtitle = "Test approval",
                    command = "cargo test",
                    rootCommands = listOf("cargo"),
                    riskTier = ShellCommandAnalyzer.RiskTier.LOW,
                    allowPrefixPreview = "cargo test",
                )
            }
        }
        val ev = requestedEvent.await()
        assertThat(
                bus.submitDecision(
                    ev.details.correlationId,
                    ConfirmationDecision(ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE),
                )
            )
            .isTrue()
        val decided = reqDeferred.await()
        assertThat(decided.outcome).isEqualTo(ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE)
        assertThat(rulesFile.readText()).contains("cargo")
    }

    @Test
    fun `web research search fetch and browser article reader tools return cited markdown`() = runBlocking {
        assumeTrue("Host native library unavailable", NativeWorkspaceBridge.isAvailable)

        val mockHttp =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    val (code, mime, body) =
                        when {
                            url.contains("html.duckduckgo.com") ->
                                Triple(
                                    200,
                                    "text/html",
                                    """
                                    <div class="result">
                                      <a class="result__a" href="https://docs.example.org/compose">Compose Docs</a>
                                      <a class="result__snippet">Official UI toolkit docs.</a>
                                    </div>
                                    """
                                        .trimIndent(),
                                )
                            url.contains("www.bing.com") ||
                                url.contains("en.wikipedia.org") ||
                                url.contains("api.github.com") ||
                                url.contains("api.stackexchange.com") ->
                                Triple(200, "application/json", """{"items":[]}""")
                            url.contains("docs.example.org/compose") ->
                                Triple(
                                    200,
                                    "text/html",
                                    """
                                    <html>
                                      <head><title>Compose Docs</title></head>
                                      <body>
                                        <nav>Menu</nav>
                                        <article>
                                          <h1>Jetpack Compose State</h1>
                                          <p>State hoisting in Jetpack Compose separates UI rendering from persistent screen holders for predictable composition and testability on Android devices.</p>
                                          <pre><code>val state by viewModel.uiState.collectAsState()</code></pre>
                                        </article>
                                      </body>
                                    </html>
                                    """
                                        .trimIndent(),
                                )
                            url.contains("spa.example.org") ->
                                Triple(200, "text/html", "<html><body><div id='root'></div></body></html>")
                            else -> Triple(404, "text/plain", "")
                        }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("OK")
                        .header("Content-Type", mime)
                        .body(body.toResponseBody(mime.toMediaType()))
                        .build()
                }
                .build()

        val ws = tempFolder.newFolder("web_tools_ws")
        val plansDir = File(ws, ".agent/plans").apply { mkdirs() }
        val policy = PolicyEngine(ApprovalMode.AUTO_EDIT, plansDirProvider = { plansDir })
        val bus = MessageBus(policy)
        val dummyShell =
            object : ShellBridge {
                override val preferredMode = ShellMode.HOST_SH
                override val backgroundServers = emptyList<BackgroundServerInfo>()

                override fun getRecentTranscript(lines: Int) = ""

                override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long) =
                    ShellResult("", "", 0, false)

                override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                    error("unused")

                override fun stopBackgroundServer(id: String) = Unit
            }
        val fakeBrowser =
            object : BrowserBridge {
                override val state = BrowserUiState(currentUrl = "https://docs.example.org/compose", title = "Compose")

                override fun ensurePreviewStarted() = "http://127.0.0.1:8080/"

                override suspend fun agentNavigate(url: String) = "Navigated to $url"

                override suspend fun agentEvaluateJs(script: String, statusLabel: String) = "\"ok\""

                override suspend fun agentExtractReadableMarkdown(maxChars: Int): String =
                    "# Compose State\nSource: https://docs.example.org/compose\n\nClean reader markdown."

                override suspend fun agentRenderHtmlForUrl(url: String): String =
                    "<html><body><article><h1>Rendered SPA</h1><p>Hydrated SPA article paragraph long enough for readability threshold extraction across Android WebView engines cleanly.</p></article></body></html>"
            }
        val dummyMcp =
            object : McpBridge {
                override fun getDiscoveredTools() = emptyList<McpDiscoveredTool>()

                override fun buildLlmTools() = emptyList<Tool>()
            }
        val ctx =
            ToolExecutionContext(
                missionId = "m_web",
                workspaceRootProvider = { ws },
                plansDir = plansDir,
                globalConfigDir = null,
                shellBridge = dummyShell,
                browserBridge = fakeBrowser,
                gitEngine = GitEngine(),
                mcpBridge = dummyMcp,
                memoryManager = MemoryContextManager({ ws }, null, File(ws, "mem")),
                contextArchive = ContextArchive(File(ws, "arch.jsonl")),
                topicState = TopicState(),
                trackerService = TrackerService(File(ws, "tracker")),
                skillManager = SkillManager({ ws }, null),
                policyEngine = policy,
                messageBus = bus,
                injectionService = InjectionService(),
                hookSystem = HookSystem(),
                fileObservationTracker = FileObservationTracker(),
            )

        val engine = WebResearchEngine(httpClient = mockHttp)
        val searchOut =
            WebSearchTool(mockHttp, engine)
                .createInvocation(
                    buildJsonObject {
                        put("query", "compose state")
                        put("engine", "duckduckgo")
                    },
                    ctx,
                )
                .execute(null, ApprovalMode.AUTO_EDIT) {}
        assertThat(searchOut.llmContent).contains("https://docs.example.org/compose")

        val researchOut =
            WebResearchTool(mockHttp, engine)
                .createInvocation(
                    buildJsonObject {
                        put("query", "compose state")
                        put("engine", "duckduckgo")
                        put("fetch_top_k", 1)
                    },
                    ctx,
                )
                .execute(null, ApprovalMode.AUTO_EDIT) {}
        assertThat(researchOut.llmContent).contains("Jetpack Compose State")
        assertThat(researchOut.llmContent).contains("collectAsState()")

        val spaFetch =
            WebFetchTool(mockHttp, engine)
                .createInvocation(
                    buildJsonObject {
                        put("prompt", "https://spa.example.org/app")
                        put("render_js", true)
                    },
                    ctx,
                )
                .execute(null, ApprovalMode.AUTO_EDIT) {}
        assertThat(spaFetch.llmContent).contains("[JS-rendered]")
        assertThat(spaFetch.llmContent).contains("Hydrated SPA article")

        val readerOut =
            BrowserReadArticleTool().createInvocation(buildJsonObject {}, ctx).execute(null, ApprovalMode.AUTO_EDIT) {}
        assertThat(readerOut.llmContent).contains("Clean reader markdown.")
    }
}
