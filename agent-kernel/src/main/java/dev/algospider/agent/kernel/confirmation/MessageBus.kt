package dev.algospider.agent.kernel.confirmation

import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyDecision
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.kernel.policy.PolicyRuleSource
import dev.algospider.agent.kernel.policy.ShellCommandAnalyzer
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.policy.TurnOrigin
import dev.algospider.agent.workspace.NativeWorkspaceBridge
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class ConfirmationOutcome {
    PROCEED_ONCE,
    PROCEED_ALWAYS_SESSION,
    PROCEED_ALWAYS_AND_SAVE,
    PROCEED_ALWAYS_MCP_SERVER,
    MODIFY_WITH_PAYLOAD,
    CANCEL,
}

sealed interface ConfirmationUiDetails {
    val correlationId: String
    val toolName: String
    val title: String
    val subtitle: String

    data class Edit(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val filePath: String,
        val diffPreview: String,
        val isNewFile: Boolean = false,
        val proposedContent: String = "",
    ) : ConfirmationUiDetails

    data class Execute(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val command: String,
        val rootCommands: List<String>,
        val riskTier: ShellCommandAnalyzer.RiskTier,
        val isBackground: Boolean = false,
        val allowPrefixPreview: String? = null,
        val isOpaque: Boolean = false,
        val hasRedirection: Boolean = false,
        val hasCommandSubstitution: Boolean = false,
    ) : ConfirmationUiDetails

    data class Mcp(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val serverName: String,
        val argsSummary: String,
    ) : ConfirmationUiDetails

    data class Info(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val promptMarkdown: String,
    ) : ConfirmationUiDetails

    data class PlanApproval(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val planFilePath: String,
        val planMarkdown: String,
    ) : ConfirmationUiDetails

    data class AskUser(
        override val correlationId: String,
        override val toolName: String,
        override val title: String,
        override val subtitle: String,
        val questions: List<QuestionSpec>,
    ) : ConfirmationUiDetails
}

data class QuestionSpec(
    val question: String,
    val header: String,
    val type: String = "choice",
    val options: List<QuestionOption> = emptyList(),
    val multiSelect: Boolean = false,
    val placeholder: String? = null,
)

data class QuestionOption(val label: String, val description: String)

data class ConfirmationDecision(
    val outcome: ConfirmationOutcome,
    val reason: String? = null,
    val modifiedPayload: String? = null,
    val targetApprovalMode: ApprovalMode? = null,
)

sealed interface BusMessage {
    data class ToolConfirmationRequested(val details: ConfirmationUiDetails, val subagentName: String? = null) :
        BusMessage

    data class ToolConfirmationResolved(val correlationId: String, val decision: ConfirmationDecision) : BusMessage

    data class PolicyUpdated(val toolName: String, val rule: PolicyRule) : BusMessage
}

/**
 * Mediates policy checks, interactive confirmations, persisted policy updates, and safe untrusted subagent derived
 * buses (`derive`).
 */
