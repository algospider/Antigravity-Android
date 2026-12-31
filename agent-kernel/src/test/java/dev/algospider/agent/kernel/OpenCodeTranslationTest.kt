package dev.algospider.agent.kernel

import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.fs.FileMutationSupport
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.TurnOrigin
import dev.algospider.agent.kernel.prompts.PromptProvider
import dev.algospider.agent.kernel.scheduler.PendingToolCall
import dev.algospider.agent.kernel.scheduler.ToolInputRepairer
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.CoreToolRegistrar
import dev.algospider.agent.kernel.tools.GrepSearchTool
import dev.algospider.agent.kernel.tools.ProjectDiagnosticsPlanner
import dev.algospider.agent.kernel.tools.ReadFileTool
import dev.algospider.agent.kernel.tools.ReplaceTool
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.terminal.runtime.BackgroundServerInfo
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.ShellResult
import dev.algospider.agent.workspace.EnvironmentPreflight
import dev.algospider.agent.workspace.GitEngine
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeTranslationTest {

    @Test
    fun toolInputRepairer_normalizesAliasesParamNamesAndTypes() {
        val ws = createTempDirectory("opencode-repair-").toFile()
        try {
            val registry =
                CoreToolRegistrar.buildDefaultRegistry(
                    agentRegistry = AgentRegistry({ ws }, null),
                    executorFactory = { error("not needed") },
                )

            val shellCall =
                PendingToolCall(
                    callId = "1",
                    toolName = "bash",
                    argsJson = """{"command":"npm test","cwd":".","timeoutMs":"30000","background":"true"}""",
                    parsedArgs =
                        buildJsonObject {
                            put("command", "npm test")
                            put("cwd", ".")
                            put("timeoutMs", "30000")
                            put("background", "true")
                        },
                )
            val repairedShell = ToolInputRepairer.repair(shellCall, registry)
            assertEquals("run_shell_command", repairedShell.call.toolName)
            assertEquals(".", (repairedShell.call.parsedArgs["dir_path"] as JsonPrimitive).content)
            assertEquals(30, (repairedShell.call.parsedArgs["timeout_seconds"] as JsonPrimitive).intOrNull)
            assertEquals(true, (repairedShell.call.parsedArgs["is_background"] as JsonPrimitive).booleanOrNull)
            assertTrue(repairedShell.note?.contains("<tool-repair>") == true)

            val readCall =
                PendingToolCall(
                    callId = "2",
                    toolName = "read",
                    argsJson = """{"path":"src/App.kt","offset":"10","limit":"25"}""",
                    parsedArgs =
                        buildJsonObject {
                            put("path", "src/App.kt")
                            put("offset", "10")
                            put("limit", "25")
                        },
                )
            val repairedRead = ToolInputRepairer.repair(readCall, registry)
            assertEquals("read_file", repairedRead.call.toolName)
            assertEquals("src/App.kt", (repairedRead.call.parsedArgs["file_path"] as JsonPrimitive).content)
            assertEquals(10, (repairedRead.call.parsedArgs["start_line"] as JsonPrimitive).intOrNull)
            assertEquals(34, (repairedRead.call.parsedArgs["end_line"] as JsonPrimitive).intOrNull)
        } finally {
            ws.deleteRecursively()
        }
    }

    @Test
    fun readFileTool_recoversCrossRootAndCaseMismatchHints() = runBlocking {
        val temp = createTempDirectory("opencode-read-").toFile()
        try {
            val ws = File(temp, "oorja-club-website").apply { mkdirs() }
            val src = File(ws, "src").apply { mkdirs() }
            File(src, "AppMain.kt").writeText("fun main() = println(\"hi\")\n")

            val ctx = buildTestContext(ws, temp)
            val tool = ReadFileTool()

            val crossRoot =
                tool
                    .createInvocation(
                        buildJsonObject { put("file_path", "/sdcard/Projects/oorja-club-website/src/AppMain.kt") },
                        ctx,
                    )
                    .execute()
            assertTrue(crossRoot.isError)
            assertTrue(crossRoot.llmContent.contains("src/AppMain.kt (rerooted to active workspace)"))

            val typoMiss = tool.createInvocation(buildJsonObject { put("file_path", "src/AppMan.kt") }, ctx).execute()
            assertTrue(typoMiss.isError)
            assertTrue(typoMiss.llmContent.contains("src/AppMain.kt"))

            val missingFolder =
                tool.createInvocation(buildJsonObject { put("file_path", "srcc/AppMain.kt") }, ctx).execute()
            assertTrue(missingFolder.isError)
            assertTrue(missingFolder.llmContent.contains("Nearest existing folder"))
            assertTrue(missingFolder.llmContent.contains("src"))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun promptProvider_emitsModelTuningAndDeveloperContext() {
        val kimiPrompt =
            PromptProvider.getCoreSystemPrompt(
                PromptProvider.SystemPromptConfig(
                    workspacePath = "/data/user/0/app/files/workspaces/demo",
                    modelId = "moonshotai/kimi-k2-thinking",
                )
            )
        assertTrue(kimiPrompt.contains("# Model Execution Discipline"))
        assertTrue(kimiPrompt.contains("Handle known file lookups"))

        val envelope =
            PromptProvider.buildUserTurnEnvelope(
                userPrompt = "Run npm test",
                timestampIso = "2026-12-30T18:00:00Z",
                developerContextBlock =
                    "<developer_context>\nworkspace: demo\nworkspace_switched: CHANGED from `/sdcard/demo` -> `/data/user/0/demo`\n</developer_context>",
            )
        assertTrue(envelope.contains("workspace_switched"))
        assertTrue(envelope.contains("Run npm test"))
    }

    @Test
    fun environmentPreflight_detectsSymlinkedBinariesInExtraBinDir() {
        val temp = createTempDirectory("opencode-preflight-").toFile()
        try {
            val ws = File(temp, "ws").apply { mkdirs() }
            File(ws, "package.json").writeText("{}")
            val binDir = File(temp, "usr/bin").apply { mkdirs() }
            val realTarget =
                File(temp, "node-v22").apply {
                    writeText("#!/bin/sh\necho v22\n")
                    setExecutable(true)
                }
            Files.createSymbolicLink(File(binDir, "node").toPath(), realTarget.toPath())

            val probe = EnvironmentPreflight.probe(ws, extraBinDirs = listOf(binDir))
            assertTrue("Node/JS" in probe.detectedStacks)
            assertTrue("node" in probe.availableBinaries)
            assertFalse("node" in probe.missingCommonBinaries)
            assertNotNull(probe.suggestedTestCommands.firstOrNull())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun environmentPreflightAndDiagnostics_prioritizeDevToolsSkipSbinAndDetectNestedPackageScripts() {
        val temp = createTempDirectory("preflight-nested-").toFile()
        try {
            val ws = File(temp, "ws").apply { mkdirs() }
            File(ws, "package.json").writeText("""{"scripts":{"test":"echo \"Error: no test specified\" && exit 1"}}""")
            val portfolio = File(ws, "portfolio").apply { mkdirs() }
            File(portfolio, "package.json").writeText("""{"scripts":{"build":"astro build"}}""")

            val sbinDir = File(temp, "usr/sbin").apply { mkdirs() }
            File(sbinDir, "add-shell").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }
            val binDir = File(temp, "usr/bin").apply { mkdirs() }
            listOf("aa-exec", "node", "python3", "git").forEach { name ->
                File(binDir, name).apply {
                    writeText("#!/bin/sh\n")
                    setExecutable(true)
                }
            }

            val probe = EnvironmentPreflight.probe(ws, extraBinDirs = listOf(sbinDir, binDir), includeHostPath = false)
            assertFalse("add-shell" in probe.availableBinaries)
            assertTrue(probe.availableBinaries.indexOf("node") < probe.availableBinaries.indexOf("aa-exec"))
            assertTrue("npm --prefix portfolio run build --silent" in probe.suggestedTestCommands)

            val (stack, diagCmd) = ProjectDiagnosticsPlanner.detectCheckCommand(ws)
            assertEquals("Node/NPM", stack)
            assertEquals("npm --prefix portfolio run build --silent", diagCmd)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun fileMutationSupport_validatesUtf8PreservesBomAndMixedLineEndings() = runBlocking {
        val temp = createTempDirectory("opencode-mut-").toFile()
        try {
            val badUtf8 = File(temp, "broken.bin")
            badUtf8.writeBytes(byteArrayOf(0x41, 0xFF.toByte(), 0xFE.toByte(), 0x42))
            val errRes = FileMutationSupport.readEditableText(badUtf8)
            assertTrue(errRes.isFailure)

            val bomFile = File(temp, "bom.txt")
            val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            bomFile.writeBytes(utf8Bom + "hello\nworld\n".toByteArray(Charsets.UTF_8))
            val readBom = FileMutationSupport.readEditableText(bomFile).getOrThrow()
            assertTrue(readBom.hasBom)
            FileMutationSupport.writeAtomicTextPreservingBom(bomFile, "hello\nthere\n", readBom.hasBom)
            val savedBytes = bomFile.readBytes()
            assertTrue(
                savedBytes.size >= 3 &&
                    savedBytes[0] == utf8Bom[0] &&
                    savedBytes[1] == utf8Bom[1] &&
                    savedBytes[2] == utf8Bom[2]
            )

            val mixedFile = File(temp, "mixed.kt")
            mixedFile.writeText("val a = 1\nval b = 2\r\nval c = 3\nval d = 4\r\n")
            val ctx = buildTestContext(temp, temp)
            ctx.fileObservationTracker.recordObserved(mixedFile)
            val replaceRes =
                ReplaceTool()
                    .createInvocation(
                        buildJsonObject {
                            put("file_path", "mixed.kt")
                            put("old_string", "val b = 2")
                            put("new_string", "val b = 20")
                        },
                        ctx,
                    )
                    .execute()
            assertFalse(replaceRes.isError)
            val finalRaw = mixedFile.readText()
            assertTrue(finalRaw.contains("val a = 1\nval b = 20\r\n"))
            assertTrue(finalRaw.endsWith("val c = 3\nval d = 4\r\n"))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun readAndGrepTools_supportTailBinaryGuardByteLimitAndGroupedMatches() = runBlocking {
        val temp = createTempDirectory("opencode-readgrep-").toFile()
        try {
            val binary = File(temp, "blob.dat")
            binary.writeBytes(byteArrayOf(0x7F, 0x45, 0x00, 0x46))
            val ctx = buildTestContext(temp, temp)
            val readTool = ReadFileTool()
            val binOut = readTool.createInvocation(buildJsonObject { put("file_path", "blob.dat") }, ctx).execute()
            assertTrue(binOut.isError)
            assertTrue(binOut.llmContent.contains("null bytes"))

            val log = File(temp, "app.log")
            log.writeText((1..10).joinToString("\n") { "line-$it" })
            val tailOut =
                readTool
                    .createInvocation(
                        buildJsonObject {
                            put("file_path", "app.log")
                            put("start_line", -2)
                        },
                        ctx,
                    )
                    .execute()
            assertFalse(tailOut.isError)
            assertTrue(tailOut.llmContent.contains("9 | line-9"))
            assertTrue(tailOut.llmContent.contains("10 | line-10"))
            assertFalse(tailOut.llmContent.contains("1 | line-1"))

            val big = File(temp, "big.txt")
            val wideLine = "x".repeat(1_800)
            big.writeText((1..80).joinToString("\n") { "row$it-$wideLine" })
            val bigOut = readTool.createInvocation(buildJsonObject { put("file_path", "big.txt") }, ctx).execute()
            assertFalse(bigOut.isError)
            assertTrue(bigOut.llmContent.contains("byte limit 50 KiB reached"))
            assertTrue(bigOut.llmContent.contains("More content available: call read_file with start_line="))

            val grepOut = GrepSearchTool().createInvocation(buildJsonObject { put("pattern", "line-") }, ctx).execute()
            assertFalse(grepOut.isError)
            assertTrue(grepOut.llmContent.contains("app.log:"))
            assertTrue(grepOut.llmContent.contains("  Line 1: line-1"))
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun buildTestContext(ws: File, stateRoot: File): ToolExecutionContext {
        val policy = PolicyEngine(ApprovalMode.YOLO)
        return ToolExecutionContext(
            missionId = "m1",
            workspaceRootProvider = { ws },
            plansDir = File(stateRoot, "plans").apply { mkdirs() },
            globalConfigDir = null,
            shellBridge =
                object : ShellBridge {
                    override val preferredMode = ShellMode.HOST_SH
                    override val backgroundServers: List<BackgroundServerInfo> = emptyList()

                    override fun getRecentTranscript(lines: Int) = ""

                    override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long) =
                        ShellResult(output = "", error = "", exitCode = 0, timedOut = false)

                    override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                        error("unused")

                    override fun stopBackgroundServer(id: String) = Unit
                },
            browserBridge =
                object : BrowserBridge {
                    override val state = dev.algospider.agent.browser.BrowserUiState()

                    override fun ensurePreviewStarted() = ""

                    override suspend fun agentNavigate(url: String) = ""

                    override suspend fun agentEvaluateJs(script: String, statusLabel: String) = ""
                },
            gitEngine = GitEngine(),
            mcpBridge =
                object : McpBridge {
                    override fun getDiscoveredTools() = emptyList<dev.algospider.agent.mcp.McpDiscoveredTool>()

                    override fun buildLlmTools(): List<Tool> = emptyList()
                },
            memoryManager = MemoryContextManager({ ws }, null, null),
            contextArchive = ContextArchive(File(stateRoot, "archive.jsonl")),
            topicState = TopicState(),
            trackerService = TrackerService(File(stateRoot, "tracker")),
            skillManager = SkillManager({ ws }, null),
            policyEngine = policy,
            messageBus = MessageBus(policyEngine = policy, turnOrigin = TurnOrigin.USER),
            injectionService = InjectionService(),
        )
    }
}
