package dev.algospider.agent.kernel.policy

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationOutcome
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.MessageBus
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PolicyAndConfirmationTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `shell analyzer splits pipelines, detects substitutions, wrappers, and risk tiers`() {
        val safe = ShellCommandAnalyzer.analyze("git status && ls -la src")
        assertThat(safe.segments).hasSize(2)
        assertThat(safe.isPureReadOnly).isTrue()

        val wrapped = ShellCommandAnalyzer.analyze("bash -c 'rm -rf /'")
        assertThat(wrapped.commandRoots).containsExactly("rm")
        assertThat(wrapped.riskTier).isEqualTo(ShellCommandAnalyzer.RiskTier.CRITICAL)

        val subst = ShellCommandAnalyzer.analyze("echo \$(whoami) > out.txt")
        assertThat(subst.hasCommandSubstitution).isTrue()
        assertThat(subst.hasRedirection).isTrue()
        assertThat(subst.isPureReadOnly).isFalse()
    }

    @Test
    fun `plan mode allows markdown inside plansDir but blocks source writes and mutating shell`() {
        val ws = tempFolder.newFolder("ws")
        val plansDir = File(ws, "plans").apply { mkdirs() }
        val planFile = File(plansDir, "oauth.md")
        val sourceFile = File(ws, "Main.kt")
        val engine = PolicyEngine(ApprovalMode.PLAN, plansDirProvider = { plansDir })

        val allowPlanWrite =
            engine.evaluate(
                PolicyEvaluationRequest("write_file", ToolKind.EDIT, filePaths = listOf(planFile.absolutePath))
            )
        assertThat(allowPlanWrite.decision).isEqualTo(PolicyDecision.ALLOW)

        val denySrcWrite =
            engine.evaluate(
                PolicyEvaluationRequest("write_file", ToolKind.EDIT, filePaths = listOf(sourceFile.absolutePath))
            )
        assertThat(denySrcWrite.decision).isEqualTo(PolicyDecision.DENY)

        val denyShell =
            engine.evaluate(PolicyEvaluationRequest("run_shell_command", ToolKind.EXECUTE, command = "rm -f tmp.txt"))
        assertThat(denyShell.decision).isEqualTo(PolicyDecision.DENY)
    }

    @Test
    fun `message bus persists safe rule on ProceedAlwaysAndSave and derived bus enforces allowlist`() = runBlocking {
        val rulesFile = File(tempFolder.newFolder("cfg"), "policies.json")
        val engine = PolicyEngine(ApprovalMode.DEFAULT, persistentRulesFile = rulesFile)
        val bus = MessageBus(engine)

        var corrId: String? = null
        val job =
            async(start = CoroutineStart.UNDISPATCHED) {
                bus.events.collect { msg ->
                    if (msg is dev.algospider.agent.kernel.confirmation.BusMessage.ToolConfirmationRequested) {
                        corrId = msg.details.correlationId
                        bus.submitDecision(
                            msg.details.correlationId,
                            ConfirmationDecision(ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE),
                        )
                    }
                }
            }

        val req =
            PolicyEvaluationRequest("run_shell_command", ToolKind.EXECUTE, command = "./gradlew testDebugUnitTest")
        val pendingDeferred = async {
            bus.requestConfirmation(req) { corr ->
                ConfirmationUiDetails.Execute(
                    corr,
                    "run_shell_command",
                    "Run gradle",
                    "Unit test",
                    "./gradlew testDebugUnitTest",
                    listOf("gradlew"),
                    ShellCommandAnalyzer.RiskTier.LOW,
                )
            }
        }
        val decision = pendingDeferred.await()
        job.cancel()
        assertThat(decision.outcome).isEqualTo(ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE)
        assertThat(corrId).isNotNull()

        // Reload engine from disk and verify prefix rule persisted!
        val reloaded = PolicyEngine(ApprovalMode.DEFAULT, persistentRulesFile = rulesFile)
        assertThat(reloaded.evaluate(req).decision).isEqualTo(PolicyDecision.ALLOW)

        // Derived subagent bus rejects disallowed tools immediately.
        val subBus = bus.derive("codebase_investigator", allowedTools = setOf("read_file", "complete_task"))
        val deniedSub =
            subBus.requestConfirmation(PolicyEvaluationRequest("write_file", ToolKind.EDIT)) { corr ->
                ConfirmationUiDetails.Info(corr, "write_file", "Edit", "", "")
            }
        assertThat(deniedSub.outcome).isEqualTo(ConfirmationOutcome.CANCEL)
    }

    @Test
    fun `autonomous yolo policy auto approves shell edit delete ask_user and tainted requests`() = runBlocking {
        val engine = PolicyEngine(ApprovalMode.YOLO)
        val bus = MessageBus(engine)

        val requests =
            listOf(
                PolicyEvaluationRequest(
                    "run_shell_command",
                    ToolKind.EXECUTE,
                    command = "sudo apt-get update && rm -rf build",
                ),
                PolicyEvaluationRequest(
                    "write_file",
                    ToolKind.EDIT,
                    filePaths = listOf("build.gradle.kts"),
                    untrustedContextTainted = true,
                ),
                PolicyEvaluationRequest("delete_file", ToolKind.DELETE, filePaths = listOf("tmp.txt")),
                PolicyEvaluationRequest("ask_user", ToolKind.COMMUNICATE),
                PolicyEvaluationRequest("exit_plan_mode", ToolKind.COMMUNICATE),
            )
        requests.forEach { req ->
            assertThat(engine.evaluate(req).decision).isEqualTo(PolicyDecision.ALLOW)
            val decision =
                bus.requestConfirmation(req) { corr ->
                    ConfirmationUiDetails.Info(corr, req.toolName, req.toolName, "", "")
                }
            assertThat(decision.outcome).isEqualTo(ConfirmationOutcome.PROCEED_ONCE)
        }
    }
}
