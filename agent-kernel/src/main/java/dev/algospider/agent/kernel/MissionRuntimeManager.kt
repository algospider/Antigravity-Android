package dev.algospider.agent.kernel

import dev.algospider.agent.kernel.agent.AgentSession
import dev.algospider.agent.kernel.agents.AgentRegistry
import dev.algospider.agent.kernel.agents.BackgroundSubagentService
import dev.algospider.agent.kernel.agents.LocalAgentExecutor
import dev.algospider.agent.kernel.bus.AgentEventBus
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ChatCompressionService
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.RepoMapService
import dev.algospider.agent.kernel.context.ToolOutputMaskingService
import dev.algospider.agent.kernel.context.ToolOutputSpillService
import dev.algospider.agent.kernel.core.GeminiChat
import dev.algospider.agent.kernel.core.GeminiClient
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.TurnOrigin
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.LoopDetectionService
import dev.algospider.agent.kernel.services.ModelRouterService
import dev.algospider.agent.kernel.services.NextSpeakerChecker
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.services.WorkspaceHookLoader
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.kernel.tools.CoreToolRegistrar
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.TokenUsage
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderSetting
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class MissionRuntime(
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
    val backgroundSubagents: BackgroundSubagentService,
    @Volatile var lockedWorkspaceRoot: File?,
    @Volatile var lastGroundedWorkspacePath: String? = null,
    var modelRouter: ModelRouterService,
    var chat: GeminiChat,
    var client: GeminiClient,
    var session: AgentSession,
    @Volatile var lastTouchedMs: Long = System.currentTimeMillis(),
)

/**
 * Owns per-mission [MissionRuntime] construction, rebuilds with preserved usage/approved-plan state, bounded cache
 * eviction of idle runtimes, and graceful shutdown.
 */
