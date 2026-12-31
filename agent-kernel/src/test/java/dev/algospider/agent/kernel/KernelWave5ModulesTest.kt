package dev.algospider.agent.kernel

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.kernel.bus.AgentDomainEvent
import dev.algospider.agent.kernel.bus.AgentEventBus
import dev.algospider.agent.kernel.fs.InlinePostEditVerifier
import dev.algospider.agent.kernel.policy.ShellAstScanner
import dev.algospider.agent.kernel.policy.ShellCommandAnalyzer
import dev.algospider.agent.kernel.scheduler.Scheduler
import dev.algospider.agent.kernel.services.HookDecision
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.WorkspaceHookLoader
import dev.algospider.agent.kernel.tools.ProjectDiagnosticsPlanner
import dev.algospider.agent.kernel.tools.ToolPathResolver
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.ShellResult
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KernelWave5ModulesTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `shell ast scanner enforces fail-closed opaque quoting, multiword prefixes, and external paths`() {
        val unclosed = ShellCommandAnalyzer.analyze("echo 'unterminated")
        assertThat(unclosed.isOpaque).isTrue()
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("echo 'unterminated")).isNull()

        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("docker compose up -d")).isEqualTo("docker compose up")
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("git status -s")).isEqualTo("git status")
        assertThat(ShellCommandAnalyzer.safePrefixForAllowlist("git push --force")).isNull()

        val ws = tempFolder.newFolder("ws")
        val ext =
            ShellAstScanner.findExternalPathArguments(
                listOf("cat /etc/passwd ${File(ws, "ok.txt").absolutePath}"),
                ws,
            ) { seg ->
                seg.split(' ')
            }
        assertThat(ext).containsExactly(File("/etc/passwd").canonicalPath)
    }

    @Test
    fun `inline post edit verifier reports only newly introduced diagnostics`() {
        val preBroken = "fun broken() {\n  val x = 1\n" // already missing '}'
        val editedCleanDelta = "fun broken() {\n  val x = 2\n"
        val sameReport = InlinePostEditVerifier.verifyEdit("Sample.kt", preBroken, editedCleanDelta)
        assertThat(sameReport.passed).isTrue()

        val editedWithNewMismatch = "fun broken() {\n  val x = [2\n"
        val newReport = InlinePostEditVerifier.verifyEdit("Sample.kt", preBroken, editedWithNewMismatch)
        assertThat(newReport.passed).isFalse()
        assertThat(newReport.diagnostics.joinToString("\n")).contains("Unclosed '['")
    }

    @Test
    fun `workspace hook loader clears stale workspace hooks when config removed`() = runBlocking {
        val ws = tempFolder.newFolder("hook_ws")
        val agentDir = File(ws, ".agent").apply { mkdirs() }
        val hooksFile = File(agentDir, "hooks.json")
        hooksFile.writeText(
            """
            {
              "hooks": {
                "BeforeTool": [
                  { "matcher": "run_shell_command", "type": "regex", "pattern": "forbidden_cmd", "description": "no" }
                ]
              }
            }
            """
                .trimIndent()
        )
        val hooks = HookSystem()
        val stubShell =
            object : ShellBridge {
                override val preferredMode = ShellMode.HOST_SH
                override val backgroundServers = emptyList<dev.algospider.agent.terminal.runtime.BackgroundServerInfo>()

                override fun getRecentTranscript(lines: Int) = ""

                override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long) =
                    ShellResult("", "", 0, false)

                override suspend fun startBackgroundServer(name: String, command: String, workDir: File) =
                    error("unused")

                override fun stopBackgroundServer(id: String) = Unit
            }

        assertThat(WorkspaceHookLoader.populateHooks(hooks, ws, null, stubShell)).isEqualTo(1)
        assertThat(hooks.fireBeforeTool("run_shell_command", "forbidden_cmd"))
            .isInstanceOf(HookDecision.Block::class.java)

        hooksFile.delete()
        assertThat(WorkspaceHookLoader.populateHooks(hooks, ws, null, stubShell)).isEqualTo(0)
        assertThat(hooks.fireBeforeTool("run_shell_command", "forbidden_cmd")).isEqualTo(HookDecision.Continue)
    }

    @Test
    fun `project diagnostics planner detects gradle, cargo, typescript, and python stacks`() {
        val cargoDir = tempFolder.newFolder("rust_app").apply { File(this, "Cargo.toml").writeText("[package]\n") }
        assertThat(ProjectDiagnosticsPlanner.detectCheckCommand(cargoDir))
            .isEqualTo("Rust" to "cargo check --message-format=short")

        val tsDir = tempFolder.newFolder("ts_app").apply { File(this, "tsconfig.json").writeText("{}") }
        assertThat(ProjectDiagnosticsPlanner.detectCheckCommand(tsDir))
            .isEqualTo("TypeScript" to "npm exec --no -- tsc --noEmit")
        val tsLocalDir =
            tempFolder.newFolder("ts_local_app").apply {
                File(this, "tsconfig.json").writeText("{}")
                File(this, "node_modules/.bin").mkdirs()
                File(this, "node_modules/.bin/tsc").writeText("#!/bin/sh\n")
            }
        assertThat(ProjectDiagnosticsPlanner.detectCheckCommand(tsLocalDir))
            .isEqualTo("TypeScript" to "./node_modules/.bin/tsc --noEmit")

        val pyDir = tempFolder.newFolder("py_app").apply { File(this, "test_main.py").writeText("def test_ok(): pass") }
        assertThat(ProjectDiagnosticsPlanner.detectCheckCommand(pyDir).first).isEqualTo("Python")
    }

    @Test
    fun `agent event bus delivers published domain events`() = runBlocking {
        val bus = AgentEventBus()
        var received: AgentDomainEvent? = null
        val job = launch { received = bus.events.first() }
        bus.publish(AgentDomainEvent.WorkspaceMutated(missionId = "m1", modifiedPaths = listOf("a.kt")))
        job.join()
        assertThat(received).isInstanceOf(AgentDomainEvent.WorkspaceMutated::class.java)
    }

    @Test
    fun `scheduler tool summary skips empty placeholders and tool path validator rejects markup leakage`() {
        val raw =
            """
            Command: python3 -m unittest test_todo.py -v
            Exit Code: 1
            Output:
            (empty)
            Error:
            ModuleNotFoundError: No module named 'test_todo'
            """
                .trimIndent()
        assertThat(Scheduler.buildToolSummary("Run tests", raw))
            .isEqualTo("Run tests · ModuleNotFoundError: No module named 'test_todo'")

        val malformedPath = "todo.py\">\nimport argparse\nprint('oops')"
        var thrown: IllegalArgumentException? = null
        try {
            ToolPathResolver.validatePathSyntax(malformedPath)
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        assertThat(thrown).isNotNull()
        assertThat(thrown!!.message).contains("Invalid file_path 'todo.py\">'")
        assertThat(ToolPathResolver.validatePathSyntax("  src/todo.py  ")).isEqualTo("src/todo.py")
    }
}