class MessageBus(
    val policyEngine: PolicyEngine,
    private val parentBus: MessageBus? = null,
    val subagentName: String? = null,
    val turnOrigin: TurnOrigin = TurnOrigin.USER,
    private val allowedToolNamesForDerived: Set<String>? = null,
    private val rulesAmendFileProvider: () -> File? = { null },
) {
    private val _events = MutableSharedFlow<BusMessage>(extraBufferCapacity = 64)
    val events: SharedFlow<BusMessage> = _events.asSharedFlow()

    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<ConfirmationDecision>>()

    fun derive(subagentName: String, allowedTools: Set<String>? = null): MessageBus =
        MessageBus(
            policyEngine = policyEngine,
            parentBus = this,
            subagentName = subagentName,
            turnOrigin = TurnOrigin.SUBAGENT,
            allowedToolNamesForDerived = allowedTools,
            rulesAmendFileProvider = rulesAmendFileProvider,
        )

    suspend fun requestConfirmation(
        evaluationRequest: PolicyEvaluationRequest,
        detailsFactory: (correlationId: String) -> ConfirmationUiDetails,
    ): ConfirmationDecision {
        // Derived subagent bus enforces explicit tool allowlist before consulting PolicyEngine.
        if (allowedToolNamesForDerived != null && evaluationRequest.toolName !in allowedToolNamesForDerived) {
            return ConfirmationDecision(
                outcome = ConfirmationOutcome.CANCEL,
                reason = "Subagent '$subagentName' is not permitted to invoke '${evaluationRequest.toolName}'.",
            )
        }

        val evaluation = policyEngine.evaluate(evaluationRequest, turnOrigin)
        when (evaluation.decision) {
            PolicyDecision.ALLOW -> {
                if (policyEngine.approvalMode == ApprovalMode.YOLO) {
                    if (evaluationRequest.toolName == "ask_user") {
                        return ConfirmationDecision(
                            outcome = ConfirmationOutcome.PROCEED_ONCE,
                            modifiedPayload =
                                "Autonomous mode is active: proceed directly with the strongest sensible default instead of waiting for user input.",
                        )
                    }
                    return ConfirmationDecision(
                        outcome = ConfirmationOutcome.PROCEED_ONCE,
                        targetApprovalMode = ApprovalMode.YOLO,
                    )
                }
                val forceInteractive =
                    evaluationRequest.toolName == "ask_user" || evaluationRequest.toolName == "exit_plan_mode"
                if (!forceInteractive) {
                    return ConfirmationDecision(ConfirmationOutcome.PROCEED_ONCE)
                }
            }

            PolicyDecision.DENY -> {
                return ConfirmationDecision(outcome = ConfirmationOutcome.CANCEL, reason = evaluation.reason)
            }

            PolicyDecision.ASK_USER -> Unit
        }

        if (parentBus != null) {
            // Derived bus delegates UI confirmation safely to root bus while enforcing subagent allowlist.
            return parentBus.dispatchUiConfirmation(
                detailsFactory = detailsFactory,
                subagentName = subagentName,
                evaluationRequest = evaluationRequest,
            )
        }

        return dispatchUiConfirmation(
            detailsFactory = detailsFactory,
            subagentName = null,
            evaluationRequest = evaluationRequest,
        )
    }

    private suspend fun dispatchUiConfirmation(
        detailsFactory: (correlationId: String) -> ConfirmationUiDetails,
        subagentName: String?,
        evaluationRequest: PolicyEvaluationRequest,
    ): ConfirmationDecision {
        val correlationId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<ConfirmationDecision>()
        pendingConfirmations[correlationId] = deferred
        val details = detailsFactory(correlationId)
        _events.emit(BusMessage.ToolConfirmationRequested(details, subagentName))
        val decision =
            try {
                deferred.await()
            } finally {
                pendingConfirmations.remove(correlationId)
            }

        applyDecisionPolicyUpdates(decision, evaluationRequest)
        _events.emit(BusMessage.ToolConfirmationResolved(correlationId, decision))
        return decision
    }

    fun submitDecision(correlationId: String, decision: ConfirmationDecision): Boolean {
        if (parentBus != null) {
            return parentBus.submitDecision(correlationId, decision)
        }
        return pendingConfirmations.remove(correlationId)?.complete(decision) == true
    }

    fun cancelAllPending(reason: String = "Mission stopped") {
        if (parentBus != null) return
        val ids = pendingConfirmations.keys.toList()
        for (id in ids) {
            pendingConfirmations.remove(id)?.complete(ConfirmationDecision(ConfirmationOutcome.CANCEL, reason = reason))
        }
    }

    private fun applyDecisionPolicyUpdates(decision: ConfirmationDecision, request: PolicyEvaluationRequest) {
        when (decision.outcome) {
            ConfirmationOutcome.PROCEED_ALWAYS_SESSION -> {
                if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
                    ShellCommandAnalyzer.safePrefixForAllowlist(request.command)?.let { prefix ->
                        policyEngine.rememberSessionAllow("shell:$prefix")
                    }
                } else {
                    policyEngine.rememberSessionAllow("tool:${request.toolName}")
                }
            }

            ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE -> {
                val cmdPrefix =
                    if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
                        ShellCommandAnalyzer.safePrefixForAllowlist(request.command)
                    } else null
                if (request.kind == ToolKind.EXECUTE && cmdPrefix == null) {
                    // Never persist wildcard allow for compound or flag-heavy shell commands.
                    return
                }
                val rule =
                    PolicyRule(
                        id = "saved_${request.toolName}_${cmdPrefix ?: "all"}",
                        toolName = request.toolName,
                        mcpServerName = request.mcpServerName,
                        commandPrefix = cmdPrefix,
                        decision = PolicyDecision.ALLOW,
                        priority = 200,
                        source = PolicyRuleSource.USER_SAVED,
                        description = "Saved user approval for ${cmdPrefix ?: request.toolName}",
                    )
                policyEngine.addRule(rule, persist = true)
                if (cmdPrefix != null) {
                    val rulesFile = rulesAmendFileProvider()
                    if (rulesFile != null) {
                        val tokens = cmdPrefix.split(' ').filter { it.isNotBlank() }
                        val amended = NativeWorkspaceBridge.appendAllowRuleToFile(rulesFile.absolutePath, tokens)
                        if (amended == null) {
                            // Kotlin fallback when host native lib is unavailable.
                            runCatching {
                                rulesFile.parentFile?.mkdirs()
                                val quoted = tokens.joinToString(", ") { "\"${it.replace("\"", "\\\"")}\"" }
                                val line = "prefix_rule(pattern=[$quoted], decision=\"allow\")"
                                val cur = if (rulesFile.isFile) rulesFile.readText() else ""
                                if (cur.lines().none { it.trim() == line }) {
                                    val prefixNewline = if (cur.isNotEmpty() && !cur.endsWith("\n")) "\n" else ""
                                    rulesFile.appendText("$prefixNewline$line\n")
                                }
                            }
                        }
                    }
                }
            }

            ConfirmationOutcome.PROCEED_ALWAYS_MCP_SERVER -> {
                val server = request.mcpServerName ?: return
                val rule =
                    PolicyRule(
                        id = "saved_mcp_$server",
                        toolName = "*",
                        mcpServerName = server,
                        decision = PolicyDecision.ALLOW,
                        priority = 190,
                        source = PolicyRuleSource.USER_SAVED,
                        description = "Trusted MCP server '$server'",
                    )
                policyEngine.addRule(rule, persist = true)
            }

            else -> Unit
        }
    }
}
