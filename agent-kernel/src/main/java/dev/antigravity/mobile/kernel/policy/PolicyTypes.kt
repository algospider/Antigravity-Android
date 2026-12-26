package dev.antigravity.mobile.kernel.policy

import kotlinx.serialization.Serializable

@Serializable
enum class ApprovalMode {
    /** Default: auto-allows safe reads, asks confirmation for edits, deletes, and non-safe shell commands. */
    DEFAULT,

    /**
     * Auto-edit: auto-allows workspace file edits, still confirms destructive deletes, shell mutations, and plan exits.
     */
    AUTO_EDIT,

    /**
     * Plan: strictly read-only exploration + writing markdown plans under the designated plans directory until
     * exit_plan_mode approval.
     */
    PLAN,

    /** YOLO: auto-approves workspace & shell tool calls (subject only to untrusted turn/path safety boundaries). */
    YOLO,
}

@Serializable
enum class PolicyDecision {
    ALLOW,
    DENY,
    ASK_USER,
}

@Serializable
enum class ToolKind {
    READ,
    EDIT,
    DELETE,
    MOVE,
    SEARCH,
    EXECUTE,
    THINK,
    FETCH,
    COMMUNICATE,
    AGENT,
    OTHER,
}

@Serializable
enum class TurnOrigin {
    USER,
    BACKGROUND_OWN,
    NOTIFICATION_UNTRUSTED,
    SILENT_REVIEW,
    SUBAGENT,
}

@Serializable
enum class PolicyRuleSource {
    BUILTIN,
    WORKSPACE,
    USER_SAVED,
    SESSION_ALLOW,
    DYNAMIC_SUBAGENT,
}

@Serializable
data class PolicyRule(
    val id: String,
    val toolName: String? = null,
    val mcpServerName: String? = null,
    val commandPrefix: String? = null,
    val argsPattern: String? = null,
    val decision: PolicyDecision,
    val priority: Int = 100,
    val modes: List<ApprovalMode> = emptyList(),
    val source: PolicyRuleSource = PolicyRuleSource.USER_SAVED,
    val description: String? = null,
)

data class PolicyEvaluationRequest(
    val toolName: String,
    val kind: ToolKind,
    val command: String? = null,
    val filePaths: List<String> = emptyList(),
    val mcpServerName: String? = null,
    val argsSummary: String = "",
    val untrustedContextTainted: Boolean = false,
)

data class PolicyEvaluationResult(
    val decision: PolicyDecision,
    val reason: String,
    val matchedRule: PolicyRule? = null,
    val riskTier: ShellCommandAnalyzer.RiskTier? = null,
)
