package dev.algospider.agent.kernel

import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.bus.AgentDomainEvent
import dev.algospider.agent.kernel.bus.AgentEventBus
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationOutcome
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.ExperienceCard
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyDecision
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.InjectionSource
import dev.algospider.agent.kernel.services.SessionTitleGenerator
import dev.algospider.agent.kernel.services.WorkspaceHookLoader
import dev.algospider.agent.kernel.skills.SkillDefinition
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.terminal.runtime.TerminalPaths
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.EnvironmentPreflight
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.GitSummary
import dev.algospider.agent.workspace.LocalStoragePaths
import dev.algospider.agent.workspace.MergePreviewResult
import dev.algospider.agent.workspace.NativeWorkspaceBridge
import dev.algospider.agent.workspace.StorageTier
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AgentRunConfig(
    val providerSetting: ProviderSetting,
    val model: Model,
    val mode: AgentMode,
    val autonomyPolicy: AutonomyPolicy,
    val enabledGroups: Set<ToolCapabilityGroup>,
    val thinkingMode: AgentThinkingMode,
    val maxSteps: Int = 60,
    val approvalModeOverride: ApprovalMode? = null,
    val workspaceRootPath: String? = null,
    val fallbackProviderSetting: ProviderSetting? = null,
    val fallbackModel: Model? = null,
    val fastProviderSetting: ProviderSetting? = null,
    val fastModel: Model? = null,
    val enableNextSpeakerCheck: Boolean = true,
    val enableLoopDetection: Boolean = true,
    val enableVerificationGate: Boolean = true,
    val autoCompressThresholdRatio: Float = 0.82f,
    val customPolicyRules: List<PolicyRule> = emptyList(),
    val developerSnapshot: DeveloperContextSnapshot? = null,
) {
    fun effectiveApprovalMode(): ApprovalMode =
        approvalModeOverride
            ?: if (mode == AgentMode.AUTONOMOUS || autonomyPolicy == AutonomyPolicy.FULL_AUTO) {
                ApprovalMode.YOLO
            } else {
                autonomyPolicy.toApprovalMode(mode)
            }
}

