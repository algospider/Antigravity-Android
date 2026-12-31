package dev.algospider.agent.kernel

import dev.algospider.agent.kernel.confirmation.QuestionSpec
import dev.algospider.agent.kernel.fs.TurnDiffFileEntry
import dev.algospider.agent.kernel.policy.ApprovalMode
import kotlinx.serialization.Serializable

@Serializable
enum class AgentMode(val label: String, val subtitle: String) {
    PLANNING("Planning", "Research workspace, emit plan artifact & tasks before edits"),
    FAST("Fast", "Low-latency direct execution"),
    AUTONOMOUS("Autonomous", "End-to-end plan, build, verify in terminal/browser & walkthrough"),
}

@Serializable
enum class AutonomyPolicy(val label: String, val description: String) {
    ASK_MUTATIONS("Ask Mutations", "Ask approval before file writes, shell commands, JS eval, and git commits"),
    AUTO_WORKSPACE("Auto Workspace", "Auto-run workspace file edits; ask before shell, git, and browser JS"),
    FULL_AUTO("Autonomous", "Auto-approve tools except git push/delete");

    fun toApprovalMode(agentMode: AgentMode? = null): ApprovalMode =
        if (agentMode == AgentMode.AUTONOMOUS || this == FULL_AUTO) {
            ApprovalMode.YOLO
        } else {
            when (this) {
                ASK_MUTATIONS -> ApprovalMode.DEFAULT
                AUTO_WORKSPACE -> ApprovalMode.AUTO_EDIT
                FULL_AUTO -> ApprovalMode.YOLO
            }
        }
}

@Serializable
enum class ToolCapabilityGroup(val label: String) {
    FILES("Workspace Files"),
    SHELL("Terminal & Servers"),
    BROWSER("WebView Browser"),
    GIT("Git VCS"),
    WEB("Web Fetch"),
    SUBAGENTS("Subagents"),
    MCP("MCP Tools"),
}

@Serializable
enum class AgentThinkingMode(val label: String) {
    AUTO("Auto"),
    OFF("Off"),
    MEDIUM("Medium"),
    HIGH("High"),
}

@Serializable
enum class ArtifactKind(val label: String) {
    IMPLEMENTATION_PLAN("Implementation Plan"),
    ARCHITECTURE("Architecture Spec"),
    WALKTHROUGH("Walkthrough"),
    REPORT("Report"),
}

@Serializable
enum class TaskState {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    FAILED,
}

@Serializable data class TaskItem(val id: String, val title: String, val state: TaskState = TaskState.PENDING)

