package dev.algospider.agent.kernel

import dev.algospider.agent.kernel.agent.AgentSessionEvent
import dev.algospider.agent.kernel.bus.AgentDomainEvent
import dev.algospider.agent.kernel.bus.AgentEventBus
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.policy.ApprovalMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Stateful segment boundary tracker separating reasoning/narrative blocks cleanly around tool invocations. */
internal class TimelineSegmentTracker(val turnStartMs: Long) {
    var reasoningId: String = UUID.randomUUID().toString()
        private set

    var narrativeId: String = UUID.randomUUID().toString()
        private set

    var reasoningStartMs: Long = turnStartMs
        private set

    val reasoningBuf = StringBuilder()
    val narrativeBuf = StringBuilder()
    var reasoningAdded: Boolean = false
        private set

    var narrativeAdded: Boolean = false
        private set

    var hasAnyNarrative: Boolean = false
        private set

    fun markReasoningAdded(): Boolean {
        val was = reasoningAdded
        if (!was) {
            reasoningStartMs = System.currentTimeMillis()
        }
        reasoningAdded = true
        return was
    }

    fun markNarrativeAdded(): Boolean {
        val was = narrativeAdded
        narrativeAdded = true
        hasAnyNarrative = true
        return was
    }

    data class BoundaryRotation(
        val closingReasoningId: String?,
        val closingNarrativeId: String?,
        val reasoningElapsedMs: Long,
    )

    fun completeActiveReasoning(): Pair<String, Long>? {
        if (!reasoningAdded) return null
        val closedId = reasoningId
        val elapsedMs = (System.currentTimeMillis() - reasoningStartMs).coerceAtLeast(0L)
        reasoningId = UUID.randomUUID().toString()
        reasoningStartMs = System.currentTimeMillis()
        reasoningBuf.clear()
        reasoningAdded = false
        return closedId to elapsedMs
    }

    /** Finalizes open text/thought IDs and opens fresh segment IDs so post-tool prose renders chronologically. */
    fun rotateAtToolBoundary(): BoundaryRotation {
        val closingReasoning = completeActiveReasoning()
        val closingNarrative = if (narrativeAdded) narrativeId else null
        if (closingNarrative != null) {
            narrativeId = UUID.randomUUID().toString()
            narrativeBuf.clear()
            narrativeAdded = false
        }
        return BoundaryRotation(
            closingReasoningId = closingReasoning?.first,
            closingNarrativeId = closingNarrative,
            reasoningElapsedMs = closingReasoning?.second ?: 0L,
        )
    }
}

/**
 * Pure reducer mapping [AgentSessionEvent]s and approval gates onto immutable [MissionRecord] timelines, routing
 * streaming deltas through [TurnPersistenceCoordinator] for batched disk durability and [AgentEventBus] notifications.
 */
