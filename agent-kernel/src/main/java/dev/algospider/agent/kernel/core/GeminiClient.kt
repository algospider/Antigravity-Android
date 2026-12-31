@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.core

import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.confirmation.BusMessage
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.HistoryHardening
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTrim
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.ToolOutputMaskingService
import dev.algospider.agent.kernel.context.TurnRole
import dev.algospider.agent.kernel.fs.TurnDiffSummary
import dev.algospider.agent.kernel.fs.TurnDiffTracker
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.TurnOrigin
import dev.algospider.agent.kernel.prompts.PromptProvider
import dev.algospider.agent.kernel.scheduler.PendingToolCall
import dev.algospider.agent.kernel.scheduler.Scheduler
import dev.algospider.agent.kernel.scheduler.SchedulerEvent
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.GoalReviewer
import dev.algospider.agent.kernel.services.HookDecision
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.LoopDetectionService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.services.NextSpeakerChecker
import dev.algospider.agent.kernel.services.RecordedSessionMetadata
import dev.algospider.agent.kernel.services.RoutedTarget
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.tools.ModelToolPolicy
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.core.TokenLimits
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.core.merge
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

sealed interface ClientTurnEvent {
    data class ContentDelta(val text: String) : ClientTurnEvent

    data class ThoughtDelta(val subject: String, val text: String) : ClientTurnEvent

    data class ToolStatus(val update: SchedulerEvent.StatusUpdate) : ClientTurnEvent

    data class ToolLiveOutput(val output: SchedulerEvent.LiveOutput) : ClientTurnEvent

    data class UsageUpdated(val turnUsage: TokenUsage, val estimatedContextTokens: Int, val contextLimit: Int) :
        ClientTurnEvent

    data class ContextCompressed(val beforeTokens: Int, val afterTokens: Int, val archivedTurnsCount: Int) :
        ClientTurnEvent

    data class LoopRecoveryTriggered(val reason: String, val terminated: Boolean) : ClientTurnEvent

    data class NextSpeakerContinue(val reason: String) : ClientTurnEvent

    data class RetryScheduled(val attempt: Int, val maxAttempts: Int, val delayMs: Long, val reason: String) :
        ClientTurnEvent

    data class ConfirmationRequested(val details: ConfirmationUiDetails, val subagentName: String?) : ClientTurnEvent

    data class TurnCompleted(
        val finalText: String,
        val turnsExecuted: Int,
        val verifiedFilesChanged: List<String>,
        val modelId: String,
        val turnDiff: TurnDiffSummary? = null,
    ) : ClientTurnEvent
}

/**
 * Orchestrates complete multi-step agent turns with:
 * - Streaming `GeminiChat` + `Turn` + retry/nudge recovery
 * - Parallel/sequential `Scheduler` + `PolicyEngine` + `MessageBus`
 * - `LoopDetectionService` 3-layer guard + iterative recovery
 * - `ToolOutputMaskingService` + `ChatCompressionService` + `ContextArchive`
 * - `NextSpeakerChecker` continuation + `InjectionService` live steering
 * - DSH before/after workspace file snapshot verification.
 */