@Serializable
data class ArtifactRecord(
    val id: String,
    val kind: ArtifactKind,
    val title: String,
    val markdown: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
enum class ToolStepStatus {
    AWAITING_APPROVAL,
    RUNNING,
    COMPLETED,
    DENIED,
    ERROR,
}

@Serializable
sealed interface TimelineEntry {
    val id: String
    val timestamp: Long

    @Serializable
    data class PromptEntry(
        override val id: String,
        val text: String,
        val attachmentLabels: List<String> = emptyList(),
        val mode: AgentMode = AgentMode.PLANNING,
        val turnIndex: Int = 0,
        val checkpointId: String? = null,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class ReasoningEntry(
        override val id: String,
        val text: String,
        val isStreaming: Boolean = false,
        val elapsedMs: Long = 0L,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class NarrativeEntry(
        override val id: String,
        val markdown: String,
        val isStreaming: Boolean = false,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class ToolStepEntry(
        override val id: String,
        val toolCallId: String,
        val toolName: String,
        val category: String,
        val summary: String,
        val inputJson: String,
        val status: ToolStepStatus,
        val outputText: String = "",
        val diffPreview: String? = null,
        val addedLines: Int = 0,
        val removedLines: Int = 0,
        val durationMs: Long = 0L,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class TaskBoardEntry(
        override val id: String,
        val title: String,
        val tasks: List<TaskItem>,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class ArtifactEntry(
        override val id: String,
        val artifactId: String,
        val kind: ArtifactKind,
        val title: String,
        val markdown: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class SubagentEntry(
        override val id: String,
        val runId: String,
        val role: String,
        val task: String,
        val status: ToolStepStatus,
        val outputSummary: String = "",
        val elapsedMs: Long = 0L,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class QuestionGateEntry(
        override val id: String,
        val gateId: String,
        val question: String,
        val options: List<String> = emptyList(),
        val answerText: String? = null,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class TopicEntry(
        override val id: String,
        val title: String,
        val strategicIntent: String,
        val summary: String = "",
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class ContextCompressedEntry(
        override val id: String,
        val beforeTokens: Int,
        val afterTokens: Int,
        val archivedTurns: Int,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class SteeringEntry(
        override val id: String,
        val text: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class ErrorEntry(
        override val id: String,
        val message: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry

    @Serializable
    data class TurnDiffEntry(
        override val id: String,
        val files: List<TurnDiffFileEntry> = emptyList(),
        val totalAdded: Int = 0,
        val totalRemoved: Int = 0,
        val unifiedDiff: String = "",
        override val timestamp: Long = System.currentTimeMillis(),
    ) : TimelineEntry
}

sealed interface NeedsYouGate {
    val gateId: String
    val missionId: String

    data class ToolApproval(
        override val gateId: String,
        override val missionId: String,
        val toolCallId: String,
        val toolName: String,
        val summary: String,
        val inputJson: String,
        val diffPreview: String? = null,
        val addedLines: Int = 0,
        val removedLines: Int = 0,
        val riskTierLabel: String? = null,
        val mcpServerName: String? = null,
        val canSaveAlwaysRule: Boolean = true,
        val subagentName: String? = null,
        val allowPrefixPreview: String? = null,
        val shellWarningFlags: List<String> = emptyList(),
    ) : NeedsYouGate

    data class UserQuestion(
        override val gateId: String,
        override val missionId: String,
        val question: String,
        val options: List<String> = emptyList(),
        val questions: List<QuestionSpec> = emptyList(),
        val subagentName: String? = null,
    ) : NeedsYouGate

    data class PlanApproval(
        override val gateId: String,
        override val missionId: String,
        val planFilePath: String,
        val planMarkdown: String,
    ) : NeedsYouGate
}

sealed interface ApprovalDecision {
    data object ApproveOnce : ApprovalDecision

    data object ApproveForMission : ApprovalDecision

    data object ApproveAndSaveRule : ApprovalDecision

    data object ApproveMcpServer : ApprovalDecision

    data class ApprovePlan(val targetMode: ApprovalMode = ApprovalMode.AUTO_EDIT) : ApprovalDecision

    data class ModifyAndApprove(val modifiedPayload: String) : ApprovalDecision

    data class Deny(val reason: String = "Denied by user") : ApprovalDecision

    data class Answer(val text: String) : ApprovalDecision
}

enum class ContextAttachmentKind {
    FILE,
    TERMINAL,
    BROWSER,
    CHANGES,
    MCP_RESOURCE,
    CHECKPOINT,
}

data class ContextAttachment(
    val id: String,
    val kind: ContextAttachmentKind,
    val label: String,
    val refPath: String? = null,
)

@Serializable
enum class SlashCommandSource {
    BUILTIN,
    WORKSPACE_WORKFLOW,
    GLOBAL_COMMAND,
    MCP_PROMPT,
}

data class SlashAction(
    val command: String,
    val title: String,
    val description: String,
    val promptTemplate: String,
    val source: SlashCommandSource = SlashCommandSource.BUILTIN,
    val mcpServerId: String? = null,
    val mcpPromptName: String? = null,
)

@Serializable
enum class RewindMode {
    RESTORE_FILES_ONLY,
    REWIND_CONVERSATION_ONLY,
    REWIND_FILES_AND_CONVERSATION,
}

data class RewindResult(
    val missionId: String,
    val mode: RewindMode,
    val restoredFiles: List<String> = emptyList(),
    val deletedFiles: List<String> = emptyList(),
    val prefillPrompt: String = "",
    val summary: String,
)

@Serializable
data class DeveloperContextSnapshot(
    val workspaceName: String = "",
    val workspaceRootPath: String = "",
    val storageTierSummary: String = "",
    val gitBranch: String = "",
    val gitDirtyCount: Int = 0,
    val openEditorPath: String = "",
    val openEditorDirty: Boolean = false,
    val previewServerUrl: String = "",
    val recentTerminalHint: String = "",
)

@Serializable
data class MissionWorktreeRecord(
    val id: String,
    val runId: String,
    val branchName: String,
    val worktreePath: String,
    val agentRole: String,
    val isShadowCopy: Boolean = false,
    val changedFiles: List<String> = emptyList(),
    val merged: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class MissionRecord(
    val id: String,
    val workspaceId: String,
    val title: String,
    val mode: AgentMode = AgentMode.PLANNING,
    val approvalMode: ApprovalMode = ApprovalMode.DEFAULT,
    val isPinned: Boolean = false,
    val isRunning: Boolean = false,
    val statusLabel: String = "Idle",
    val activeTopicTitle: String = "",
    val activeTopicIntent: String = "",
    val approvedPlanPath: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val timeline: List<TimelineEntry> = emptyList(),
    val artifacts: List<ArtifactRecord> = emptyList(),
    val tasks: List<TaskItem> = emptyList(),
    val modelDisplayName: String = "",
    val totalTokens: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val costUsd: Double = 0.0,
    val estimatedContextTokens: Int = 0,
    val contextWindowLimit: Int = 1_048_576,
    val parentMissionId: String? = null,
    val activeWorktrees: List<MissionWorktreeRecord> = emptyList(),
)