internal class MissionRuntimeManager(
    private val providerResolver: (ProviderSetting) -> Provider<ProviderSetting>,
    private val workspaceRootProvider: () -> File,
    private val stateRootProvider: () -> File,
    private val globalMemoryDirProvider: () -> File,
    private val shellBridge: ShellBridge,
    private val mcpBridge: McpBridge,
    private val eventBus: AgentEventBus,
    private val maxCachedRuntimes: Int = 12,
) {
    private val runtimes = ConcurrentHashMap<String, MissionRuntime>()

    operator fun get(missionId: String): MissionRuntime? = runtimes[missionId]

    fun values(): Collection<MissionRuntime> = runtimes.values

    fun activeOrLatestMissionId(preferredId: String?, runningIds: Set<String>): String? =
        runningIds.firstOrNull() ?: preferredId?.takeIf { runtimes.containsKey(it) } ?: runtimes.keys.lastOrNull()

    fun ensureRuntime(
        missionId: String,
        config: AgentRunConfig,
        missionRecord: MissionRecord,
        activeRunningIds: Set<String>,
    ): MissionRuntime {
        val stateRoot = stateRootProvider()
        val globalMemoryDir = globalMemoryDirProvider()
        val existing = runtimes[missionId]
        val missionLockedRoot =
            config.workspaceRootPath?.takeIf { it.isNotBlank() }?.let(::File) ?: workspaceRootProvider()
        val router =
            ModelRouterService(
                primaryProvider = config.providerSetting,
                primaryModel = config.model,
                fallbackProvider = config.fallbackProviderSetting,
                fallbackModel = config.fallbackModel,
                fastProvider = config.fastProviderSetting,
                fastModel = config.fastModel,
            )

        if (existing != null) {
            val prevUsage = existing.client.snapshotTotalUsage()
            val prevApprovedPlan = existing.client.snapshotApprovedPlanPath() ?: missionRecord.approvedPlanPath
            existing.lastTouchedMs = System.currentTimeMillis()
            existing.lockedWorkspaceRoot = missionLockedRoot
            existing.modelRouter = router
            existing.policyEngine.setApprovalMode(config.effectiveApprovalMode())
            config.customPolicyRules.forEach { existing.policyEngine.addRule(it, persist = false) }
            existing.memoryManager.refresh()
            existing.skillManager.discoverSkills()
            existing.agentRegistry.refresh(existing.policyEngine.approvalMode)
            WorkspaceHookLoader.populateHooks(existing.hookSystem, missionLockedRoot, globalMemoryDir, shellBridge)
            val registry = buildToolRegistry(existing)
            existing.chat =
                GeminiChat(
                    providerResolver = providerResolver,
                    modelRouter = router,
                    recordingService = existing.recordingService,
                    initialHistory = existing.chat.getHistory(curated = false),
                )
            val rebuiltClient =
                buildGeminiClient(existing, registry, router, config, missionId, initialUsage = prevUsage)
            prevApprovedPlan?.let { rebuiltClient.updateApprovedPlanPath(it) }
            existing.client = rebuiltClient
            existing.session =
                AgentSession(
                    missionId,
                    rebuiltClient,
                    existing.policyEngine,
                    existing.messageBus,
                    existing.injectionService,
                )
            return existing
        }

        evictIdleIfOverCapacity(activeRunningIds)

        val missionRootProvider: () -> File = { runtimes[missionId]?.lockedWorkspaceRoot ?: missionLockedRoot }
        val plansDir = File(stateRoot, "plans/$missionId")
        val policyEngine =
            PolicyEngine(
                initialMode = config.effectiveApprovalMode(),
                persistentRulesFile = File(stateRoot, "policies.json"),
                plansDirProvider = { plansDir },
                initialRules = config.customPolicyRules,
                starlarkRulesProvider = {
                    dev.algospider.agent.workspace.WorkspaceDiscovery.discoverExecutionPolicyRuleFiles(
                        missionRootProvider(),
                        globalMemoryDir,
                    )
                },
            )
        val messageBus =
            MessageBus(
                policyEngine = policyEngine,
                turnOrigin = TurnOrigin.USER,
                rulesAmendFileProvider = { File(missionRootProvider(), ".agent/rules/default.rules") },
            )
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
        WorkspaceHookLoader.populateHooks(hookSystem, missionLockedRoot, globalMemoryDir, shellBridge)
        val fileObservationTracker = FileObservationTracker()
        val spillService = ToolOutputSpillService(File(stateRoot, "spills/$missionId"))
        val repoMapService = RepoMapService(missionRootProvider)
        val checkpointService =
            CheckpointService(missionRootProvider, File(stateRoot, "checkpoints/$missionId"), fileObservationTracker)

        val (recoveredTurns, recoveredMeta) = recordingService.loadRecoveredSession()
        val initialUsage =
            recoveredMeta?.totalUsage
                ?: TokenUsage(
                    promptTokens = missionRecord.promptTokens,
                    completionTokens = missionRecord.completionTokens,
                    cachedTokens = missionRecord.cachedTokens,
                    cacheWriteTokens = missionRecord.cacheWriteTokens,
                    reasoningTokens = missionRecord.reasoningTokens,
                    totalTokens = missionRecord.totalTokens,
                    costUsd = missionRecord.costUsd,
                )
        val chat =
            GeminiChat(
                    providerResolver = providerResolver,
                    modelRouter = router,
                    recordingService = recordingService,
                    initialHistory = recoveredTurns,
                )
                .apply { promptCacheKey = missionId.takeIf { it.isNotBlank() } }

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
                initialUsage = initialUsage,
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
                backgroundSubagents = BackgroundSubagentService(injectionService),
                lockedWorkspaceRoot = missionLockedRoot,
                modelRouter = router,
                chat = chat,
                client = placeholderClient,
                session = AgentSession(missionId, placeholderClient, policyEngine, messageBus, injectionService),
            )

        val registry = buildToolRegistry(runtime)
        val realClient = buildGeminiClient(runtime, registry, router, config, missionId, initialUsage = initialUsage)
        (recoveredMeta?.approvedPlanPath ?: missionRecord.approvedPlanPath)?.let {
            realClient.updateApprovedPlanPath(it)
        }
        runtime.client = realClient
        runtime.session = AgentSession(missionId, realClient, policyEngine, messageBus, injectionService)
        runtimes[missionId] = runtime
        return runtime
    }

    fun shutdown() {
        runtimes.values.forEach { rt ->
            runCatching { rt.backgroundSubagents.cancelAll() }
            runCatching { rt.messageBus.cancelAllPending("Kernel shutdown") }
        }
        runtimes.clear()
    }

    private fun evictIdleIfOverCapacity(activeRunningIds: Set<String>) {
        if (runtimes.size < maxCachedRuntimes) return
        val victim = runtimes.entries.filter { it.key !in activeRunningIds }.minByOrNull { it.value.lastTouchedMs }?.key
        if (victim != null) {
            runtimes.remove(victim)?.let { rt ->
                runCatching { rt.backgroundSubagents.cancelAll() }
                runCatching { rt.messageBus.cancelAllPending("Evicted idle runtime") }
            }
        }
    }

    private fun buildToolRegistry(runtime: MissionRuntime): ToolRegistry {
        lateinit var registry: ToolRegistry
        val discoveredTools = mcpBridge.getDiscoveredTools()
        val hintMap = discoveredTools.associate { it.exposedName to it.hints }
        val allMcpTools = mcpBridge.buildLlmTools()
        val mcpByServer =
            discoveredTools
                .groupBy { it.serverName }
                .entries
                .map { (server, descriptors) ->
                    val matched = allMcpTools.filter { tool -> descriptors.any { it.exposedName == tool.name } }
                    server to matched
                }
        registry =
            CoreToolRegistrar.buildDefaultRegistry(
                agentRegistry = runtime.agentRegistry,
                executorFactory = { LocalAgentExecutor(providerResolver, registry, runtime.modelRouter) },
                mcpServerToolsByServer = mcpByServer,
                mcpToolHints = hintMap,
            )
        return registry
    }

    private fun buildGeminiClient(
        runtime: MissionRuntime,
        registry: ToolRegistry,
        router: ModelRouterService,
        config: AgentRunConfig,
        missionId: String,
        initialUsage: TokenUsage,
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
            initialUsage = initialUsage,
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
        initialUsage: TokenUsage,
    ): GeminiClient {
        val stateRoot = stateRootProvider()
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
            maxSessionTurns = config.maxSteps.coerceIn(2, 80),
            autoCompressThresholdRatio = config.autoCompressThresholdRatio,
            enableNextSpeakerCheck = config.enableNextSpeakerCheck,
            enableLoopDetection = config.enableLoopDetection,
            enableVerificationGate = config.enableVerificationGate,
            missionIdForMetadata = missionId,
            initialUsage = initialUsage,
        )
    }
}