class GeminiClient(
    val chat: GeminiChat,
    private val toolRegistry: ToolRegistry,
    private val policyEngine: PolicyEngine,
    private val modelRouter: ModelRouterService,
    private val baseLlmClient: BaseLlmClient,
    private val memoryManager: MemoryContextManager,
    private val contextArchive: ContextArchive,
    private val maskingService: ToolOutputMaskingService,
    private val compressionService: ChatCompressionService,
    private val recordingService: ChatRecordingService,
    private val loopDetector: LoopDetectionService,
    private val nextSpeakerChecker: NextSpeakerChecker,
    private val goalReviewer: GoalReviewer = GoalReviewer(baseLlmClient),
    private val injectionService: InjectionService,
    private val topicState: TopicState,
    private val agentRegistry: AgentRegistry,
    private val hookSystem: HookSystem = HookSystem(),
    private val maxSessionTurns: Int = 36,
    private val autoCompressThresholdRatio: Float = 0.82f,
    private val enableNextSpeakerCheck: Boolean = true,
    private val enableLoopDetection: Boolean = true,
    private val enableVerificationGate: Boolean = true,
    private val missionIdForMetadata: String = "",
    initialUsage: TokenUsage = TokenUsage(),
) {
    private var approvedPlanPath: String? = null
    private var totalUsage = initialUsage

    fun snapshotTotalUsage(): TokenUsage = totalUsage

    fun snapshotApprovedPlanPath(): String? = approvedPlanPath

    fun updateApprovedPlanPath(path: String?) {
        approvedPlanPath = path
        val mode = policyEngine.approvalMode
        val modelId = modelRouter.selectActiveTarget(mode).model.modelId
        recordingService.recordMetadata(
            RecordedSessionMetadata(
                missionId = missionIdForMetadata,
                modelId = modelId,
                topicTitle = topicState.currentTitle,
                approvedPlanPath = approvedPlanPath,
                totalUsage = totalUsage,
            )
        )
    }

    suspend fun compressHistoryNow(force: Boolean = true): ChatCompressionService.CompressionResult {
        val currentTurns = chat.getHistory(curated = false)
        val masked =
            maskingService.maskIfNeeded(
                currentTurns,
                modelRouter.selectActiveTarget(policyEngine.approvalMode).model.modelId,
            )
        val beforeTokens = ChatCompressionService.estimateTurnsTokens(masked.turns)
        hookSystem.firePreCompress(beforeTokens)

        val target = modelRouter.selectSummarizerTarget(policyEngine.approvalMode)
        val updateCheckpoint = compressionService.findPreviousSnapshot(masked.turns) != null
        val res =
            compressionService.compressHistory(
                turns = masked.turns,
                providerSetting = target.providerSetting,
                model = target.model,
                compressionSystemPrompt =
                    PromptProvider.getCompressionPrompt(approvedPlanPath, update = updateCheckpoint),
                approvedPlanPath = approvedPlanPath,
                archiveBeforeCompress = { dropped -> contextArchive.appendTurns(dropped) },
                force = force,
                thresholdRatio = autoCompressThresholdRatio,
            )
        if (res.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
            chat.replaceHistory(res.newHistory, recordCompaction = true)
        } else if (masked.maskedCount > 0) {
            chat.replaceHistory(masked.turns, recordCompaction = false)
        }
        return res
    }

    fun runTurnLoop(
        rawUserPrompt: String,
        attachmentsSummary: String = "",
        mediaParts: List<HistoryPart.InlineMedia> = emptyList(),
        activeTodosSummary: String = "",
        resumedInterruptionNotice: String = "",
        developerContextBlock: String = "",
        reasoningLevel: ReasoningLevel = ReasoningLevel.MEDIUM,
        enableTopicNarration: Boolean = true,
        excludedTools: Set<String> = emptySet(),
        customSystemPromptOverride: String? = null,
        enableAutonomousGoalReview: Boolean = false,
        toolContext: ToolExecutionContext,
    ): Flow<ClientTurnEvent> = channelFlow {
        loopDetector.resetForNewUserTurn()
        goalReviewer.reset()
        val scheduler = Scheduler(toolRegistry = toolRegistry, hookSystem = hookSystem)
        val busCollectorJob =
            launch(start = CoroutineStart.UNDISPATCHED) {
                toolContext.messageBus.events.collect { msg ->
                    if (msg is BusMessage.ToolConfirmationRequested) {
                        send(ClientTurnEvent.ConfirmationRequested(msg.details, msg.subagentName))
                    }
                }
            }

        try {
            when (val hook = hookSystem.fireBeforeAgent(rawUserPrompt)) {
                is HookDecision.Block -> {
                    val out = hook.syntheticOutput ?: "Blocked by hook: ${hook.reason}"
                    send(ClientTurnEvent.ContentDelta(out))
                    send(ClientTurnEvent.TurnCompleted(out, 0, emptyList(), ""))
                    return@channelFlow
                }
                is HookDecision.Stop -> {
                    send(ClientTurnEvent.TurnCompleted("Stopped by hook: ${hook.reason}", 0, emptyList(), ""))
                    return@channelFlow
                }
                HookDecision.Continue -> Unit
            }

            val workspaceRoot = toolContext.workspaceRootProvider()
            val beforeSnapshot = WorkspaceDiscovery.snapshotWorkspace(workspaceRoot)

            // Refresh workspace skills & custom subagents on each turn in case files changed dynamically.
            toolContext.skillManager.discoverSkills()
            val mode = policyEngine.approvalMode
            agentRegistry.refresh(mode)

            // Refresh static prompt prefix once at turn start; preserve prompt cache invariance across steps unless
            // mode, active model, or mid-turn dynamic browser tool activation changes.
            chat.promptCacheKey = missionIdForMetadata.takeIf { it.isNotBlank() }
            chat.reasoningLevel = reasoningLevel
            val target = modelRouter.selectActiveTarget(mode)
            val promptConfig =
                PromptProvider.SystemPromptConfig(
                    interactive = toolContext.messageBus.turnOrigin == TurnOrigin.USER,
                    approvalMode = mode,
                    plansDirPath = toolContext.plansDir.absolutePath,
                    topicUpdateNarration = enableTopicNarration,
                    memoryMarkdown = memoryManager.formatForPrompt(),
                    skillsXml = toolContext.skillManager.renderAvailableSkillsXml(),
                    subagents =
                        agentRegistry.getAllDefinitions(mode).map {
                            PromptProvider.SubagentSummary(it.name, it.description)
                        },
                    workspacePath = workspaceRoot.absolutePath,
                    isGitRepo = File(workspaceRoot, ".git").exists(),
                    modelId = target.model.modelId,
                    systemPromptOverride = customSystemPromptOverride,
                )
            var cachedPromptMode = mode
            var cachedPromptModelId = target.model.modelId
            var browserInteractiveUnlocked = SECONDARY_BROWSER_TOOLS.any { it !in excludedTools }
            val buildEffectiveExcludedTools = { modelId: String ->
                val dynamicUnlock = if (browserInteractiveUnlocked) emptySet() else SECONDARY_BROWSER_TOOLS
                (excludedTools - if (browserInteractiveUnlocked) SECONDARY_BROWSER_TOOLS else emptySet()) +
                    dynamicUnlock +
                    ModelToolPolicy.surfaceFor(modelId).hidden
            }
            chat.tools =
                toolRegistry.toProviderTools(
                    approvalMode = mode,
                    includeSubagentTool = true,
                    excludedTools = buildEffectiveExcludedTools(target.model.modelId),
                )
            val resolvedConfig = promptConfig.copy(availableTools = chat.tools.map { it.name }.toSet())
            chat.systemInstruction = PromptProvider.getCoreSystemPrompt(resolvedConfig)

            val nowIso = ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            val userEnvelope =
                PromptProvider.buildUserTurnEnvelope(
                    userPrompt = rawUserPrompt,
                    timestampIso = nowIso,
                    activeTopicTitle = topicState.currentTitle,
                    activeTodosSummary = activeTodosSummary,
                    attachmentsSummary = attachmentsSummary,
                    resumedInterruptionNotice = resumedInterruptionNotice,
                    developerContextBlock = developerContextBlock,
                )

            val initialInjection = injectionService.drainAndFormatForModel()
            var nextInputTurn: HistoryTurn? =
                HistoryTurn(
                    role = TurnRole.USER,
                    parts =
                        buildList {
                            add(HistoryPart.Text(userEnvelope))
                            if (!initialInjection.isNullOrBlank()) add(HistoryPart.Text(initialInjection))
                            addAll(mediaParts)
                        },
                    isUserTurnBoundary = true,
                    topicTitle = topicState.currentTitle.takeIf { it.isNotBlank() },
                )

            var stepCount = 0
            var tokenContinuations = 0
            var untrustedTainted = toolContext.untrustedContextTainted
            val accumulatedFinalText = StringBuilder()
            val unverifiedModifiedPaths = LinkedHashSet<String>()
            var verificationNudgeSent = false
            var hadProgressThisRound = false
            var hadToolActivityInTurn = false
            var hasToolActivitySinceLastNarrative = false
            var exitedOnFinalAssistantReply = false
            var lastAutoCompressStep = -10
            var lastCompressedTokenMark = 0
            val recentToolTrail = mutableListOf<String>()
            val liveTodosRef = java.util.concurrent.atomic.AtomicReference(activeTodosSummary)
            val turnDiffTracker = toolContext.turnDiffTracker ?: TurnDiffTracker(workspaceRoot)
            val liveToolContext =
                toolContext.copy(
                    onTodosChanged = { items ->
                        liveTodosRef.set(items.joinToString("\n") { "- [${it.state.name.lowercase()}] ${it.title}" })
                        toolContext.onTodosChanged(items)
                    },
                    turnDiffTracker = turnDiffTracker,
                )

            while (stepCount < maxSessionTurns) {
                stepCount++
                val activeMode = policyEngine.approvalMode
                val currentTarget = modelRouter.selectActiveTarget(activeMode)

                // Rebuild system prompt or tool declarations ONLY when approval mode, active model, or dynamic browser
                // unlock actually changed, preserving prompt prefix KV cache hits across tool steps.
                val browserUnlockedNow = browserInteractiveUnlocked
                if (activeMode != cachedPromptMode || currentTarget.model.modelId != cachedPromptModelId) {
                    cachedPromptMode = activeMode
                    cachedPromptModelId = currentTarget.model.modelId
                    chat.tools =
                        toolRegistry.toProviderTools(
                            activeMode,
                            includeSubagentTool = true,
                            excludedTools = buildEffectiveExcludedTools(currentTarget.model.modelId),
                        )
                    chat.systemInstruction =
                        PromptProvider.getCoreSystemPrompt(
                            promptConfig.copy(
                                approvalMode = activeMode,
                                modelId = currentTarget.model.modelId,
                                availableTools = chat.tools.map { it.name }.toSet(),
                            )
                        )
                } else if (
                    browserUnlockedNow &&
                        chat.tools.none { it.name == "browser_inspect" } &&
                        "browser_open" !in excludedTools
                ) {
                    chat.tools =
                        toolRegistry.toProviderTools(
                            activeMode,
                            includeSubagentTool = true,
                            excludedTools = buildEffectiveExcludedTools(currentTarget.model.modelId),
                        )
                    chat.systemInstruction =
                        PromptProvider.getCoreSystemPrompt(
                            promptConfig.copy(
                                approvalMode = activeMode,
                                modelId = currentTarget.model.modelId,
                                availableTools = chat.tools.map { it.name }.toSet(),
                            )
                        )
                }

                // Context management pass: mask huge old tool outputs, and auto-compress if nearing budget (with
                // cooldown so low-yield compactions cannot loop every turn).
                val masked = maskingService.maskIfNeeded(chat.getHistory(curated = false), currentTarget.model.modelId)
                if (masked.maskedCount > 0) {
                    chat.replaceHistory(masked.turns, recordCompaction = false)
                }
                val currentHistoryForCompress = chat.getHistory(curated = false)
                val estBeforeCompress = ChatCompressionService.estimateTurnsTokens(currentHistoryForCompress)
                val canAttemptAutoCompress =
                    (stepCount - lastAutoCompressStep >= 3) || (estBeforeCompress >= lastCompressedTokenMark + 16_000)
                if (
                    canAttemptAutoCompress &&
                        compressionService.shouldCompress(
                            currentHistoryForCompress,
                            currentTarget.model.modelId,
                            autoCompressThresholdRatio,
                        )
                ) {
                    lastAutoCompressStep = stepCount
                    val comp = compressHistoryNow(force = false)
                    lastCompressedTokenMark = comp.newTokenCount
                    if (comp.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
                        send(
                            ClientTurnEvent.ContextCompressed(
                                beforeTokens = comp.originalTokenCount,
                                afterTokens = comp.newTokenCount,
                                archivedTurnsCount = contextArchive.readAll().size,
                            )
                        )
                    }
                }

                val pendingCalls = mutableListOf<PendingToolCall>()
                var finishedText = ""
                var finishedReason: String? = null
                var invalidStreamMsg: String? = null
                var overflowCompressedThisStep = false
                val promptId = "${toolContext.missionId}_$stepCount"
                val baseUsageBeforeStep = totalUsage
                var stepUsageSnapshot: TokenUsage? = null

                chat
                    .sendMessageStream(
                        promptId = promptId,
                        userTurn = nextInputTurn,
                        approvalMode = activeMode,
                        onContextOverflow = {
                            val forced = compressHistoryNow(force = true)
                            if (forced.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
                                send(
                                    ClientTurnEvent.ContextCompressed(
                                        forced.originalTokenCount,
                                        forced.newTokenCount,
                                        contextArchive.readAll().size,
                                    )
                                )
                                true
                            } else {
                                val currentHistory = chat.getHistory(curated = false)
                                val targetMaxTurns = (currentHistory.size / 2).coerceAtLeast(2)
                                val trimmed = HistoryTrim.dropIndexes(currentHistory, maxTurns = targetMaxTurns)
                                if (trimmed.size < currentHistory.size) {
                                    contextArchive.appendTurns(
                                        currentHistory.subList(0, currentHistory.size - trimmed.size)
                                    )
                                    chat.replaceHistory(trimmed, recordCompaction = true)
                                    true
                                } else {
                                    val shrunk = HistoryTrim.shrinkOversizedParts(currentHistory)
                                    if (shrunk != null) {
                                        chat.replaceHistory(shrunk, recordCompaction = true)
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }
                        },
                    )
                    .collect { event ->
                        when (event) {
                            is GeminiEvent.Content -> {
                                send(ClientTurnEvent.ContentDelta(event.text))
                                if (enableLoopDetection) {
                                    val loop = loopDetector.recordStreamTextDeltaAndCheck(event.text)
                                    if (loop.detected) {
                                        throw LoopDetectedAbort(loop.reason, loop.recoverable)
                                    }
                                }
                            }
                            is GeminiEvent.Thought -> send(ClientTurnEvent.ThoughtDelta(event.subject, event.text))
                            is GeminiEvent.ToolCallRequest -> pendingCalls.addAll(event.calls)
                            is GeminiEvent.UsageUpdate -> {
                                stepUsageSnapshot = stepUsageSnapshot.merge(event.usage)
                                totalUsage = baseUsageBeforeStep + stepUsageSnapshot
                                val ctxTokens = chat.estimateContextTokens()
                                val limit = TokenLimits.tokenLimit(currentTarget.model.modelId)
                                send(ClientTurnEvent.UsageUpdated(totalUsage, ctxTokens, limit))
                            }
                            is GeminiEvent.ContextWindowWillOverflow -> {
                                if (!overflowCompressedThisStep) {
                                    overflowCompressedThisStep = true
                                    val forced = compressHistoryNow(force = true)
                                    if (
                                        forced.status == ChatCompressionService.CompressionStatus.COMPRESSED &&
                                            (forced.originalTokenCount - forced.newTokenCount >= 4_000 ||
                                                forced.newTokenCount <= (forced.originalTokenCount * 0.90).toInt())
                                    ) {
                                        lastAutoCompressStep = stepCount
                                        lastCompressedTokenMark = forced.newTokenCount
                                        send(
                                            ClientTurnEvent.ContextCompressed(
                                                forced.originalTokenCount,
                                                forced.newTokenCount,
                                                contextArchive.readAll().size,
                                            )
                                        )
                                    }
                                }
                            }
                            is GeminiEvent.Retry ->
                                send(
                                    ClientTurnEvent.RetryScheduled(
                                        event.attempt,
                                        event.maxAttempts,
                                        event.delayMs,
                                        event.reason,
                                    )
                                )
                            is GeminiEvent.InvalidStream -> invalidStreamMsg = event.message
                            is GeminiEvent.Finished -> {
                                finishedText = event.assistantText
                                finishedReason = event.finishReason
                            }
                            else -> Unit
                        }
                    }

                loopDetector.resetContentTracking()

                if (pendingCalls.isEmpty()) {
                    if (finishedText.isNotBlank()) {
                        if (accumulatedFinalText.isNotEmpty()) accumulatedFinalText.append("\n\n")
                        accumulatedFinalText.append(finishedText)
                        hasToolActivitySinceLastNarrative = false
                    }

                    // Check injected steering first before deciding to exit!
                    val midTurnSteer = injectionService.drainAndFormatForModel()
                    if (midTurnSteer != null) {
                        nextInputTurn =
                            HistoryTurn(
                                role = TurnRole.USER,
                                parts = listOf(HistoryPart.Text(midTurnSteer)),
                                isUserTurnBoundary = true,
                            )
                        continue
                    }

                    // Auto-continue on MAX_TOKENS / length truncation.
                    val truncatedByLength =
                        finishedReason.equals("MAX_TOKENS", ignoreCase = true) ||
                            finishedReason.equals("length", ignoreCase = true)
                    if (
                        truncatedByLength &&
                            tokenContinuations < 2 &&
                            stepCount < maxSessionTurns - 1 &&
                            finishedText.isNotBlank() &&
                            invalidStreamMsg == null
                    ) {
                        tokenContinuations++
                        send(
                            ClientTurnEvent.NextSpeakerContinue(
                                "Auto-continuing after output token limit ($tokenContinuations/2)"
                            )
                        )
                        nextInputTurn =
                            HistoryTurn(
                                role = TurnRole.USER,
                                parts =
                                    listOf(
                                        HistoryPart.Text(
                                            "Your previous response reached the output token limit. Continue seamlessly from where you stopped without repeating prior text."
                                        )
                                    ),
                            )
                        continue
                    }

                    // Post-edit self-verification gate: nudge once if code/web/build files changed without
                    // verification.
                    if (
                        enableVerificationGate &&
                            !verificationNudgeSent &&
                            unverifiedModifiedPaths.isNotEmpty() &&
                            stepCount < maxSessionTurns - 1 &&
                            toolContext.messageBus.turnOrigin == TurnOrigin.USER &&
                            activeMode != dev.algospider.agent.kernel.policy.ApprovalMode.PLAN &&
                            invalidStreamMsg == null
                    ) {
                        verificationNudgeSent = true
                        val editedPreview = unverifiedModifiedPaths.take(6).joinToString(", ") { "`$it`" }
                        val hasWebUi =
                            unverifiedModifiedPaths.any { p ->
                                p.endsWith(".html", true) ||
                                    p.endsWith(".htm", true) ||
                                    p.endsWith(".css", true) ||
                                    p.endsWith(".js", true) ||
                                    p.endsWith(".tsx", true) ||
                                    p.endsWith(".jsx", true)
                            }
                        val browserHint =
                            if (hasWebUi) {
                                " Also verify the live rendered UI with `browser_open`, `browser_inspect`, and `browser_console_logs` (confirming zero runtime/console errors)."
                            } else {
                                ""
                            }
                        send(ClientTurnEvent.NextSpeakerContinue("Verifying modified files before completing"))
                        nextInputTurn =
                            HistoryTurn(
                                role = TurnRole.USER,
                                parts =
                                    listOf(
                                        HistoryPart.Text(
                                            "Verification gate: you modified $editedPreview without running verification afterward. Run the appropriate build, unit test, or execution check now (`run_shell_command`)$browserHint, confirm observed output, and then provide your final grounded report."
                                        )
                                    ),
                            )
                        continue
                    }

                    // Check NextSpeakerChecker if model finished unexpectedly or incomplete while todos genuinely
                    // remain.
                    if (enableNextSpeakerCheck && stepCount < maxSessionTurns - 1 && invalidStreamMsg == null) {
                        val liveTodosSummary = liveTodosRef.get()
                        val hasPendingTodos =
                            liveTodosSummary.contains("in_progress") || liveTodosSummary.contains("pending")
                        val speakerRes =
                            nextSpeakerChecker.checkNextSpeaker(
                                turns = chat.getHistory(curated = false),
                                providerSetting = currentTarget.providerSetting,
                                model = currentTarget.model,
                                hasUnfinishedTodos = hasPendingTodos,
                                useLlmClassifier = hasPendingTodos && finishedText.length < 400,
                            )
                        if (speakerRes?.nextSpeaker == NextSpeakerChecker.Speaker.MODEL) {
                            send(ClientTurnEvent.NextSpeakerContinue(speakerRes.reasoning))
                            nextInputTurn =
                                HistoryTurn(role = TurnRole.USER, parts = listOf(HistoryPart.Text("Please continue.")))
                            continue
                        }
                    }

                    if (
                        enableAutonomousGoalReview &&
                            hadToolActivityInTurn &&
                            stepCount < maxSessionTurns - 1 &&
                            toolContext.messageBus.turnOrigin == TurnOrigin.USER &&
                            invalidStreamMsg == null
                    ) {
                        val reviewDecision =
                            goalReviewer.evaluateCompletion(
                                objective = rawUserPrompt,
                                turns = chat.getHistory(curated = false),
                                activeTodosSummary = liveTodosRef.get(),
                                hadProgressThisRound = hadProgressThisRound,
                                providerSetting = currentTarget.providerSetting,
                                model = currentTarget.model,
                            )
                        hadProgressThisRound = false
                        if (reviewDecision != null) {
                            when {
                                reviewDecision.shouldContinue -> {
                                    val nextHint =
                                        reviewDecision.verdict.nextStep.ifBlank {
                                            reviewDecision.verdict.reason.ifBlank {
                                                "Complete remaining unverified parts of the objective."
                                            }
                                        }
                                    send(
                                        ClientTurnEvent.NextSpeakerContinue(
                                            "Goal reviewer (${reviewDecision.roundNumber}): ${reviewDecision.verdict.reason}"
                                        )
                                    )
                                    nextInputTurn =
                                        HistoryTurn(
                                            role = TurnRole.USER,
                                            parts =
                                                listOf(
                                                    HistoryPart.Text(
                                                        "Autonomous goal review found unfinished or unverified work: ${reviewDecision.verdict.reason}\nNext required step: $nextHint"
                                                    )
                                                ),
                                        )
                                    continue
                                }
                                reviewDecision.verdict.kind == GoalReviewer.VerdictKind.BLOCKED -> {
                                    val blockReason = reviewDecision.verdict.reason
                                    if (blockReason.isNotBlank() && !accumulatedFinalText.contains(blockReason)) {
                                        if (accumulatedFinalText.isNotEmpty()) accumulatedFinalText.append("\n\n")
                                        accumulatedFinalText.append("Reviewer notice: ").append(blockReason)
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }

                    if (invalidStreamMsg != null && accumulatedFinalText.isEmpty()) {
                        accumulatedFinalText.append(invalidStreamMsg)
                    }
                    exitedOnFinalAssistantReply = true
                    break
                }

                // Execute all requested tool calls through Scheduler (parallel reads + sequential mutations).
                hadToolActivityInTurn = true
                hasToolActivitySinceLastNarrative = true
                exitedOnFinalAssistantReply = false
                val outcomes =
                    scheduler.scheduleAll(pendingCalls, liveToolContext, untrustedTainted) { schedEvent ->
                        when (schedEvent) {
                            is SchedulerEvent.StatusUpdate -> send(ClientTurnEvent.ToolStatus(schedEvent))
                            is SchedulerEvent.LiveOutput -> send(ClientTurnEvent.ToolLiveOutput(schedEvent))
                        }
                    }

                // Record concise grounded tool outcomes for final wrap-up synthesis if step budget runs out.
                for (outcome in outcomes) {
                    val tag = if (outcome.result.isError) "ERR" else "OK"
                    val summaryLine =
                        outcome.result.displayMarkdown
                            .lineSequence()
                            .firstOrNull { it.isNotBlank() }
                            .orEmpty()
                            .ifBlank { outcome.displayTitle }
                            .take(140)
                    recentToolTrail.add("[$tag] ${outcome.toolName}: $summaryLine")
                    if (recentToolTrail.size > 24) recentToolTrail.removeAt(0)
                }

                // Propagate untrusted context taint, browser unlock, and post-edit verification tracker.
                if (outcomes.any { it.toolName == "browser_open" && !it.result.isError }) {
                    browserInteractiveUnlocked = true
                }
                if (outcomes.any { it.result.llmContent.contains("<untrusted_context") }) {
                    untrustedTainted = true
                }
                for (outcome in outcomes) {
                    if (!outcome.result.isError) {
                        if (
                            outcome.result.modifiedFiles.isNotEmpty() ||
                                isVerificationOutcome(outcome.toolName, outcome.argsJson)
                        ) {
                            hadProgressThisRound = true
                        }
                    }
                    if (!outcome.result.isError && isVerificationOutcome(outcome.toolName, outcome.argsJson)) {
                        unverifiedModifiedPaths.clear()
                    }
                    if (!outcome.result.isError && outcome.result.modifiedFiles.isNotEmpty()) {
                        outcome.result.modifiedFiles.filter(::isVerifiableCodePath).forEach {
                            unverifiedModifiedPaths.add(it)
                        }
                    }
                }

                var loopRecoveryText: String? = null
                if (enableLoopDetection) {
                    for (outcome in outcomes) {
                        val loop =
                            loopDetector.recordToolCallAndCheck(
                                toolName = outcome.toolName,
                                canonicalArgsJson = outcome.argsJson,
                                isError = outcome.result.isError,
                                errorSnippet = outcome.result.llmContent,
                                outputSnippet = outcome.result.llmContent,
                            )
                        if (loop.detected) {
                            if (loop.recoverable) {
                                loopRecoveryText = loopDetector.consumeRecoveryPrompt(loop.reason)
                                send(ClientTurnEvent.LoopRecoveryTriggered(loop.reason, terminated = false))
                                break
                            } else {
                                send(ClientTurnEvent.LoopRecoveryTriggered(loop.reason, terminated = true))
                                val abortMsg = "Stopped after repeated execution loop: ${loop.reason}"
                                hookSystem.fireAfterAgent(abortMsg)
                                send(
                                    ClientTurnEvent.TurnCompleted(
                                        abortMsg,
                                        stepCount,
                                        emptyList(),
                                        currentTarget.model.modelId,
                                    )
                                )
                                return@channelFlow
                            }
                        }
                    }

                    if (loopRecoveryText == null) {
                        val llmLoop =
                            loopDetector.onTurnCompletedAndCheckLlm(
                                history = chat.getHistory(curated = false),
                                providerSetting = currentTarget.providerSetting,
                                model = currentTarget.model,
                            )
                        if (llmLoop.detected) {
                            if (llmLoop.recoverable) {
                                loopRecoveryText = loopDetector.consumeRecoveryPrompt(llmLoop.reason)
                                send(ClientTurnEvent.LoopRecoveryTriggered(llmLoop.reason, terminated = false))
                            } else {
                                send(ClientTurnEvent.LoopRecoveryTriggered(llmLoop.reason, terminated = true))
                                val abortMsg = "Stopped due to detected cognitive loop: ${llmLoop.reason}"
                                hookSystem.fireAfterAgent(abortMsg)
                                send(
                                    ClientTurnEvent.TurnCompleted(
                                        abortMsg,
                                        stepCount,
                                        emptyList(),
                                        currentTarget.model.modelId,
                                    )
                                )
                                return@channelFlow
                            }
                        }
                    }
                }

                val responseParts =
                    outcomes.map { o ->
                        HistoryPart.FunctionResponse(
                            id = o.callId,
                            name = o.toolName,
                            responseText = o.result.llmContent,
                            isError = o.result.isError,
                        )
                    }
                val toolMediaParts = outcomes.flatMap { it.result.mediaParts }
                val injectedAfterTools = injectionService.drainAndFormatForModel()
                val trailingNotes =
                    listOfNotNull(loopRecoveryText, injectedAfterTools)
                        .filter { it.isNotBlank() }
                        .map { HistoryPart.Text(it) }

                nextInputTurn =
                    HistoryTurn(role = TurnRole.USER, parts = responseParts + toolMediaParts + trailingNotes)
            }

            val afterSnapshot = WorkspaceDiscovery.snapshotWorkspace(workspaceRoot)
            val diffFiles = WorkspaceDiscovery.diffSnapshots(beforeSnapshot, afterSnapshot).map { it.relativePath }
            val hitStepLimit = stepCount >= maxSessionTurns && !exitedOnFinalAssistantReply
            val needsFinalWrapUp =
                (hadToolActivityInTurn || accumulatedFinalText.isBlank()) &&
                    (accumulatedFinalText.isBlank() || hasToolActivitySinceLastNarrative || hitStepLimit)
            val finalOutput =
                if (needsFinalWrapUp) {
                    val wrapUpSummary =
                        synthesizeFinalWrapUpSummary(
                            userObjective = rawUserPrompt,
                            history = chat.getHistory(curated = false),
                            modelTarget = modelRouter.selectActiveTarget(policyEngine.approvalMode),
                            diffFiles = diffFiles,
                            recentToolTrail = recentToolTrail,
                            activeTodos = liveTodosRef.get(),
                            stepsExecuted = stepCount,
                            maxSteps = maxSessionTurns,
                            hitStepLimit = hitStepLimit,
                        )
                    if (wrapUpSummary.isNotBlank()) {
                        chat.appendTurn(
                            HistoryTurn(role = TurnRole.MODEL, parts = listOf(HistoryPart.Text(wrapUpSummary)))
                        )
                        send(ClientTurnEvent.ContentDelta(wrapUpSummary))
                        wrapUpSummary
                    } else {
                        accumulatedFinalText.toString()
                    }
                } else {
                    accumulatedFinalText.toString()
                }
            hookSystem.fireAfterAgent(finalOutput)
            recordingService.recordMetadata(
                RecordedSessionMetadata(
                    missionId = toolContext.missionId,
                    modelId = target.model.modelId,
                    topicTitle = topicState.currentTitle,
                    approvedPlanPath = approvedPlanPath,
                    totalUsage = totalUsage,
                )
            )
            send(
                ClientTurnEvent.TurnCompleted(
                    finalText = finalOutput,
                    turnsExecuted = stepCount,
                    verifiedFilesChanged = diffFiles,
                    modelId = target.model.modelId,
                    turnDiff = turnDiffTracker.buildSummary(),
                )
            )
        } catch (loopAbort: LoopDetectedAbort) {
            if (loopAbort.recoverable) {
                val notice = loopDetector.consumeRecoveryPrompt(loopAbort.message.orEmpty())
                send(ClientTurnEvent.LoopRecoveryTriggered(loopAbort.message.orEmpty(), terminated = false))
                val msg = "Interrupted repetitive stream output: $notice"
                send(ClientTurnEvent.TurnCompleted(msg, 1, emptyList(), ""))
            } else {
                send(ClientTurnEvent.LoopRecoveryTriggered(loopAbort.message.orEmpty(), terminated = true))
                throw loopAbort
            }
        } finally {
            busCollectorJob.cancel()
        }
    }

    private suspend fun synthesizeFinalWrapUpSummary(
        userObjective: String,
        history: List<HistoryTurn>,
        modelTarget: RoutedTarget,
        diffFiles: List<String>,
        recentToolTrail: List<String>,
        activeTodos: String,
        stepsExecuted: Int,
        maxSteps: Int,
        hitStepLimit: Boolean,
    ): String {
        val diffBlock =
            if (diffFiles.isEmpty()) "None recorded." else diffFiles.take(18).joinToString("\n") { "- `$it`" }
        val trailBlock =
            if (recentToolTrail.isEmpty()) "No recent tool outputs recorded."
            else recentToolTrail.takeLast(16).joinToString("\n")
        val todosBlock = activeTodos.ifBlank { "No checklist active." }
        val statusNote =
            if (hitStepLimit) "The turn reached the step budget ($stepsExecuted/$maxSteps steps)."
            else "Tool execution finished without a concluding user summary."

        val wrapUpPrompt =
            """
            $statusNote
            Do NOT call any tools. Write a concise, accurate final summary for the user based strictly on observed conversation history and tool outputs above.
            Include:
            1. What was completed and verified (cite exact files, commands, or test/browser results actually observed).
            2. Modified files (if any):
            $diffBlock
            3. Recent tool outcomes:
            $trailBlock
            4. Checklist status:
            $todosBlock
            5. Remaining work or next concrete step if the objective is incomplete.

            User request: ${userObjective.take(600)}
            """
                .trimIndent()

        val recentMessages = HistoryHardening.toPlainTextMessages(history.takeLast(14))
        val summarySystem =
            UIMessage(
                role = MessageRole.SYSTEM,
                parts =
                    listOf(
                        UIMessagePart.Text(
                            "You are a concise engineering summarizer. Summarize strictly verified outcomes, file paths, and command results from the session without using any emojis, filler, or speculation."
                        )
                    ),
            )
        val requestMessages =
            listOf(summarySystem) +
                recentMessages +
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(wrapUpPrompt)))

        val llmSummary =
            runCatching {
                    val reply =
                        baseLlmClient.generateTextWithRetry(
                            providerSetting = modelTarget.providerSetting,
                            model = modelTarget.model,
                            messages = requestMessages,
                            temperature = null,
                            topP = null,
                            maxTokens = 4_096,
                            maxAttempts = 2,
                        )
                    val rawText =
                        reply.choices
                            .firstOrNull()
                            ?.message
                            ?.parts
                            ?.filterIsInstance<UIMessagePart.Text>()
                            ?.joinToString("\n") { it.text }
                            .orEmpty()
                    Turn.sanitizeModelControlArtifacts(rawText).trim()
                }
                .getOrNull()
                ?.takeIf { it.length >= 24 }

        if (!llmSummary.isNullOrBlank()) {
            return llmSummary
        }
        return buildDeterministicFallbackSummary(
            diffFiles = diffFiles,
            recentToolTrail = recentToolTrail,
            activeTodos = activeTodos,
            stepsExecuted = stepsExecuted,
            maxSteps = maxSteps,
            hitStepLimit = hitStepLimit,
        )
    }

    private fun buildDeterministicFallbackSummary(
        diffFiles: List<String>,
        recentToolTrail: List<String>,
        activeTodos: String,
        stepsExecuted: Int,
        maxSteps: Int,
        hitStepLimit: Boolean,
    ): String = buildString {
        if (hitStepLimit) {
            append("## Partial Progress Summary ($stepsExecuted/$maxSteps steps)\n\n")
        } else {
            append("## Session Summary\n\n")
        }
        if (diffFiles.isNotEmpty()) {
            append("### Files Changed (${diffFiles.size})\n")
            diffFiles.take(15).forEach { append("- `").append(it).append("`\n") }
            if (diffFiles.size > 15) append("- ...and ").append(diffFiles.size - 15).append(" more\n")
            append('\n')
        }
        if (recentToolTrail.isNotEmpty()) {
            append("### Recent Tool Activity\n")
            recentToolTrail.takeLast(8).forEach { append("- ").append(it).append('\n') }
            append('\n')
        }
        if (activeTodos.isNotBlank()) {
            append("### Checklist Status\n").append(activeTodos).append("\n\n")
        }
        if (hitStepLimit) {
            append("Send **continue** if you want me to pick up the remaining work in the next turn.")
        }
    }

    private fun isVerificationOutcome(toolName: String, argsJson: String): Boolean =
        when (toolName) {
            "run_shell_command",
            "run_diagnostics",
            "browser_inspect",
            "browser_console_logs",
            "browser_network_logs",
            "browser_screenshot",
            "browser_wait",
            "browser_eval" -> true
            "delegate_to_agent",
            "dispatch_parallel_agents" ->
                argsJson.contains("verifier", ignoreCase = true) ||
                    argsJson.contains("browser_qa", ignoreCase = true) ||
                    argsJson.contains("reviewer", ignoreCase = true)
            else -> false
        }

    private fun isVerifiableCodePath(path: String): Boolean {
        val norm = path.replace('\\', '/').lowercase()
        if (
            norm.contains("/plans/") ||
                norm.startsWith("plans/") ||
                norm.contains("/.agent/") ||
                norm.contains("/.gemini/")
        ) {
            return false
        }
        val fileName = norm.substringAfterLast('/')
        if (fileName in setOf("makefile", "dockerfile", "cmakelists.txt", "gradlew")) return true
        val ext = fileName.substringAfterLast('.', "")
        return ext in VERIFIABLE_EXTENSIONS
    }

    private class LoopDetectedAbort(message: String, val recoverable: Boolean) : RuntimeException(message)

    companion object {
        private val SECONDARY_BROWSER_TOOLS =
            setOf(
                "browser_inspect",
                "browser_read_article",
                "browser_click",
                "browser_type",
                "browser_eval",
                "browser_console_logs",
                "browser_screenshot",
                "browser_wait",
                "browser_network_logs",
            )

        private val VERIFIABLE_EXTENSIONS =
            setOf(
                "kt",
                "kts",
                "java",
                "py",
                "js",
                "jsx",
                "mjs",
                "cjs",
                "ts",
                "tsx",
                "html",
                "htm",
                "css",
                "scss",
                "rs",
                "go",
                "c",
                "cpp",
                "cc",
                "h",
                "hpp",
                "sh",
                "bash",
                "xml",
                "gradle",
                "toml",
                "yaml",
                "yml",
            )
    }
}
