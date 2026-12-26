package dev.algospider.agent.kernel

import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.kernel.agent.AgentSession
import dev.algospider.agent.kernel.agent.AgentSessionEvent
import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.agents.LocalAgentExecutor
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationOutcome
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.RepoMapService
import dev.algospider.agent.kernel.context.ToolOutputMaskingService
import dev.algospider.agent.kernel.context.ToolOutputSpillService
import dev.algospider.agent.kernel.core.GeminiChat
import dev.algospider.agent.kernel.core.GeminiClient
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.kernel.policy.TurnOrigin
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.InjectionSource
import dev.algospider.agent.kernel.services.LoopDetectionService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.services.NextSpeakerChecker
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.skills.SkillDefinition
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.CoreToolRegistrar
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.GitEngine
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AgentRunConfig(
    val providerSetting: ProviderSetting,
    val model: Model,
    val mode: AgentMode,
    val autonomyPolicy: AutonomyPolicy,
    val enabledGroups: Set<ToolCapabilityGroup>,
    val thinkingMode: AgentThinkingMode,
    val maxSteps: Int = 40,
    val approvalModeOverride: ApprovalMode? = null,
    val workspaceRootPath: String? = null,
    val fallbackProviderSetting: ProviderSetting? = null,
    val fallbackModel: Model? = null,
    val enableNextSpeakerCheck: Boolean = true,
    val enableLoopDetection: Boolean = true,
    val enableVerificationGate: Boolean = true,
    val autoCompressThresholdRatio: Float = 0.55f,
    val customPolicyRules: List<PolicyRule> = emptyList(),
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
 * Unified Antigravity Mobile Agent Kernel powered by the full Gemini CLI TypeScript-to-Kotlin core (`AgentSession`,
 * `GeminiClient`, `GeminiChat`, `Scheduler`, `PolicyEngine`, `MessageBus`, `LoopDetectionService`,
 * `ChatCompressionService`, `ToolOutputMaskingService`, `NextSpeakerChecker`, `InjectionService`, `LocalAgentExecutor`)
 * plus Andee (`ContextArchive`, `HistoryTrim`, `TurnGuards`, prefix-cache envelope) and DSH (before/after deliverable
 * grounding) enhancements.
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

    private class MissionRuntime(
        val policyEngine: PolicyEngine,
        val messageBus: MessageBus,
        val injectionService: InjectionService,
        val memoryManager: MemoryContextManager,
        val contextArchive: ContextArchive,
        val recordingService: ChatRecordingService,
        val topicState: TopicState,
        val trackerService: TrackerService,
        val skillManager: SkillManager,
        val agentRegistry: AgentRegistry,
        val hookSystem: HookSystem,
        val fileObservationTracker: FileObservationTracker,
        val spillService: ToolOutputSpillService,
        val repoMapService: RepoMapService,
        val checkpointService: CheckpointService,
        @Volatile var lockedWorkspaceRoot: File?,
        var modelRouter: ModelRouterService,
        var chat: GeminiChat,
        var client: GeminiClient,
        var session: AgentSession,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val runtimes = ConcurrentHashMap<String, MissionRuntime>()
    private val gateToMission = ConcurrentHashMap<String, String>()

    private val _needsYouGates = MutableStateFlow<List<NeedsYouGate>>(emptyList())
    val needsYouGates: StateFlow<List<NeedsYouGate>> = _needsYouGates.asStateFlow()

    private val _queuedPrompts = MutableStateFlow<Map<String, List<QueuedPromptItem>>>(emptyMap())
    val queuedPrompts: StateFlow<Map<String, List<QueuedPromptItem>>> = _queuedPrompts.asStateFlow()

    private val _activeRunningMissionCount = MutableStateFlow(0)
    val activeRunningMissionCount: StateFlow<Int> = _activeRunningMissionCount.asStateFlow()

    val missions: StateFlow<List<MissionRecord>> = missionRepo.missions

    private fun refreshRunningMissionCount() {
        _activeRunningMissionCount.value = runningJobs.values.count { it.isActive }
    }

    private val stateRoot: File
        get() = File(missionRepo.rootDir, "kernel-state").apply { mkdirs() }

    private val globalMemoryDir: File
        get() = File(stateRoot, "global").apply { mkdirs() }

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

        // If this mission is already running, enqueue the prompt cleanly in visible order so it runs
        // automatically next (or can be injected mid-turn via steerQueuedPromptNow), without canceling current work.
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
                val runtime = ensureRuntime(missionId, config, current)
                val effectiveWorkspaceRoot = runtime.lockedWorkspaceRoot ?: workspaceRootProvider()
                val attachmentLabels = attachments.map { it.label }

                // Direct `/compress` slash action execution without a wasteful chat turn.
                if (trimmed == "/compress") {
                    compressMissionInternal(missionId, runtime)
                    return@launch
                }

                val expandedPrompt = DynamicContextAssembler.expandSlashPrompt(trimmed)
                val attachmentsContext =
                    DynamicContextAssembler.buildAttachmentsContextBlock(
                        workspaceRoot = effectiveWorkspaceRoot,
                        attachments = attachments,
                        gitEngine = gitEngine,
                        shellBridge = shellBridge,
                        browserState = browserBridge.state,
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
                    )
                val initialTitle = if (current.title == "New Mission") trimmed.take(42) else current.title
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

                val activeBoardEntryId = AtomicReference<String?>(null)
                val toolCtx = buildToolExecutionContext(missionId, runtime, activeBoardEntryId)
                val tracker = TimelineSegmentTracker(turnStartMs = System.currentTimeMillis())

                val collectorJob: Job? = null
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
                    val excluded = computeExcludedTools(config)
                    runtime.session.runPrompt(
                        prompt = expandedPrompt,
                        attachmentsSummary = attachmentsContext,
                        mediaParts = mediaParts,
                        activeTodosSummary = todosSummary,
                        reasoningLevel = reasoningLevel,
                        enableTopicNarration = config.mode != AgentMode.FAST,
                        excludedTools = excluded,
                        toolContext = toolCtx,
                        onEvent = { ev -> handleSessionEvent(missionId, ev, tracker) },
                    )
                } catch (_: CancellationException) {
                    wasCancelled = true
                    appendTimeline(missionId, TimelineEntry.ErrorEntry(UUID.randomUUID().toString(), "Stopped by user"))
                    updateMission(missionId) {
                        it.copy(isRunning = false, statusLabel = "Stopped", updatedAt = System.currentTimeMillis())
                    }
                } catch (t: Throwable) {
                    val errText = t.message ?: t::class.simpleName ?: "Unknown error"
                    appendTimeline(missionId, TimelineEntry.ErrorEntry(UUID.randomUUID().toString(), errText))
                    updateMission(missionId) {
                        it.copy(isRunning = false, statusLabel = "Error", updatedAt = System.currentTimeMillis())
                    }
                } finally {
                    collectorJob?.cancel()
                    finalizeStreamingEntries(missionId, tracker)
                    clearMissionGates(missionId)
                    runningJobs.remove(missionId, kotlin.coroutines.coroutineContext[Job])
                    refreshRunningMissionCount()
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
        val runtime = runtimes[missionId] ?: return
        runtime.session.steer(text, InjectionSource.USER_STEERING)
        appendTimeline(missionId, TimelineEntry.SteeringEntry(id = UUID.randomUUID().toString(), text = text))
    }

    suspend fun compressMissionContext(missionId: String): Boolean {
        val runtime = runtimes[missionId] ?: return false
        return compressMissionInternal(missionId, runtime)
    }

    fun setMissionApprovalMode(missionId: String, mode: ApprovalMode) {
        runtimes[missionId]?.session?.setApprovalMode(mode)
        updateMission(missionId) { it.copy(approvalMode = mode, updatedAt = System.currentTimeMillis()) }
    }

    fun stopMission(missionId: String) {
        runningJobs.remove(missionId)?.cancel()
        _queuedPrompts.update { cur -> cur - missionId }
        runtimes[missionId]?.messageBus?.cancelAllPending("Mission stopped by user")
        clearMissionGates(missionId)
        refreshRunningMissionCount()
        updateMission(missionId) {
            it.copy(isRunning = false, statusLabel = "Stopped", updatedAt = System.currentTimeMillis())
        }
    }

    fun submitDecision(gateId: String, decision: ApprovalDecision) {
        val missionId = gateToMission.remove(gateId)
        val removedGate = _needsYouGates.value.firstOrNull { it.gateId == gateId }
        _needsYouGates.update { list -> list.filterNot { it.gateId == gateId } }

        if (missionId != null && decision is ApprovalDecision.Answer) {
            updateMission(missionId) { mission ->
                mission.copy(
                    timeline =
                        mission.timeline.map { entry ->
                            if (entry is TimelineEntry.QuestionGateEntry && entry.gateId == gateId) {
                                entry.copy(answerText = decision.text)
                            } else {
                                entry
                            }
                        }
                )
            }
        } else if (missionId != null && removedGate is NeedsYouGate.UserQuestion && decision is ApprovalDecision.Deny) {
            updateMission(missionId) { mission ->
                mission.copy(
                    timeline =
                        mission.timeline.map { entry ->
                            if (entry is TimelineEntry.QuestionGateEntry && entry.gateId == gateId) {
                                entry.copy(answerText = "Dismissed")
                            } else {
                                entry
                            }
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
            runtimes[missionId]?.session?.submitConfirmation(gateId, mapped)
        }
    }

    fun listSavedPolicies(): List<PolicyRule> =
        PolicyEngine(persistentRulesFile = File(stateRoot, "policies.json")).listRules()

    fun removeSavedPolicy(ruleId: String): Boolean {
        val removed = PolicyEngine(persistentRulesFile = File(stateRoot, "policies.json")).removeRule(ruleId)
        runtimes.values.forEach { it.policyEngine.removeRule(ruleId) }
        return removed
    }

    fun inspectSkills(): List<SkillDefinition> = SkillManager(workspaceRootProvider, globalMemoryDir).discoverSkills()

    fun inspectSubagents(approvalMode: ApprovalMode = ApprovalMode.DEFAULT): List<LocalAgentDefinition> =
        AgentRegistry(workspaceRootProvider, globalMemoryDir).refresh(approvalMode)

    private suspend fun compressMissionInternal(missionId: String, runtime: MissionRuntime): Boolean {
        updateMission(missionId) { it.copy(statusLabel = "Compressing history...") }
        val res = runtime.session.compressNow(force = true)
        if (res.status == ChatCompressionService.CompressionStatus.COMPRESSED) {
            appendTimeline(
                missionId,
                TimelineEntry.ContextCompressedEntry(
                    id = UUID.randomUUID().toString(),
                    beforeTokens = res.originalTokenCount,
                    afterTokens = res.newTokenCount,
                    archivedTurns = runtime.contextArchive.readAll().size,
                ),
            )
            updateMission(missionId) {
                it.copy(
                    statusLabel = "Compressed",
                    estimatedContextTokens = res.newTokenCount,
                    isRunning = runningJobs[missionId]?.isActive == true,
                )
            }
            return true
        }
        updateMission(missionId) { it.copy(statusLabel = "Idle", isRunning = runningJobs[missionId]?.isActive == true) }
        return false
    }

    private fun ensureRuntime(missionId: String, config: AgentRunConfig, missionRecord: MissionRecord): MissionRuntime {
        val existing = runtimes[missionId]
        val missionLockedRoot =
            config.workspaceRootPath?.takeIf { it.isNotBlank() }?.let(::File) ?: workspaceRootProvider()
        val router =
            ModelRouterService(
                primaryProvider = config.providerSetting,
                primaryModel = config.model,
                fallbackProvider = config.fallbackProviderSetting,
                fallbackModel = config.fallbackModel,
            )
        if (existing != null) {
            existing.lockedWorkspaceRoot = missionLockedRoot
            existing.modelRouter = router
            existing.policyEngine.setApprovalMode(config.effectiveApprovalMode())
            config.customPolicyRules.forEach { existing.policyEngine.addRule(it, persist = false) }
            existing.memoryManager.refresh()
            existing.skillManager.discoverSkills()
            existing.agentRegistry.refresh(existing.policyEngine.approvalMode)
            val registry = buildToolRegistry(existing)
            existing.chat =
                GeminiChat(
                    providerResolver = providerResolver,
                    modelRouter = router,
                    recordingService = existing.recordingService,
                    initialHistory = existing.chat.getHistory(curated = false),
                )
            existing.client = buildGeminiClient(existing, registry, router, config, missionId)
            existing.session =
                AgentSession(
                    missionId,
                    existing.client,
                    existing.policyEngine,
                    existing.messageBus,
                    existing.injectionService,
                )
            return existing
        }

        val missionRootProvider: () -> File = { runtimes[missionId]?.lockedWorkspaceRoot ?: missionLockedRoot }

        val plansDir = File(stateRoot, "plans/$missionId")
        val policyEngine =
            PolicyEngine(
                initialMode = config.effectiveApprovalMode(),
                persistentRulesFile = File(stateRoot, "policies.json"),
                plansDirProvider = { plansDir },
                initialRules = config.customPolicyRules,
            )
        val messageBus = MessageBus(policyEngine = policyEngine, turnOrigin = TurnOrigin.USER)
        val injectionService = InjectionService()
        val memoryManager =
            MemoryContextManager(
                workspaceRootProvider = missionRootProvider,
                globalConfigDir = globalMemoryDir,
                privateMemoryDir = File(stateRoot, "memory/$missionId"),
            )
        val contextArchive = ContextArchive(File(stateRoot, "archives/$missionId.jsonl"))
        val recordingService = ChatRecordingService(File(stateRoot, "sessions/$missionId.jsonl"))
        val topicState = TopicState(missionRecord.activeTopicTitle, missionRecord.activeTopicIntent)
        val trackerService = TrackerService(File(stateRoot, "tracker/$missionId"))
        val skillManager = SkillManager(missionRootProvider, globalMemoryDir).apply { discoverSkills() }
        val agentRegistry =
            AgentRegistry(missionRootProvider, globalMemoryDir).apply { refresh(policyEngine.approvalMode) }
        val hookSystem = HookSystem()
        val fileObservationTracker = FileObservationTracker()
        val spillService = ToolOutputSpillService(File(stateRoot, "spills/$missionId"))
        val repoMapService = RepoMapService(missionRootProvider)
        val checkpointService =
            CheckpointService(missionRootProvider, File(stateRoot, "checkpoints/$missionId"), fileObservationTracker)

        val (recoveredTurns, recoveredMeta) = recordingService.loadRecoveredSession()
        val chat =
            GeminiChat(
                providerResolver = providerResolver,
                modelRouter = router,
                recordingService = recordingService,
                initialHistory = recoveredTurns,
            )

        val placeholderRegistry = ToolRegistry()
        val placeholderClient =
            buildGeminiClient(
                policyEngine = policyEngine,
                memoryManager = memoryManager,
                contextArchive = contextArchive,
                recordingService = recordingService,
                topicState = topicState,
                agentRegistry = agentRegistry,
                hookSystem = hookSystem,
                chat = chat,
                toolRegistry = placeholderRegistry,
                modelRouter = router,
                injectionService = injectionService,
                missionId = missionId,
                config = config,
            )
        val runtime =
            MissionRuntime(
                policyEngine = policyEngine,
                messageBus = messageBus,
                injectionService = injectionService,
                memoryManager = memoryManager,
                contextArchive = contextArchive,
                recordingService = recordingService,
                topicState = topicState,
                trackerService = trackerService,
                skillManager = skillManager,
                agentRegistry = agentRegistry,
                hookSystem = hookSystem,
                fileObservationTracker = fileObservationTracker,
                spillService = spillService,
                repoMapService = repoMapService,
                checkpointService = checkpointService,
                lockedWorkspaceRoot = missionLockedRoot,
                modelRouter = router,
                chat = chat,
                client = placeholderClient,
                session = AgentSession(missionId, placeholderClient, policyEngine, messageBus, injectionService),
            )

        val registry = buildToolRegistry(runtime)
        val realClient = buildGeminiClient(runtime, registry, router, config, missionId)
        recoveredMeta?.approvedPlanPath?.let { realClient.updateApprovedPlanPath(it) }
        runtime.client = realClient
        runtime.session = AgentSession(missionId, realClient, policyEngine, messageBus, injectionService)
        runtimes[missionId] = runtime
        return runtime
    }

    private fun buildToolRegistry(runtime: MissionRuntime): ToolRegistry {
        lateinit var registry: ToolRegistry
        val mcpByServer =
            mcpBridge
                .getDiscoveredTools()
                .groupBy { it.serverName }
                .entries
                .map { (server, descriptors) ->
                    val rawTools = mcpBridge.buildLlmTools()
                    val matched = rawTools.filter { tool -> descriptors.any { it.exposedName == tool.name } }
                    server to matched
                }
        registry =
            CoreToolRegistrar.buildDefaultRegistry(
                agentRegistry = runtime.agentRegistry,
                executorFactory = { LocalAgentExecutor(providerResolver, registry, runtime.modelRouter) },
                mcpServerToolsByServer = mcpByServer,
            )
        return registry
    }

    private fun buildGeminiClient(
        runtime: MissionRuntime,
        registry: ToolRegistry,
        router: ModelRouterService,
        config: AgentRunConfig,
        missionId: String,
    ): GeminiClient =
        buildGeminiClient(
            policyEngine = runtime.policyEngine,
            memoryManager = runtime.memoryManager,
            contextArchive = runtime.contextArchive,
            recordingService = runtime.recordingService,
            topicState = runtime.topicState,
            agentRegistry = runtime.agentRegistry,
            hookSystem = runtime.hookSystem,
            chat = runtime.chat,
            toolRegistry = registry,
            modelRouter = router,
            injectionService = runtime.injectionService,
            missionId = missionId,
            config = config,
        )

    private fun buildGeminiClient(
        policyEngine: PolicyEngine,
        memoryManager: MemoryContextManager,
        contextArchive: ContextArchive,
        recordingService: ChatRecordingService,
        topicState: TopicState,
        agentRegistry: AgentRegistry,
        hookSystem: HookSystem,
        chat: GeminiChat,
        toolRegistry: ToolRegistry,
        modelRouter: ModelRouterService,
        injectionService: InjectionService,
        missionId: String,
        config: AgentRunConfig,
    ): GeminiClient {
        val baseLlm = BaseLlmClient(providerResolver)
        return GeminiClient(
            chat = chat,
            toolRegistry = toolRegistry,
            policyEngine = policyEngine,
            modelRouter = modelRouter,
            baseLlmClient = baseLlm,
            memoryManager = memoryManager,
            contextArchive = contextArchive,
            maskingService = ToolOutputMaskingService(File(stateRoot, "masked/${missionId.ifBlank { "shared" }}")),
            compressionService = ChatCompressionService(baseLlm),
            recordingService = recordingService,
            loopDetector = LoopDetectionService(baseLlm),
            nextSpeakerChecker = NextSpeakerChecker(baseLlm),
            injectionService = injectionService,
            topicState = topicState,
            agentRegistry = agentRegistry,
            hookSystem = hookSystem,
            maxSessionTurns = config.maxSteps.coerceIn(12, 80),
            autoCompressThresholdRatio = config.autoCompressThresholdRatio,
            enableNextSpeakerCheck = config.enableNextSpeakerCheck,
            enableLoopDetection = config.enableLoopDetection,
            enableVerificationGate = config.enableVerificationGate,
        )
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
            fileObservationTracker = runtime.fileObservationTracker,
            spillService = runtime.spillService,
            repoMapService = runtime.repoMapService,
            checkpointService = runtime.checkpointService,
            onFocusChanged = { focus ->
                updateMission(missionId) { mission ->
                    mission.copy(statusLabel = focus, updatedAt = System.currentTimeMillis())
                }
            },
            onTodosChanged = { todos ->
                updateMission(missionId) { mission ->
                    val existingId = activeBoardEntryId.get()
                    val existingIdx =
                        if (existingId != null) {
                            mission.timeline.indexOfLast { it is TimelineEntry.TaskBoardEntry && it.id == existingId }
                        } else {
                            -1
                        }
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
                updateMission(missionId) { mission ->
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
                updateMission(missionId) { mission ->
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
                updateMission(missionId) { mission ->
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
                updateMission(missionId) { mission ->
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

    private class TimelineSegmentTracker(val turnStartMs: Long) {
        var reasoningId: String = UUID.randomUUID().toString()
            private set

        var narrativeId: String = UUID.randomUUID().toString()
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
            reasoningAdded = true
            return was
        }

        fun markNarrativeAdded(): Boolean {
            val was = narrativeAdded
            narrativeAdded = true
            hasAnyNarrative = true
            return was
        }

        /** Finalizes open text/thought IDs and opens fresh segment IDs so post-tool prose renders chronologically. */
        fun rotateAtToolBoundary(): Pair<String?, String?> {
            val closingReasoning = if (reasoningAdded) reasoningId else null
            val closingNarrative = if (narrativeAdded) narrativeId else null
            if (closingReasoning != null || closingNarrative != null) {
                reasoningId = UUID.randomUUID().toString()
                narrativeId = UUID.randomUUID().toString()
                reasoningBuf.clear()
                narrativeBuf.clear()
                reasoningAdded = false
                narrativeAdded = false
            }
            return closingReasoning to closingNarrative
        }
    }

    private fun handleSessionEvent(missionId: String, ev: AgentSessionEvent, tracker: TimelineSegmentTracker) {
        when (ev) {
            is AgentSessionEvent.Thought -> {
                tracker.reasoningBuf.append(ev.text)
                val alreadyExists = tracker.markReasoningAdded()
                val curReasoningId = tracker.reasoningId
                val curText = tracker.reasoningBuf.toString()
                updateMission(missionId) { mission ->
                    val nextTimeline =
                        if (!alreadyExists) {
                            mission.timeline +
                                TimelineEntry.ReasoningEntry(
                                    id = curReasoningId,
                                    text = curText,
                                    isStreaming = true,
                                    elapsedMs = System.currentTimeMillis() - tracker.turnStartMs,
                                )
                        } else {
                            mission.timeline.map { entry ->
                                if (entry is TimelineEntry.ReasoningEntry && entry.id == curReasoningId) {
                                    entry.copy(
                                        text = curText,
                                        isStreaming = true,
                                        elapsedMs = System.currentTimeMillis() - tracker.turnStartMs,
                                    )
                                } else {
                                    entry
                                }
                            }
                        }
                    mission.copy(statusLabel = ev.subject.ifBlank { "Thinking..." }, timeline = nextTimeline)
                }
            }

            is AgentSessionEvent.Content -> {
                tracker.narrativeBuf.append(ev.text)
                val alreadyExists = tracker.markNarrativeAdded()
                val curNarrativeId = tracker.narrativeId
                val curMarkdown = tracker.narrativeBuf.toString()
                updateMission(missionId) { mission ->
                    val nextTimeline =
                        if (!alreadyExists) {
                            mission.timeline +
                                TimelineEntry.NarrativeEntry(
                                    id = curNarrativeId,
                                    markdown = curMarkdown,
                                    isStreaming = true,
                                )
                        } else {
                            mission.timeline.map { entry ->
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
                    toolHub.onWorkspaceMutated()
                }
                val addedLines = u.diffPreview?.lines()?.count { it.startsWith("+") && !it.startsWith("+++") } ?: 0
                val removedLines = u.diffPreview?.lines()?.count { it.startsWith("-") && !it.startsWith("---") } ?: 0
                val (closingReasoning, closingNarrative) = tracker.rotateAtToolBoundary()
                updateMission(missionId) { mission ->
                    val baseTimeline =
                        if (closingReasoning != null || closingNarrative != null) {
                            mission.timeline.map { entry ->
                                when {
                                    entry is TimelineEntry.ReasoningEntry && entry.id == closingReasoning ->
                                        entry.copy(
                                            isStreaming = false,
                                            elapsedMs = System.currentTimeMillis() - tracker.turnStartMs,
                                        )
                                    entry is TimelineEntry.NarrativeEntry && entry.id == closingNarrative ->
                                        entry.copy(isStreaming = false)
                                    else -> entry
                                }
                            }
                        } else {
                            mission.timeline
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
                    mission.copy(
                        statusLabel =
                            when {
                                u.toolName == "update_focus" -> mission.statusLabel
                                u.status == ToolStepStatus.AWAITING_APPROVAL -> "Awaiting approval: ${u.toolName}"
                                u.status == ToolStepStatus.RUNNING -> "Running ${u.displayTitle}"
                                else -> mission.statusLabel
                            },
                        timeline = timeline,
                    )
                }
            }

            is AgentSessionEvent.ToolOutput -> {
                val out = ev.output
                if (out.chunk.isNotBlank()) {
                    updateMission(missionId) { mission ->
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
                _needsYouGates.update { it + gate }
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
                updateMission(missionId) {
                    it.copy(
                        totalTokens = ev.totalUsage.totalTokens,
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
                updateMission(missionId) { it.copy(statusLabel = "Retrying (${ev.attempt}/${ev.maxAttempts})...") }
            }

            is AgentSessionEvent.AgentEnd -> {
                if (ev.verifiedFilesChanged.isNotEmpty()) {
                    toolHub.onWorkspaceMutated()
                }
                val finalMode = runtimes[missionId]?.policyEngine?.approvalMode ?: ApprovalMode.DEFAULT
                val needTerminalNarrative = !tracker.hasAnyNarrative && ev.finalText.isNotBlank()
                val fallbackNarrativeId = tracker.narrativeId
                if (needTerminalNarrative) tracker.markNarrativeAdded()
                updateMission(missionId) {
                    val nextTimeline =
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

    private fun mapDetailsToGate(
        missionId: String,
        details: ConfirmationUiDetails,
        subagentName: String?,
    ): NeedsYouGate =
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
            is ConfirmationUiDetails.Execute ->
                NeedsYouGate.ToolApproval(
                    gateId = details.correlationId,
                    missionId = missionId,
                    toolCallId = details.correlationId,
                    toolName = details.toolName,
                    summary = "${details.title}: ${details.command}",
                    inputJson = details.command,
                    riskTierLabel = details.riskTier.name,
                    subagentName = subagentName,
                )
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

    private fun computeExcludedTools(config: AgentRunConfig): Set<String> = buildSet {
        val enabledGroups = config.enabledGroups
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
            // Trim overlapping duplicate declarations from active prompt schemas; aliases/direct calls stay supported.
            add("search_symbols")
        }
        if (ToolCapabilityGroup.SHELL !in enabledGroups) {
            addAll(listOf("run_shell_command", "run_diagnostics", "start_server", "stop_server", "read_terminal"))
        }
        if (ToolCapabilityGroup.BROWSER !in enabledGroups) {
            addAll(
                listOf(
                    "browser_open",
                    "browser_inspect",
                    "browser_click",
                    "browser_type",
                    "browser_eval",
                    "browser_console_logs",
                )
            )
        }
        if (ToolCapabilityGroup.GIT !in enabledGroups) {
            addAll(listOf("git_status", "git_diff", "git_log", "git_commit", "git_branch_checkout"))
        }
        if (ToolCapabilityGroup.WEB !in enabledGroups) {
            addAll(listOf("web_fetch", "google_web_search"))
        }
        if (ToolCapabilityGroup.SUBAGENTS !in enabledGroups) {
            addAll(listOf("delegate_to_agent", "dispatch_parallel_agents"))
        }
        // `write_todos` supersedes legacy tracker tools; omit extra task system unless explicitly invoked.
        addAll(listOf("tracker_create_task", "tracker_update_task", "tracker_list_tasks"))
        if (config.mode == AgentMode.FAST) {
            addAll(
                listOf(
                    "update_topic",
                    "semantic_code_search",
                    "read_earlier",
                    "checkpoint_save",
                    "checkpoint_list",
                    "checkpoint_restore",
                    "list_mcp_resources",
                )
            )
        }
    }

    private fun appendTimeline(missionId: String, entry: TimelineEntry) {
        updateMission(missionId) { mission ->
            mission.copy(timeline = mission.timeline + entry, updatedAt = System.currentTimeMillis())
        }
    }

    private fun finalizeStreamingEntries(missionId: String, tracker: TimelineSegmentTracker) {
        val currentReasoningId = tracker.reasoningId
        val currentNarrativeId = tracker.narrativeId
        updateMission(missionId) { mission ->
            mission.copy(
                timeline =
                    mission.timeline.map { entry ->
                        when {
                            entry is TimelineEntry.ReasoningEntry &&
                                (entry.id == currentReasoningId || entry.isStreaming) ->
                                entry.copy(
                                    isStreaming = false,
                                    elapsedMs = System.currentTimeMillis() - tracker.turnStartMs,
                                )
                            entry is TimelineEntry.NarrativeEntry &&
                                (entry.id == currentNarrativeId || entry.isStreaming) -> entry.copy(isStreaming = false)
                            else -> entry
                        }
                    }
            )
        }
    }

    private fun clearMissionGates(missionId: String) {
        val gateIds = gateToMission.filterValues { it == missionId }.keys.toList()
        gateIds.forEach { gateToMission.remove(it) }
        _needsYouGates.update { list -> list.filterNot { it.missionId == missionId } }
    }

    private fun updateMission(missionId: String, transform: (MissionRecord) -> MissionRecord) {
        missionRepo.update(missionId, transform = transform)
    }
}