data class QueuedPromptItem(
    val id: String,
    val missionId: String,
    val text: String,
    val attachmentLabels: List<String>,
    val attachments: List<ContextAttachment>,
    val extraParts: List<UIMessagePart>,
    val config: AgentRunConfig,
    val queuedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Unified Antigravity Mobile Agent Kernel powered by modular subcomponents: [MissionRuntimeManager]
 * (runtime/cache/hooks), [TimelineReducer] (event->UI projection), [TurnPersistenceCoordinator] (throttled disk
 * writes), and [AgentEventBus] (decoupled domain events).
 */
class DynamicAgentKernel(
    private val providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
    private val missionRepo: MissionRepository,
    private val toolHub: DynamicToolHub,
    private val workspaceRootProvider: () -> File,
    private val gitEngine: GitEngine,
    private val shellBridge: ShellBridge,
    private val browserBridge: BrowserBridge,
    private val mcpBridge: McpBridge,
) {
    constructor(
        providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
        missionRepo: MissionRepository,
        toolHub: DynamicToolHub,
        workspaceRootProvider: () -> File,
        gitEngine: GitEngine,
        terminalRuntime: TerminalRuntime,
        browserController: BrowserSessionController,
        mcpClient: DynamicMcpClient,
    ) : this(
        providerResolver = providerResolver,
        missionRepo = missionRepo,
        toolHub = toolHub,
        workspaceRootProvider = workspaceRootProvider,
        gitEngine = gitEngine,
        shellBridge = terminalRuntime.asShellBridge(),
        browserBridge = browserController.asBrowserBridge(),
        mcpBridge = mcpClient.asMcpBridge(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val titleGenerator by lazy { SessionTitleGenerator(BaseLlmClient(providerResolver)) }
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val gateToMission = ConcurrentHashMap<String, String>()

    val eventBus = AgentEventBus()

    private val persistence = TurnPersistenceCoordinator(missionRepo, scope, eventBus)

    private val stateRoot: File
        get() = File(missionRepo.rootDir, "kernel-state").apply { mkdirs() }

    private val globalMemoryDir: File
        get() = File(stateRoot, "global").apply { mkdirs() }

    private val runtimeManager =
        MissionRuntimeManager(
            providerResolver = providerResolver,
            workspaceRootProvider = workspaceRootProvider,
            stateRootProvider = { stateRoot },
            globalMemoryDirProvider = { globalMemoryDir },
            shellBridge = shellBridge,
            mcpBridge = mcpBridge,
            eventBus = eventBus,
        )

    private val _needsYouGates = MutableStateFlow<List<NeedsYouGate>>(emptyList())
    val needsYouGates: StateFlow<List<NeedsYouGate>> = _needsYouGates.asStateFlow()

    private val _queuedPrompts = MutableStateFlow<Map<String, List<QueuedPromptItem>>>(emptyMap())
    val queuedPrompts: StateFlow<Map<String, List<QueuedPromptItem>>> = _queuedPrompts.asStateFlow()

    private val _activeRunningMissionCount = MutableStateFlow(0)
    val activeRunningMissionCount: StateFlow<Int> = _activeRunningMissionCount.asStateFlow()

    val missions: StateFlow<List<MissionRecord>> = missionRepo.missions

    private val timelineReducer =
        TimelineReducer(
            persistence = persistence,
            eventBus = eventBus,
            gateToMission = gateToMission,
            needsYouGates = _needsYouGates,
            onWorkspaceMutated = { toolHub.onWorkspaceMutated() },
        )

    private fun refreshRunningMissionCount() {
        _activeRunningMissionCount.value = runningJobs.values.count { it.isActive }
    }

    fun startTurn(
        missionId: String,
        promptText: String,
        attachments: List<ContextAttachment>,
        extraParts: List<UIMessagePart>,
        config: AgentRunConfig,
    ) {
        val current = missionRepo.getMission(missionId) ?: return
        val trimmed = promptText.trim()
        if (trimmed.isEmpty()) return

        if (runningJobs[missionId]?.isActive == true && trimmed != "/compress") {
            val queued =
                QueuedPromptItem(
                    id = UUID.randomUUID().toString(),
                    missionId = missionId,
                    text = trimmed,
                    attachmentLabels = attachments.map { it.label },
                    attachments = attachments,
                    extraParts = extraParts,
                    config = config,
                )
            _queuedPrompts.update { cur ->
                val list = cur[missionId].orEmpty() + queued
                cur + (missionId to list)
            }
            return
        }

        runningJobs[missionId]?.cancel()

        val job =
            scope.launch {
                val runtime = runtimeManager.ensureRuntime(missionId, config, current, runningJobs.keys.toSet())
                val effectiveWorkspaceRoot = runtime.lockedWorkspaceRoot ?: workspaceRootProvider()
                val attachmentLabels = attachments.map { it.label }

                if (trimmed == "/compress") {
                    compressMissionInternal(missionId, runtime)
                    return@launch
                }

                val turnIndex = current.timeline.count { it is TimelineEntry.PromptEntry }
                val preTurnCp =
                    runCatching { runtime.checkpointService.createTurnSnapshot(turnIndex, trimmed) }.getOrNull()
                if (preTurnCp != null) {
                    eventBus.publish(AgentDomainEvent.CheckpointRecorded(missionId, preTurnCp.id, preTurnCp.label))
                }

                val expandedPrompt =
                    DynamicContextAssembler.expandSlashCommand(
                        rawInput = trimmed,
                        workspaceRoot = effectiveWorkspaceRoot,
                        globalConfigDir = globalMemoryDir,
                        mcpBridge = mcpBridge,
                    )
                val attachmentsContext =
                    DynamicContextAssembler.buildAttachmentsContextBlock(
                        workspaceRoot = effectiveWorkspaceRoot,
                        attachments = attachments,
                        gitEngine = gitEngine,
                        shellBridge = shellBridge,
                        browserState = browserBridge.state,
                        mcpBridge = mcpBridge,
                        checkpointService = runtime.checkpointService,
                    )
                val prevGroundedPath = runtime.lastGroundedWorkspacePath
                val currentRootPath = effectiveWorkspaceRoot.absolutePath
                val workspaceSwitched = prevGroundedPath != null && prevGroundedPath != currentRootPath
                if (workspaceSwitched) {
                    runtime.repoMapService.invalidate()
                    runtime.fileObservationTracker.refreshObservedFiles()
                    runtime.memoryManager.refresh()
                }
                runtime.lastGroundedWorkspacePath = currentRootPath

                val prootBinDirs = TerminalPaths.resolveGuestPathDirs(missionRepo.rootDir)
                val hasSandbox = File(missionRepo.rootDir, "local/sandbox/usr/bin").isDirectory
                val preflightBlock =
                    runCatching {
                            EnvironmentPreflight.probe(
                                    effectiveWorkspaceRoot,
                                    extraBinDirs = prootBinDirs,
                                    includeHostPath = !hasSandbox,
                                )
                                .formatConciseSummary()
                                .takeIf { it.isNotBlank() }
                        }
                        .getOrNull()
                        .orEmpty()
                val developerContextBlock =
                    buildDeveloperContextBlock(
                        root = effectiveWorkspaceRoot,
                        previousRootPath = prevGroundedPath.takeIf { workspaceSwitched },
                        snapshot = config.developerSnapshot,
                        preflightSummary = preflightBlock,
                    )
                val mediaParts =
                    extraParts.mapNotNull { part ->
                        when (part) {
                            is UIMessagePart.Image -> HistoryPart.InlineMedia("image/png", part.url)
                            is UIMessagePart.Audio -> HistoryPart.InlineMedia("audio/mp3", part.url)
                            is UIMessagePart.Document -> HistoryPart.InlineMedia(part.mime, part.url, part.fileName)
                            else -> null
                        }
                    }

                val userEntry =
                    TimelineEntry.PromptEntry(
                        id = UUID.randomUUID().toString(),
                        text = trimmed,
                        attachmentLabels = attachmentLabels,
                        mode = config.mode,
                        turnIndex = turnIndex,
                        checkpointId = preTurnCp?.id,
                    )
                val initialTitle =
                    if (current.title == "New Mission") SessionTitleGenerator.fallbackTitle(trimmed) else current.title
                val shouldGenerateTitleAsync =
                    current.title == "New Mission" && turnIndex == 0 && config.mode != AgentMode.FAST
                val startStatus =
                    if (runtime.policyEngine.approvalMode == ApprovalMode.PLAN) "Planning..." else "Thinking..."

                missionRepo.upsert(
                    current.copy(
                        title = initialTitle,
                        mode = config.mode,
                        approvalMode = runtime.policyEngine.approvalMode,
                        isRunning = true,
                        statusLabel = startStatus,
                        modelDisplayName = config.model.displayName,
                        updatedAt = System.currentTimeMillis(),
                        timeline = current.timeline + userEntry,
                    )
                )

                if (shouldGenerateTitleAsync) {
                    val titleProvider = config.fastProviderSetting ?: config.providerSetting
                    val titleModel = config.fastModel ?: config.model
                    scope.launch {
                        val generated = titleGenerator.generateTitle(trimmed, titleProvider, titleModel)
                        if (generated.isNotBlank() && generated != initialTitle) {
                            persistence.updateAndFlushImmediately(missionId) { latest ->
                                if (latest.title == initialTitle || latest.title == "New Mission") {
                                    latest.copy(title = generated)
                                } else {
                                    latest
                                }
                            }
                        }
                    }
                }

                val activeBoardEntryId = AtomicReference<String?>(null)
                val toolCtx = buildToolExecutionContext(missionId, runtime, activeBoardEntryId)
                val tracker = TimelineSegmentTracker(turnStartMs = System.currentTimeMillis())

                runCatching { runtime.memoryManager.refreshWithChanges() }
                    .getOrNull()
                    ?.takeUnless { it.isEmpty }
                    ?.let { delta ->
                        runtime.injectionService.addInjection(
                            "<instruction_update>\n${delta.formatForModel()}\n</instruction_update>",
                            InjectionSource.SYSTEM_NOTICE,
                        )
                    }

                var wasCancelled = false
                try {
                    val todosSummary =
                        missionRepo.getMission(missionId)?.tasks.orEmpty().joinToString("\n") {
                            "- [${it.state.name.lowercase()}] ${it.title}"
                        }
                    val reasoningLevel =
                        when (config.thinkingMode) {
                            AgentThinkingMode.OFF -> ReasoningLevel.OFF
                            AgentThinkingMode.AUTO -> ReasoningLevel.AUTO
                            AgentThinkingMode.MEDIUM -> ReasoningLevel.MEDIUM
                            AgentThinkingMode.HIGH -> ReasoningLevel.HIGH
                        }
                    val excluded =
                        computeExcludedTools(config, missionId, expandedPrompt, attachments, effectiveWorkspaceRoot)
                    runtime.session.runPrompt(
                        prompt = expandedPrompt,
                        attachmentsSummary = attachmentsContext,
                        mediaParts = mediaParts,
                        activeTodosSummary = todosSummary,
                        developerContextBlock = developerContextBlock,
                        reasoningLevel = reasoningLevel,
                        enableTopicNarration = config.mode != AgentMode.FAST,
                        excludedTools = excluded,
                        enableAutonomousGoalReview = config.mode == AgentMode.AUTONOMOUS,
                        toolContext = toolCtx,
                        onEvent = { ev ->
                            timelineReducer.reduceSessionEvent(
                                missionId = missionId,
                                ev = ev,
                                tracker = tracker,
                                approvalModeProvider = {
                                    runtimeManager[missionId]?.policyEngine?.approvalMode ?: ApprovalMode.DEFAULT
                                },
                            )
                        },
                    )
                } catch (_: CancellationException) {
                    wasCancelled = true
                    timelineReducer.appendTimeline(
                        missionId,
                        TimelineEntry.ErrorEntry(UUID.randomUUID().toString(), "Stopped by user"),
                    )
                    persistence.updateAndFlushImmediately(missionId) {
                        it.copy(isRunning = false, statusLabel = "Stopped", updatedAt = System.currentTimeMillis())
                    }
                } catch (t: Throwable) {
                    val errText = t.message ?: t::class.simpleName ?: "Unknown error"
                    timelineReducer.appendTimeline(
                        missionId,
                        TimelineEntry.ErrorEntry(UUID.randomUUID().toString(), errText),
                    )
                    persistence.updateAndFlushImmediately(missionId) {
                        it.copy(isRunning = false, statusLabel = "Error", updatedAt = System.currentTimeMillis())
                    }
                } finally {
                    timelineReducer.finalizeStreamingEntries(missionId, tracker)
                    clearMissionGates(missionId)
                    runningJobs.remove(missionId, kotlin.coroutines.coroutineContext[Job])
                    refreshRunningMissionCount()
                    if (runningJobs.isEmpty()) {
                        browserBridge.releaseAgentControl()
                    }
                    if (!wasCancelled) {
                        val nextQueued = dequeueNextQueuedPrompt(missionId)
                        if (nextQueued != null) {
                            startTurn(
                                missionId = missionId,
                                promptText = nextQueued.text,
                                attachments = nextQueued.attachments,
                                extraParts = nextQueued.extraParts,
                                config = nextQueued.config,
                            )
                        }
                    }
                }
            }
        runningJobs[missionId] = job
        refreshRunningMissionCount()
    }

    private fun dequeueNextQueuedPrompt(missionId: String): QueuedPromptItem? {
        var popped: QueuedPromptItem? = null
        _queuedPrompts.update { cur ->
            val list = cur[missionId].orEmpty()
            if (list.isEmpty()) {
                popped = null
                cur
            } else {
                popped = list.first()
                val remaining = list.drop(1)
                if (remaining.isEmpty()) cur - missionId else cur + (missionId to remaining)
            }
        }
        return popped
    }

    fun cancelQueuedPrompt(missionId: String, queueItemId: String) {
        _queuedPrompts.update { cur ->
            val remaining = cur[missionId].orEmpty().filterNot { it.id == queueItemId }
            if (remaining.isEmpty()) cur - missionId else cur + (missionId to remaining)
        }
    }

    fun steerQueuedPromptNow(missionId: String, queueItemId: String) {
        var target: QueuedPromptItem? = null
        _queuedPrompts.update { cur ->
            val list = cur[missionId].orEmpty()
            target = list.firstOrNull { it.id == queueItemId }
            val remaining = list.filterNot { it.id == queueItemId }
            if (remaining.isEmpty()) cur - missionId else cur + (missionId to remaining)
        }
        val found = target ?: return
        scope.launch { steerMission(missionId, found.text) }
    }

    suspend fun steerMission(missionId: String, text: String) {
        val runtime = runtimeManager[missionId] ?: return
        runtime.session.steer(text, InjectionSource.USER_STEERING)
        timelineReducer.appendTimeline(
            missionId,
            TimelineEntry.SteeringEntry(id = UUID.randomUUID().toString(), text = text),
        )
    }

    suspend fun compressMissionContext(missionId: String): Boolean {
        val runtime = runtimeManager[missionId] ?: return false
        return compressMissionInternal(missionId, runtime)
    }

    fun setMissionApprovalMode(missionId: String, mode: ApprovalMode) {
        runtimeManager[missionId]?.session?.setApprovalMode(mode)
        persistence.updateAndFlushImmediately(missionId) {
            it.copy(approvalMode = mode, updatedAt = System.currentTimeMillis())
        }
    }

    fun stopMission(missionId: String) {
        runningJobs.remove(missionId)?.cancel()
        _queuedPrompts.update { cur -> cur - missionId }
        runtimeManager[missionId]?.backgroundSubagents?.cancelAll()
        runtimeManager[missionId]?.messageBus?.cancelAllPending("Mission stopped by user")
        clearMissionGates(missionId)
        refreshRunningMissionCount()
        if (runningJobs.isEmpty()) {
            browserBridge.releaseAgentControl()
        }
        persistence.updateAndFlushImmediately(missionId) {
            it.copy(isRunning = false, statusLabel = "Stopped", updatedAt = System.currentTimeMillis())
        }
    }

    fun submitDecision(gateId: String, decision: ApprovalDecision) {
        val missionId = gateToMission.remove(gateId)
        val removedGate = _needsYouGates.value.firstOrNull { it.gateId == gateId }
        _needsYouGates.update { list -> list.filterNot { it.gateId == gateId } }

        if (missionId != null && decision is ApprovalDecision.Answer) {
            persistence.updateAndFlushImmediately(missionId) { mission ->
                mission.copy(
                    timeline =
                        mission.timeline.map { entry ->
                            if (entry is TimelineEntry.QuestionGateEntry && entry.gateId == gateId) {
                                entry.copy(answerText = decision.text)
                            } else entry
                        }
                )
            }
        } else if (missionId != null && removedGate is NeedsYouGate.UserQuestion && decision is ApprovalDecision.Deny) {
            persistence.updateAndFlushImmediately(missionId) { mission ->
                mission.copy(
                    timeline =
                        mission.timeline.map { entry ->
                            if (entry is TimelineEntry.QuestionGateEntry && entry.gateId == gateId) {
                                entry.copy(answerText = "Dismissed")
                            } else entry
                        }
                )
            }
        }

        val mapped =
            when (decision) {
                ApprovalDecision.ApproveOnce -> ConfirmationDecision(ConfirmationOutcome.PROCEED_ONCE)
                ApprovalDecision.ApproveForMission -> ConfirmationDecision(ConfirmationOutcome.PROCEED_ALWAYS_SESSION)
                ApprovalDecision.ApproveAndSaveRule -> ConfirmationDecision(ConfirmationOutcome.PROCEED_ALWAYS_AND_SAVE)
                ApprovalDecision.ApproveMcpServer -> ConfirmationDecision(ConfirmationOutcome.PROCEED_ALWAYS_MCP_SERVER)
                is ApprovalDecision.ApprovePlan ->
                    ConfirmationDecision(ConfirmationOutcome.PROCEED_ONCE, targetApprovalMode = decision.targetMode)
                is ApprovalDecision.ModifyAndApprove ->
                    ConfirmationDecision(
                        ConfirmationOutcome.MODIFY_WITH_PAYLOAD,
                        modifiedPayload = decision.modifiedPayload,
                    )
                is ApprovalDecision.Answer ->
                    ConfirmationDecision(ConfirmationOutcome.PROCEED_ONCE, modifiedPayload = decision.text)
                is ApprovalDecision.Deny -> ConfirmationDecision(ConfirmationOutcome.CANCEL, reason = decision.reason)
            }

        if (missionId != null) {
            runtimeManager[missionId]?.session?.submitConfirmation(gateId, mapped)
        }
    }

    data class ExecutionRulesSaveResult(
        val ok: Boolean,
        val ruleCount: Int,
        val filePath: String,
        val error: String? = null,
    )

    data class ExecutionRuleTestResult(
        val decision: String,
        val reason: String,
        val riskTier: String,
        val matchedRules: List<String>,
        val semanticSummary: String,
        val allowPrefixPreview: String?,
        val warningFlags: List<String>,
    )

    fun listSavedPolicies(): List<PolicyRule> =
        PolicyEngine(persistentRulesFile = File(stateRoot, "policies.json")).listRules()

    fun removeSavedPolicy(ruleId: String): Boolean {
        val removed = PolicyEngine(persistentRulesFile = File(stateRoot, "policies.json")).removeRule(ruleId)
        runtimeManager.values().forEach { it.policyEngine.removeRule(ruleId) }
        return removed
    }

    fun readExecutionRules(workspaceRoot: File = workspaceRootProvider()): String {
        val file = File(workspaceRoot, ".agent/rules/default.rules")
        if (file.isFile) return runCatching { file.readText() }.getOrDefault("")
        return """
        # Native Execution Policy Rules (`.agent/rules/default.rules`)
        # Uses Starlark `prefix_rule` syntax evaluated via Rust tree-sitter-bash AST.
        # Builtin example:
        # prefix_rule(
        #     pattern = ["git", ["status", "diff", "log"]],
        #     decision = "allow",
        #     justification = "Read-only git commands do not mutate repository state.",
        #     match = ["git status", "git diff --stat"],
        #     not_match = ["git push origin main"],
        # )
        """
            .trimIndent() + "\n"
    }

    fun saveExecutionRules(
        rawContent: String,
        workspaceRoot: File = workspaceRootProvider(),
    ): ExecutionRulesSaveResult {
        val file = File(workspaceRoot, ".agent/rules/default.rules")
        val validation = NativeWorkspaceBridge.validateRulesContent(file.name, rawContent)
        if (validation != null && !validation.ok) {
            return ExecutionRulesSaveResult(
                ok = false,
                ruleCount = 0,
                filePath = file.absolutePath,
                error = validation.error ?: "Invalid execution rules syntax",
            )
        }
        file.parentFile?.mkdirs()
        file.writeText(rawContent.trimEnd() + "\n")
        return ExecutionRulesSaveResult(
            ok = true,
            ruleCount = validation?.ruleCount ?: rawContent.lines().count { it.contains("prefix_rule(") },
            filePath = file.absolutePath,
            error = null,
        )
    }

    fun testExecutionCommandPolicy(
        command: String,
        rulesDraftOverride: String? = null,
        workspaceRoot: File = workspaceRootProvider(),
    ): ExecutionRuleTestResult {
        val tempEngine =
            PolicyEngine(
                initialMode = ApprovalMode.DEFAULT,
                persistentRulesFile = File(stateRoot, "policies.json"),
                starlarkRulesProvider = {
                    val discovered = WorkspaceDiscovery.discoverExecutionPolicyRuleFiles(workspaceRoot, globalMemoryDir)
                    if (rulesDraftOverride == null) {
                        discovered
                    } else {
                        val targetId =
                            runCatching { File(workspaceRoot, ".agent/rules/default.rules").canonicalPath }
                                .getOrDefault("default.rules")
                        discovered.filterNot { it.identifier == targetId } +
                            NativeWorkspaceBridge.StarlarkRuleFileInput("default.rules (draft)", rulesDraftOverride)
                    }
                },
            )
        val analysis = dev.algospider.agent.kernel.policy.ShellCommandAnalyzer.analyze(command)
        val eval =
            tempEngine.evaluate(
                PolicyEvaluationRequest(
                    toolName = "run_shell_command",
                    kind = ToolKind.EXECUTE,
                    command = command,
                    argsSummary = command,
                )
            )
        val starlarkFiles =
            if (rulesDraftOverride != null) {
                listOf(NativeWorkspaceBridge.StarlarkRuleFileInput("default.rules", rulesDraftOverride))
            } else {
                WorkspaceDiscovery.discoverExecutionPolicyRuleFiles(workspaceRoot, globalMemoryDir)
            }
        val starlarkEval = NativeWorkspaceBridge.evaluateStarlarkRules(starlarkFiles, command)
        val flags = buildList {
            if (analysis.hasCommandSubstitution) add("Substitution")
            if (analysis.hasRedirection) add("Redirection")
            if (analysis.isOpaque) add("Opaque")
            if (analysis.hasDangerousFlags) add("Dangerous")
        }
        return ExecutionRuleTestResult(
            decision =
                when (eval.decision) {
                    PolicyDecision.ALLOW -> "ALLOW"
                    PolicyDecision.DENY -> "DENY"
                    PolicyDecision.ASK_USER -> "ASK_USER"
                },
            reason = eval.reason,
            riskTier = analysis.riskTier.name,
            matchedRules =
                starlarkEval?.matchedRules?.map { "${it.decision}: ${it.prefix.joinToString(" ")}" }.orEmpty(),
            semanticSummary = analysis.semanticDisplayTitle(command),
            allowPrefixPreview =
                dev.algospider.agent.kernel.policy.ShellCommandAnalyzer.safePrefixForAllowlist(command),
            warningFlags = flags,
        )
    }

    fun inspectSkills(): List<SkillDefinition> = SkillManager(workspaceRootProvider, globalMemoryDir).discoverSkills()

    fun inspectSubagents(approvalMode: ApprovalMode = ApprovalMode.DEFAULT): List<LocalAgentDefinition> =
        AgentRegistry(workspaceRootProvider, globalMemoryDir).refresh(approvalMode)

    fun inspectSlashActions(workspaceRoot: File = workspaceRootProvider()): List<SlashAction> =
        DynamicContextAssembler.buildAllSlashActions(workspaceRoot, globalMemoryDir, mcpBridge.getDiscoveredPrompts())

    fun inspectHooks(workspaceRoot: File = workspaceRootProvider()): List<WorkspaceDiscovery.DiscoveredHookEntry> =
        WorkspaceDiscovery.discoverHooks(workspaceRoot, globalMemoryDir)

    fun inspectMemoryEntries(workspaceRoot: File = workspaceRootProvider()): List<WorkspaceDiscovery.MemoryFileEntry> =
        WorkspaceDiscovery.discoverProjectMemory(workspaceRoot, globalMemoryDir)

    fun inspectExperienceCards(workspaceRoot: File = workspaceRootProvider()): List<ExperienceCard> =
        MemoryContextManager({ workspaceRoot }, globalMemoryDir).listExperienceCards()

    fun saveExperienceCard(card: ExperienceCard, workspaceRoot: File = workspaceRootProvider()): ExperienceCard =
        MemoryContextManager({ workspaceRoot }, globalMemoryDir).saveExperienceCard(card)

    fun readWorkspaceHooksJson(workspaceRoot: File = workspaceRootProvider()): String {
        val file = File(workspaceRoot, ".agent/hooks.json")
        if (file.isFile) return runCatching { file.readText() }.getOrDefault("")
        return """
        {
          "hooks": {
            "BeforeTool": [
              {
                "matcher": "run_shell_command",
                "type": "regex",
                "pattern": "rm -rf /",
                "description": "Block catastrophic root filesystem deletion"
              }
            ]
          }
        }
        """
            .trimIndent()
    }

    fun saveWorkspaceHooksJson(
        workspaceRoot: File = workspaceRootProvider(),
        jsonText: String,
    ): List<WorkspaceDiscovery.DiscoveredHookEntry> {
        val file = File(workspaceRoot, ".agent/hooks.json")
        file.parentFile?.mkdirs()
        file.writeText(jsonText.trim() + "\n")
        runtimeManager.values().forEach { rt ->
            WorkspaceHookLoader.populateHooks(
                rt.hookSystem,
                rt.lockedWorkspaceRoot ?: workspaceRoot,
                globalMemoryDir,
                shellBridge,
            )
        }
        return WorkspaceDiscovery.discoverHooks(workspaceRoot, globalMemoryDir)
    }

    fun notifyBackgroundProcessEvent(notice: String, preferredMissionId: String? = null) {
        val clean = notice.trim()
        if (clean.isEmpty()) return
        val activeIds = runningJobs.entries.filter { it.value.isActive }.map { it.key }.toSet()
        val targetId = runtimeManager.activeOrLatestMissionId(preferredMissionId, activeIds) ?: return
        val runtime = runtimeManager[targetId] ?: return
        runtime.injectionService.addInjection(clean, InjectionSource.BACKGROUND_COMPLETION)
        eventBus.publish(AgentDomainEvent.BackgroundNotice(clean, targetId))
        if (missionRepo.getMission(targetId) != null) {
            timelineReducer.appendTimeline(
                targetId,
                TimelineEntry.SteeringEntry(id = UUID.randomUUID().toString(), text = "[Background] $clean"),
            )
        }
    }

    fun listCheckpoints(missionId: String): List<CheckpointService.CheckpointEntry> {
        val rt = runtimeManager[missionId]
        if (rt != null) return rt.checkpointService.listCheckpoints()
        val root = workspaceRootProvider()
        return CheckpointService({ root }, File(stateRoot, "checkpoints/$missionId")).listCheckpoints()
    }

    suspend fun restoreCheckpoint(missionId: String, checkpointId: String): CheckpointService.RestoreResult =
        withContext(Dispatchers.IO) {
            val cpService =
                runtimeManager[missionId]?.checkpointService
                    ?: CheckpointService({ workspaceRootProvider() }, File(stateRoot, "checkpoints/$missionId"))
            cpService.restoreCheckpoint(checkpointId)
        }

    suspend fun rewindMission(missionId: String, promptEntryId: String, mode: RewindMode): RewindResult =
        withContext(Dispatchers.IO) {
            if (mode != RewindMode.RESTORE_FILES_ONLY) {
                val activeJob = runningJobs.remove(missionId)
                runtimeManager[missionId]?.messageBus?.cancelAllPending("Mission rewound by user")
                clearMissionGates(missionId)
                if (activeJob != null && activeJob.isActive) {
                    runCatching { activeJob.cancelAndJoin() }
                }
                refreshRunningMissionCount()
            }

            val mission =
                missionRepo.getMission(missionId)
                    ?: return@withContext RewindResult(missionId, mode, summary = "Mission not found.")
            val promptIdx = mission.timeline.indexOfFirst { it.id == promptEntryId && it is TimelineEntry.PromptEntry }
            val promptEntry =
                mission.timeline.getOrNull(promptIdx) as? TimelineEntry.PromptEntry
                    ?: return@withContext RewindResult(missionId, mode, summary = "Target prompt entry not found.")

            val cpService =
                runtimeManager[missionId]?.checkpointService
                    ?: CheckpointService({ workspaceRootProvider() }, File(stateRoot, "checkpoints/$missionId"))

            var restoredFiles = emptyList<String>()
            var deletedFiles = emptyList<String>()
            if (mode == RewindMode.RESTORE_FILES_ONLY || mode == RewindMode.REWIND_FILES_AND_CONVERSATION) {
                val targetCpId =
                    promptEntry.checkpointId
                        ?: cpService.listCheckpoints().firstOrNull { it.timestampMs <= promptEntry.timestamp }?.id
                if (targetCpId != null) {
                    val res = cpService.restoreCheckpoint(targetCpId)
                    restoredFiles = res.restoredFiles
                    deletedFiles = res.deletedNewFiles
                }
            }

            var prefill = ""
            if (mode == RewindMode.REWIND_CONVERSATION_ONLY || mode == RewindMode.REWIND_FILES_AND_CONVERSATION) {
                val keepTurns =
                    if (promptEntry.turnIndex > 0) promptEntry.turnIndex
                    else mission.timeline.take(promptIdx).count { it is TimelineEntry.PromptEntry }
                val rec =
                    runtimeManager[missionId]?.recordingService
                        ?: ChatRecordingService(File(stateRoot, "sessions/$missionId.jsonl"))
                val (recovered, _) = rec.loadRecoveredSession()
                val sliced = ChatRecordingService.sliceUserTurns(recovered, keepTurns)
                rec.recordRewind(keepTurns)
                runtimeManager[missionId]?.chat?.replaceHistory(sliced, recordCompaction = false)
                persistence.updateAndFlushImmediately(missionId) { m ->
                    m.copy(
                        timeline = m.timeline.take(promptIdx),
                        isRunning = false,
                        statusLabel = "Rewound to turn #${keepTurns + 1}",
                        updatedAt = System.currentTimeMillis(),
                    )
                }
                prefill = promptEntry.text
            } else {
                timelineReducer.appendTimeline(
                    missionId,
                    TimelineEntry.SteeringEntry(
                        id = UUID.randomUUID().toString(),
                        text =
                            "Restored workspace files to turn #${promptEntry.turnIndex + 1} (${restoredFiles.size} restored, ${deletedFiles.size} removed).",
                    ),
                )
            }

            val summary = buildString {
                append(
                    when (mode) {
                        RewindMode.RESTORE_FILES_ONLY -> "Restored workspace files"
                        RewindMode.REWIND_CONVERSATION_ONLY -> "Rewound conversation"
                        RewindMode.REWIND_FILES_AND_CONVERSATION -> "Rewound files & conversation"
                    }
                )
                if (restoredFiles.isNotEmpty() || deletedFiles.isNotEmpty()) {
                    append(" (${restoredFiles.size} restored, ${deletedFiles.size} deleted)")
                }
                append(".")
            }
            RewindResult(
                missionId = missionId,
                mode = mode,
                restoredFiles = restoredFiles,
                deletedFiles = deletedFiles,
                prefillPrompt = prefill,
                summary = summary,
            )
        }

    suspend fun forkMission(missionId: String, promptEntryId: String): MissionRecord? =
        withContext(Dispatchers.IO) {
            val orig = missionRepo.getMission(missionId) ?: return@withContext null
            val promptIdx = orig.timeline.indexOfFirst { it.id == promptEntryId && it is TimelineEntry.PromptEntry }
            val promptEntry =
                orig.timeline.getOrNull(promptIdx) as? TimelineEntry.PromptEntry ?: return@withContext null
            val nextPromptRel = orig.timeline.drop(promptIdx + 1).indexOfFirst { it is TimelineEntry.PromptEntry }
            val endExclusive = if (nextPromptRel >= 0) promptIdx + 1 + nextPromptRel else orig.timeline.size
            val branchTimeline = orig.timeline.take(endExclusive)
            val keepUserTurns =
                (orig.timeline.take(promptIdx).count { it is TimelineEntry.PromptEntry } + 1).coerceAtLeast(1)

            val created = missionRepo.createMission(orig.workspaceId, "${orig.title.take(30)} (Fork)", orig.mode)
            val forked =
                created.copy(
                    approvalMode = orig.approvalMode,
                    timeline = branchTimeline,
                    artifacts = orig.artifacts,
                    tasks = orig.tasks,
                    activeTopicTitle = orig.activeTopicTitle,
                    activeTopicIntent = orig.activeTopicIntent,
                    approvedPlanPath = orig.approvedPlanPath,
                    modelDisplayName = orig.modelDisplayName,
                    totalTokens = orig.totalTokens,
                    promptTokens = orig.promptTokens,
                    completionTokens = orig.completionTokens,
                    cachedTokens = orig.cachedTokens,
                    cacheWriteTokens = orig.cacheWriteTokens,
                    reasoningTokens = orig.reasoningTokens,
                    costUsd = orig.costUsd,
                    estimatedContextTokens = orig.estimatedContextTokens,
                    contextWindowLimit = orig.contextWindowLimit,
                    parentMissionId = orig.id,
                    statusLabel = "Forked at turn #$keepUserTurns",
                    updatedAt = System.currentTimeMillis(),
                )
            missionRepo.upsert(forked, persist = true)

            val sourceRecording =
                runtimeManager[missionId]?.recordingService
                    ?: ChatRecordingService(File(stateRoot, "sessions/$missionId.jsonl"))
            sourceRecording.copyPrefixTo(keepUserTurns, File(stateRoot, "sessions/${forked.id}.jsonl"))

            val cutTimestamp = if (nextPromptRel >= 0) orig.timeline[endExclusive].timestamp else Long.MAX_VALUE
            val root = runtimeManager[missionId]?.lockedWorkspaceRoot ?: workspaceRootProvider()
            CheckpointService({ root }, File(stateRoot, "checkpoints/$missionId"))
                .cloneTo(File(stateRoot, "checkpoints/${forked.id}"), cutTimestamp)

            forked
        }

    suspend fun inspectWorktreeDiff(missionId: String, worktreeId: String): GitSummary? =
        withContext(Dispatchers.IO) {
            val mission = missionRepo.getMission(missionId) ?: return@withContext null
            val wt = mission.activeWorktrees.firstOrNull { it.id == worktreeId } ?: return@withContext null
            val mainRoot = (runtimeManager[missionId]?.lockedWorkspaceRoot ?: workspaceRootProvider()).canonicalPath
            gitEngine.inspectIsolatedDiff(mainRoot, File(wt.worktreePath))
        }

    suspend fun mergeWorktree(missionId: String, worktreeId: String): MergePreviewResult =
        withContext(Dispatchers.IO) {
            val mission =
                missionRepo.getMission(missionId)
                    ?: return@withContext MergePreviewResult(
                        clean = false,
                        merged = false,
                        summary = "Mission not found",
                    )
            val wt =
                mission.activeWorktrees.firstOrNull { it.id == worktreeId }
                    ?: return@withContext MergePreviewResult(
                        clean = false,
                        merged = false,
                        summary = "Worktree not found",
                    )
            val mainRoot = (runtimeManager[missionId]?.lockedWorkspaceRoot ?: workspaceRootProvider()).canonicalPath
            val res = gitEngine.mergeIsolatedWorktree(mainRoot, File(wt.worktreePath), wt.branchName)
            if (res.merged) {
                runCatching { gitEngine.removeWorktree(mainRoot, File(wt.worktreePath), force = true) }
                persistence.updateAndFlushImmediately(missionId) { m ->
                    m.copy(
                        activeWorktrees =
                            m.activeWorktrees.map { if (it.id == worktreeId) it.copy(merged = true) else it },
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
            res
        }

    suspend fun discardWorktree(missionId: String, worktreeId: String): String =
        withContext(Dispatchers.IO) {
            val mission = missionRepo.getMission(missionId) ?: return@withContext "Mission not found"
            val wt =
                mission.activeWorktrees.firstOrNull { it.id == worktreeId } ?: return@withContext "Worktree not found"
            val mainRoot = (runtimeManager[missionId]?.lockedWorkspaceRoot ?: workspaceRootProvider()).canonicalPath
            val msg = gitEngine.removeWorktree(mainRoot, File(wt.worktreePath), force = true)
            persistence.updateAndFlushImmediately(missionId) { m ->
                m.copy(
                    activeWorktrees = m.activeWorktrees.filterNot { it.id == worktreeId },
                    updatedAt = System.currentTimeMillis(),
                )
            }
            msg
        }

    fun shutdown() {
        runningJobs.values.forEach { it.cancel() }
        runningJobs.clear()
        persistence.shutdown()
        runtimeManager.shutdown()
        scope.cancel()
    }

    private suspend fun compressMissionInternal(missionId: String, runtime: MissionRuntime): Boolean {
        persistence.updateAndFlushImmediately(missionId) { it.copy(statusLabel = "Compressing history...") }
        val res = runtime.session.compressNow(force = true)
        if (res.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
            timelineReducer.appendTimeline(
                missionId,
                TimelineEntry.ContextCompressedEntry(
                    id = UUID.randomUUID().toString(),
                    beforeTokens = res.originalTokenCount,
                    afterTokens = res.newTokenCount,
                    archivedTurns = runtime.contextArchive.readAll().size,
                ),
            )
            persistence.updateAndFlushImmediately(missionId) {
                it.copy(
                    statusLabel = "Compressed",
                    estimatedContextTokens = res.newTokenCount,
                    isRunning = runningJobs[missionId]?.isActive == true,
                )
            }
            return true
        }
        persistence.updateAndFlushImmediately(missionId) {
            it.copy(statusLabel = "Idle", isRunning = runningJobs[missionId]?.isActive == true)
        }
        return false
    }

    private fun buildToolExecutionContext(
        missionId: String,
        runtime: MissionRuntime,
        activeBoardEntryId: AtomicReference<String?>,
    ): ToolExecutionContext {
        val subagentRunIds = ConcurrentHashMap<String, String>()
        return ToolExecutionContext(
            missionId = missionId,
            workspaceRootProvider = { runtime.lockedWorkspaceRoot ?: workspaceRootProvider() },
            plansDir = File(stateRoot, "plans/$missionId"),
            globalConfigDir = globalMemoryDir,
            shellBridge = shellBridge,
            browserBridge = browserBridge,
            gitEngine = gitEngine,
            mcpBridge = mcpBridge,
            memoryManager = runtime.memoryManager,
            contextArchive = runtime.contextArchive,
            topicState = runtime.topicState,
            trackerService = runtime.trackerService,
            skillManager = runtime.skillManager,
            policyEngine = runtime.policyEngine,
            messageBus = runtime.messageBus,
            injectionService = runtime.injectionService,
            hookSystem = runtime.hookSystem,
            eventBus = eventBus,
            fileObservationTracker = runtime.fileObservationTracker,
            spillService = runtime.spillService,
            repoMapService = runtime.repoMapService,
            checkpointService = runtime.checkpointService,
            backgroundSubagentService = runtime.backgroundSubagents,
            onWorktreeCreated = { wt ->
                persistence.updateAndFlushImmediately(missionId) { mission ->
                    val nextWorktrees = mission.activeWorktrees.filterNot { it.id == wt.id } + wt
                    mission.copy(activeWorktrees = nextWorktrees, updatedAt = System.currentTimeMillis())
                }
            },
            onFocusChanged = { focus ->
                persistence.updateInMemoryThenThrottledPersist(missionId) { mission ->
                    mission.copy(statusLabel = focus, updatedAt = System.currentTimeMillis())
                }
            },
            onTodosChanged = { todos ->
                persistence.updateAndFlushImmediately(missionId) { mission ->
                    val existingId = activeBoardEntryId.get()
                    val existingIdx =
                        if (existingId != null) {
                            mission.timeline.indexOfLast { it is TimelineEntry.TaskBoardEntry && it.id == existingId }
                        } else -1
                    val updatedTimeline =
                        when {
                            todos.isEmpty() -> mission.timeline
                            existingIdx >= 0 ->
                                mission.timeline.toMutableList().apply {
                                    val old = this[existingIdx] as TimelineEntry.TaskBoardEntry
                                    this[existingIdx] = old.copy(tasks = todos)
                                }
                            else -> {
                                val newId = UUID.randomUUID().toString()
                                activeBoardEntryId.compareAndSet(null, newId)
                                mission.timeline +
                                    TimelineEntry.TaskBoardEntry(
                                        id = newId,
                                        title = "Execution Checklist",
                                        tasks = todos,
                                    )
                            }
                        }
                    mission.copy(tasks = todos, timeline = updatedTimeline, updatedAt = System.currentTimeMillis())
                }
            },
            onTopicChanged = { transition ->
                persistence.updateAndFlushImmediately(missionId) { mission ->
                    val topicEntry =
                        TimelineEntry.TopicEntry(
                            id = UUID.randomUUID().toString(),
                            title = transition.title,
                            strategicIntent = transition.strategicIntent,
                            summary = transition.summary,
                        )
                    mission.copy(
                        activeTopicTitle = transition.title,
                        activeTopicIntent = transition.strategicIntent,
                        timeline = mission.timeline + topicEntry,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            },
            onArtifactPublished = { artifact ->
                persistence.updateAndFlushImmediately(missionId) { mission ->
                    val entry =
                        TimelineEntry.ArtifactEntry(
                            id = UUID.randomUUID().toString(),
                            artifactId = artifact.id,
                            kind = artifact.kind,
                            title = artifact.title,
                            markdown = artifact.markdown,
                        )
                    val filteredArtifacts = mission.artifacts.filterNot { it.id == artifact.id } + artifact
                    mission.copy(
                        artifacts = filteredArtifacts,
                        timeline = mission.timeline + entry,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            },
            onPlanApproved = { planPath, nextMode ->
                runtime.client.updateApprovedPlanPath(planPath)
                persistence.updateAndFlushImmediately(missionId) { mission ->
                    mission.copy(
                        approvalMode = nextMode,
                        approvedPlanPath = planPath,
                        statusLabel = "Executing plan (${nextMode.name})",
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            },
            onSubagentEvent = { ev ->
                val runKey = ev.instanceId.ifBlank { ev.agentName }
                val runId = subagentRunIds.getOrPut(runKey) { UUID.randomUUID().toString() }
                val subStatus = if (ev.isTerminal) ToolStepStatus.COMPLETED else ToolStepStatus.RUNNING
                persistence.updateInMemoryThenThrottledPersist(missionId) { mission ->
                    val existingIdx =
                        mission.timeline.indexOfLast { it is TimelineEntry.SubagentEntry && it.runId == runId }
                    val updatedTimeline =
                        if (existingIdx >= 0) {
                            mission.timeline.toMutableList().apply {
                                val old = this[existingIdx] as TimelineEntry.SubagentEntry
                                this[existingIdx] =
                                    old.copy(
                                        status = subStatus,
                                        outputSummary = "${ev.statusText}: ${ev.detailText}".trim(':').trim(),
                                    )
                            }
                        } else {
                            mission.timeline +
                                TimelineEntry.SubagentEntry(
                                    id = UUID.randomUUID().toString(),
                                    runId = runId,
                                    role = ev.agentName,
                                    task = ev.detailText.ifBlank { ev.statusText },
                                    status = subStatus,
                                    outputSummary = ev.statusText,
                                )
                        }
                    mission.copy(timeline = updatedTimeline, updatedAt = System.currentTimeMillis())
                }
                if (ev.isTerminal) subagentRunIds.remove(runKey)
            },
        )
    }

    private fun computeExcludedTools(
        config: AgentRunConfig,
        missionId: String,
        promptText: String,
        attachments: List<ContextAttachment>,
        workspaceRoot: File,
    ): Set<String> = buildSet {
        val enabledGroups = config.enabledGroups
        val isGitRepo = File(workspaceRoot, ".git").exists()
        val hasRunningServers = shellBridge.backgroundServers.isNotEmpty()
        val hasBackgroundSubagents = runtimeManager[missionId]?.backgroundSubagents?.list()?.isNotEmpty() == true
        val hasMcpResources = mcpBridge.getDiscoveredResources().isNotEmpty()
        val hasWebContext =
            !config.developerSnapshot?.previewServerUrl.isNullOrBlank() ||
                attachments.any { it.kind == ContextAttachmentKind.BROWSER } ||
                BROWSER_INTENT_REGEX.containsMatchIn(promptText)

        if (ToolCapabilityGroup.FILES !in enabledGroups) {
            addAll(
                listOf(
                    "read_file",
                    "read_many_files",
                    "write_file",
                    "replace",
                    "delete_file",
                    "list_directory",
                    "glob",
                    "grep_search",
                    "search_symbols",
                    "repo_map",
                    "file_outline",
                    "find_references",
                    "semantic_code_search",
                    "checkpoint_save",
                    "checkpoint_list",
                    "checkpoint_restore",
                )
            )
        } else {
            // Keep tool schemas lean and sharp: omit overlapping/ceremony tools unless needed.
            addAll(
                listOf(
                    "search_symbols",
                    "read_many_files",
                    "repo_map",
                    "update_focus",
                    "update_topic",
                    "checkpoint_save",
                    "checkpoint_list",
                    "checkpoint_restore",
                )
            )
        }
        if (ToolCapabilityGroup.SHELL !in enabledGroups) {
            addAll(listOf("run_shell_command", "run_diagnostics", "start_server", "stop_server", "read_terminal"))
        } else if (!hasRunningServers) {
            addAll(listOf("stop_server", "read_terminal"))
            if (!hasWebContext) add("start_server")
        }
        if (ToolCapabilityGroup.BROWSER !in enabledGroups) {
            addAll(
                listOf(
                    "browser_open",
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
            )
        } else if (!hasWebContext) {
            // Keep browser_open ready while omitting 9 interactive DOM tools until a web flow is opened.
            addAll(
                listOf(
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
            )
        }
        if (ToolCapabilityGroup.GIT !in enabledGroups) {
            addAll(listOf("git_status", "git_diff", "git_log", "git_commit", "git_branch_checkout"))
        } else if (!isGitRepo) {
            addAll(listOf("git_diff", "git_log", "git_commit", "git_branch_checkout"))
        }
        if (ToolCapabilityGroup.WEB !in enabledGroups) {
            addAll(listOf("web_fetch", "google_web_search", "web_research"))
        }
        if (ToolCapabilityGroup.SUBAGENTS !in enabledGroups) {
            addAll(
                listOf("delegate_to_agent", "dispatch_parallel_agents", "check_subagent_task", "cancel_subagent_task")
            )
        } else if (!hasBackgroundSubagents) {
            addAll(listOf("check_subagent_task", "cancel_subagent_task"))
        }
        if (!hasMcpResources) {
            addAll(listOf("list_mcp_resources", "read_mcp_resource"))
        }
        addAll(listOf("tracker_create_task", "tracker_update_task", "tracker_list_tasks"))
        if (config.mode == AgentMode.FAST) {
            addAll(listOf("semantic_code_search", "read_earlier", "file_outline"))
        }
    }

    private companion object {
        val BROWSER_INTENT_REGEX =
            Regex(
                """\b(?:browser|localhost|127\.0\.0\.1|http://|https://|preview|webpage|website|html|dom|css|frontend|render|console\s+log)\b""",
                RegexOption.IGNORE_CASE,
            )
    }

    private fun buildDeveloperContextBlock(
        root: File,
        previousRootPath: String?,
        snapshot: DeveloperContextSnapshot?,
        preflightSummary: String,
    ): String {
        val wsPath = snapshot?.workspaceRootPath?.takeIf { it.isNotBlank() } ?: root.absolutePath
        val wsName = snapshot?.workspaceName?.takeIf { it.isNotBlank() } ?: root.name
        val storageLabel =
            snapshot?.storageTierSummary?.takeIf { it.isNotBlank() }
                ?: LocalStoragePaths.describeStorageTier(wsPath, missionRepo.rootDir.absolutePath)
        val mcpInstructions = mcpBridge.getServerInstructions()
        return buildString {
                appendLine("<developer_context>")
                if (!previousRootPath.isNullOrBlank()) {
                    appendLine(
                        "workspace_switched: CHANGED from `$previousRootPath` -> `$wsPath` (use ONLY `$wsPath` going forward; do NOT reference old paths)"
                    )
                }
                appendLine("workspace: $wsName")
                appendLine("working_directory: $wsPath")
                appendLine("storage_tier: $storageLabel")
                if (preflightSummary.isNotBlank()) appendLine("toolchain: $preflightSummary")
                if (snapshot != null) {
                    if (snapshot.gitBranch.isNotBlank()) {
                        appendLine("git: branch=${snapshot.gitBranch}, uncommitted_changes=${snapshot.gitDirtyCount}")
                    }
                    if (snapshot.openEditorPath.isNotBlank()) {
                        val dirtyTag = if (snapshot.openEditorDirty) " (unsaved edits in editor)" else ""
                        appendLine("open_editor_file: ${snapshot.openEditorPath}$dirtyTag")
                    }
                    if (snapshot.previewServerUrl.isNotBlank())
                        appendLine("preview_server: ${snapshot.previewServerUrl}")
                    if (snapshot.recentTerminalHint.isNotBlank()) {
                        appendLine("recent_terminal_line: ${snapshot.recentTerminalHint}")
                    }
                }
                val bg = shellBridge.backgroundServers
                if (bg.isNotEmpty()) {
                    appendLine("running_servers: ${bg.joinToString("; ") { "${it.name} (${it.command})" }}")
                }
                if (mcpInstructions.isNotEmpty()) {
                    appendLine("mcp_server_instructions:")
                    mcpInstructions.forEach { (srv, instr) ->
                        appendLine("  [$srv]: ${instr.take(400).replace('\n', ' ')}")
                    }
                }
                append("</developer_context>")
            }
            .trim()
    }

    private fun clearMissionGates(missionId: String) {
        val gateIds = gateToMission.filterValues { it == missionId }.keys.toList()
        gateIds.forEach { gateToMission.remove(it) }
        _needsYouGates.update { list -> list.filterNot { it.missionId == missionId } }
    }
}