internal class TimelineReducer(
    private val persistence: TurnPersistenceCoordinator,
    private val eventBus: AgentEventBus,
    private val gateToMission: ConcurrentHashMap<String, String>,
    private val needsYouGates: MutableStateFlow<List<NeedsYouGate>>,
    private val onWorkspaceMutated: () -> Unit,
) {

    fun reduceSessionEvent(
        missionId: String,
        ev: AgentSessionEvent,
        tracker: TimelineSegmentTracker,
        approvalModeProvider: () -> ApprovalMode,
    ) {
        when (ev) {
            is AgentSessionEvent.Thought -> {
                tracker.reasoningBuf.append(ev.text)
                val alreadyExists = tracker.markReasoningAdded()
                val curReasoningId = tracker.reasoningId
                val curText = tracker.reasoningBuf.toString()
                val reasoningElapsedMs = (System.currentTimeMillis() - tracker.reasoningStartMs).coerceAtLeast(0L)
                persistence.updateInMemoryThenThrottledPersist(missionId) { mission ->
                    val nextTimeline =
                        if (!alreadyExists) {
                            mission.timeline +
                                TimelineEntry.ReasoningEntry(
                                    id = curReasoningId,
                                    text = curText,
                                    isStreaming = true,
                                    elapsedMs = reasoningElapsedMs,
                                )
                        } else {
                            mission.timeline.map { entry ->
                                if (entry is TimelineEntry.ReasoningEntry && entry.id == curReasoningId) {
                                    entry.copy(text = curText, isStreaming = true, elapsedMs = reasoningElapsedMs)
                                } else {
                                    entry
                                }
                            }
                        }
                    mission.copy(statusLabel = ev.subject.ifBlank { "Thinking..." }, timeline = nextTimeline)
                }
            }

            is AgentSessionEvent.Content -> {
                val closedReasoning = tracker.completeActiveReasoning()
                tracker.narrativeBuf.append(ev.text)
                val alreadyExists = tracker.markNarrativeAdded()
                val curNarrativeId = tracker.narrativeId
                val curMarkdown = tracker.narrativeBuf.toString()
                persistence.updateInMemoryThenThrottledPersist(missionId) { mission ->
                    val afterClosingReasoning =
                        if (closedReasoning != null) {
                            mission.timeline.map { entry ->
                                if (entry is TimelineEntry.ReasoningEntry && entry.id == closedReasoning.first) {
                                    entry.copy(isStreaming = false, elapsedMs = closedReasoning.second)
                                } else {
                                    entry
                                }
                            }
                        } else {
                            mission.timeline
                        }
                    val nextTimeline =
                        if (!alreadyExists) {
                            afterClosingReasoning +
                                TimelineEntry.NarrativeEntry(
                                    id = curNarrativeId,
                                    markdown = curMarkdown,
                                    isStreaming = true,
                                )
                        } else {
                            afterClosingReasoning.map { entry ->
                                if (entry is TimelineEntry.NarrativeEntry && entry.id == curNarrativeId) {
                                    entry.copy(markdown = curMarkdown, isStreaming = true)
                                } else {
                                    entry
                                }
                            }
                        }
                    mission.copy(statusLabel = "Responding...", timeline = nextTimeline)
                }
            }

            is AgentSessionEvent.ToolStatus -> {
                val u = ev.update
                if (u.status == ToolStepStatus.COMPLETED && u.diffPreview != null) {
                    onWorkspaceMutated()
                    eventBus.publish(AgentDomainEvent.WorkspaceMutated(missionId = missionId))
                }
                if (u.status == ToolStepStatus.COMPLETED || u.status == ToolStepStatus.ERROR) {
                    eventBus.publish(
                        AgentDomainEvent.ToolExecuted(
                            missionId = missionId,
                            toolName = u.toolName,
                            isError = u.status == ToolStepStatus.ERROR,
                            durationMs = u.durationMs,
                        )
                    )
                }
                val addedLines = u.diffPreview?.lines()?.count { it.startsWith("+") && !it.startsWith("+++") } ?: 0
                val removedLines = u.diffPreview?.lines()?.count { it.startsWith("-") && !it.startsWith("---") } ?: 0
                val rotation = tracker.rotateAtToolBoundary()
                val persistUpdate = { m: MissionRecord ->
                    val baseTimeline =
                        if (rotation.closingReasoningId != null || rotation.closingNarrativeId != null) {
                            m.timeline.map { entry ->
                                when {
                                    entry is TimelineEntry.ReasoningEntry && entry.id == rotation.closingReasoningId ->
                                        entry.copy(isStreaming = false, elapsedMs = rotation.reasoningElapsedMs)
                                    entry is TimelineEntry.NarrativeEntry && entry.id == rotation.closingNarrativeId ->
                                        entry.copy(isStreaming = false)
                                    else -> entry
                                }
                            }
                        } else {
                            m.timeline
                        }
                    val idx =
                        baseTimeline.indexOfLast { it is TimelineEntry.ToolStepEntry && it.toolCallId == u.callId }
                    val timeline =
                        if (idx >= 0) {
                            baseTimeline.toMutableList().apply {
                                val old = this[idx] as TimelineEntry.ToolStepEntry
                                this[idx] =
                                    old.copy(
                                        status = u.status,
                                        summary = u.summary.ifBlank { old.summary },
                                        inputJson = u.argsJson.ifBlank { old.inputJson },
                                        diffPreview = u.diffPreview ?: old.diffPreview,
                                        addedLines = if (addedLines > 0) addedLines else old.addedLines,
                                        removedLines = if (removedLines > 0) removedLines else old.removedLines,
                                        durationMs = if (u.durationMs > 0L) u.durationMs else old.durationMs,
                                        outputText = u.outputText.ifBlank { old.outputText },
                                    )
                            }
                        } else {
                            baseTimeline +
                                TimelineEntry.ToolStepEntry(
                                    id = UUID.randomUUID().toString(),
                                    toolCallId = u.callId,
                                    toolName = u.toolName,
                                    category = u.toolName.substringBefore("_"),
                                    summary = u.summary.ifBlank { u.displayTitle },
                                    inputJson = u.argsJson,
                                    status = u.status,
                                    diffPreview = u.diffPreview,
                                    addedLines = addedLines,
                                    removedLines = removedLines,
                                    durationMs = u.durationMs,
                                    outputText = u.outputText,
                                )
                        }
                    m.copy(
                        statusLabel =
                            when {
                                u.toolName == "update_focus" -> m.statusLabel
                                u.status == ToolStepStatus.AWAITING_APPROVAL -> "Awaiting approval: ${u.toolName}"
                                u.status == ToolStepStatus.RUNNING -> "Running ${u.displayTitle}"
                                else -> m.statusLabel
                            },
                        timeline = timeline,
                    )
                }
                if (
                    u.status == ToolStepStatus.COMPLETED ||
                        u.status == ToolStepStatus.ERROR ||
                        u.status == ToolStepStatus.DENIED
                ) {
                    persistence.updateAndFlushImmediately(missionId, persistUpdate)
                } else {
                    persistence.updateInMemoryThenThrottledPersist(missionId, persistUpdate)
                }
            }

            is AgentSessionEvent.ToolOutput -> {
                val out = ev.output
                if (out.chunk.isNotBlank()) {
                    persistence.updateInMemoryThenThrottledPersist(missionId) { mission ->
                        val idx =
                            mission.timeline.indexOfLast {
                                it is TimelineEntry.ToolStepEntry && it.toolCallId == out.callId
                            }
                        if (idx >= 0) {
                            val timeline =
                                mission.timeline.toMutableList().apply {
                                    val old = this[idx] as TimelineEntry.ToolStepEntry
                                    val combined =
                                        if (old.outputText.isBlank()) out.chunk else "${old.outputText}\n${out.chunk}"
                                    this[idx] = old.copy(outputText = combined.takeLast(12_000))
                                }
                            mission.copy(timeline = timeline)
                        } else {
                            mission
                        }
                    }
                }
            }

            is AgentSessionEvent.ElicitationRequested -> {
                val gate = mapDetailsToGate(missionId, ev.details, ev.subagentName)
                gateToMission[gate.gateId] = missionId
                needsYouGates.update { it + gate }
                if (gate is NeedsYouGate.UserQuestion) {
                    appendTimeline(
                        missionId,
                        TimelineEntry.QuestionGateEntry(
                            id = UUID.randomUUID().toString(),
                            gateId = gate.gateId,
                            question = gate.question,
                            options = gate.options,
                        ),
                    )
                }
            }

            is AgentSessionEvent.ContextCompressed -> {
                appendTimeline(
                    missionId,
                    TimelineEntry.ContextCompressedEntry(
                        id = UUID.randomUUID().toString(),
                        beforeTokens = ev.beforeTokens,
                        afterTokens = ev.afterTokens,
                        archivedTurns = ev.archivedTurnsCount,
                    ),
                )
            }

            is AgentSessionEvent.UsageUpdated -> {
                persistence.updateInMemoryThenThrottledPersist(missionId) {
                    it.copy(
                        totalTokens = ev.totalUsage.totalTokens,
                        promptTokens = ev.totalUsage.promptTokens,
                        completionTokens = ev.totalUsage.completionTokens,
                        cachedTokens = ev.totalUsage.cachedTokens,
                        cacheWriteTokens = ev.totalUsage.cacheWriteTokens,
                        reasoningTokens = ev.totalUsage.reasoningTokens,
                        costUsd = ev.totalUsage.costUsd ?: it.costUsd,
                        estimatedContextTokens = ev.estimatedContextTokens,
                        contextWindowLimit = ev.contextLimit,
                    )
                }
            }

            is AgentSessionEvent.LoopNotice -> {
                appendTimeline(
                    missionId,
                    TimelineEntry.ErrorEntry(
                        id = UUID.randomUUID().toString(),
                        message = if (ev.terminated) "Stopped (loop): ${ev.reason}" else "Loop recovery: ${ev.reason}",
                    ),
                )
            }

            is AgentSessionEvent.RetryNotice -> {
                persistence.updateInMemoryThenThrottledPersist(missionId) {
                    it.copy(statusLabel = "Retrying (${ev.attempt}/${ev.maxAttempts})...")
                }
            }

            is AgentSessionEvent.AgentEnd -> {
                if (ev.verifiedFilesChanged.isNotEmpty()) {
                    onWorkspaceMutated()
                    eventBus.publish(
                        AgentDomainEvent.WorkspaceMutated(
                            missionId = missionId,
                            modifiedPaths = ev.verifiedFilesChanged,
                        )
                    )
                }
                val finalMode = approvalModeProvider()
                val needTerminalNarrative = !tracker.hasAnyNarrative && ev.finalText.isNotBlank()
                val fallbackNarrativeId = tracker.narrativeId
                if (needTerminalNarrative) tracker.markNarrativeAdded()
                val turnDiff = ev.turnDiff?.takeIf { it.files.isNotEmpty() }
                persistence.updateAndFlushImmediately(missionId) {
                    var nextTimeline =
                        if (needTerminalNarrative) {
                            it.timeline +
                                TimelineEntry.NarrativeEntry(
                                    id = fallbackNarrativeId,
                                    markdown = ev.finalText,
                                    isStreaming = false,
                                )
                        } else {
                            it.timeline
                        }
                    if (turnDiff != null) {
                        nextTimeline =
                            nextTimeline +
                                TimelineEntry.TurnDiffEntry(
                                    id = UUID.randomUUID().toString(),
                                    files = turnDiff.files,
                                    totalAdded = turnDiff.totalAdded,
                                    totalRemoved = turnDiff.totalRemoved,
                                    unifiedDiff = turnDiff.unifiedDiff,
                                )
                    }
                    it.copy(
                        isRunning = false,
                        approvalMode = finalMode,
                        statusLabel = "Completed",
                        modelDisplayName = ev.modelId.ifBlank { it.modelDisplayName },
                        timeline = nextTimeline,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }

            else -> Unit
        }
    }

    fun appendTimeline(missionId: String, entry: TimelineEntry) {
        persistence.updateAndFlushImmediately(missionId) { mission ->
            mission.copy(timeline = mission.timeline + entry, updatedAt = System.currentTimeMillis())
        }
    }

    fun finalizeStreamingEntries(missionId: String, tracker: TimelineSegmentTracker) {
        val currentNarrativeId = tracker.narrativeId
        val activeReasoningClosed = tracker.completeActiveReasoning()
        persistence.updateAndFlushImmediately(missionId) { mission ->
            mission.copy(
                timeline =
                    mission.timeline.map { entry ->
                        when {
                            entry is TimelineEntry.ReasoningEntry &&
                                activeReasoningClosed != null &&
                                entry.id == activeReasoningClosed.first ->
                                entry.copy(isStreaming = false, elapsedMs = activeReasoningClosed.second)
                            entry is TimelineEntry.ReasoningEntry && entry.isStreaming ->
                                entry.copy(
                                    isStreaming = false,
                                    elapsedMs = entry.elapsedMs.coerceAtLeast(activeReasoningClosed?.second ?: 0L),
                                )
                            entry is TimelineEntry.NarrativeEntry &&
                                (entry.id == currentNarrativeId || entry.isStreaming) -> entry.copy(isStreaming = false)
                            else -> entry
                        }
                    }
            )
        }
    }

    companion object {
        fun mapDetailsToGate(missionId: String, details: ConfirmationUiDetails, subagentName: String?): NeedsYouGate =
            when (details) {
                is ConfirmationUiDetails.Edit -> {
                    val added = details.diffPreview.lines().count { it.startsWith("+") && !it.startsWith("+++") }
                    val removed = details.diffPreview.lines().count { it.startsWith("-") && !it.startsWith("---") }
                    NeedsYouGate.ToolApproval(
                        gateId = details.correlationId,
                        missionId = missionId,
                        toolCallId = details.correlationId,
                        toolName = details.toolName,
                        summary = "${details.title}: ${details.subtitle}",
                        inputJson = details.filePath,
                        diffPreview = details.diffPreview,
                        addedLines = added,
                        removedLines = removed,
                        subagentName = subagentName,
                    )
                }
                is ConfirmationUiDetails.Execute -> {
                    val flags = buildList {
                        if (details.hasCommandSubstitution) add("Substitution")
                        if (details.hasRedirection) add("Redirection")
                        if (details.isOpaque) add("Opaque")
                        if (details.isBackground) add("Background")
                    }
                    NeedsYouGate.ToolApproval(
                        gateId = details.correlationId,
                        missionId = missionId,
                        toolCallId = details.correlationId,
                        toolName = details.toolName,
                        summary = "${details.title}: ${details.subtitle}",
                        inputJson = details.command,
                        riskTierLabel = details.riskTier.name,
                        canSaveAlwaysRule = details.allowPrefixPreview != null,
                        subagentName = subagentName,
                        allowPrefixPreview = details.allowPrefixPreview,
                        shellWarningFlags = flags,
                    )
                }
                is ConfirmationUiDetails.Mcp ->
                    NeedsYouGate.ToolApproval(
                        gateId = details.correlationId,
                        missionId = missionId,
                        toolCallId = details.correlationId,
                        toolName = details.toolName,
                        summary = "${details.title} (${details.serverName})",
                        inputJson = details.argsSummary,
                        mcpServerName = details.serverName,
                        subagentName = subagentName,
                    )
                is ConfirmationUiDetails.Info ->
                    NeedsYouGate.ToolApproval(
                        gateId = details.correlationId,
                        missionId = missionId,
                        toolCallId = details.correlationId,
                        toolName = details.toolName,
                        summary = details.title,
                        inputJson = details.promptMarkdown,
                        canSaveAlwaysRule = false,
                        subagentName = subagentName,
                    )
                is ConfirmationUiDetails.PlanApproval ->
                    NeedsYouGate.PlanApproval(
                        gateId = details.correlationId,
                        missionId = missionId,
                        planFilePath = details.planFilePath,
                        planMarkdown = details.planMarkdown,
                    )
                is ConfirmationUiDetails.AskUser ->
                    NeedsYouGate.UserQuestion(
                        gateId = details.correlationId,
                        missionId = missionId,
                        question = details.questions.firstOrNull()?.question ?: details.title,
                        options = details.questions.firstOrNull()?.options?.map { it.label }.orEmpty(),
                        questions = details.questions,
                        subagentName = subagentName,
                    )
            }
    }
}
