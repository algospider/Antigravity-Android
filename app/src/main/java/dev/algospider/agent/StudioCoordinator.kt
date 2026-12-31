@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class, kotlinx.coroutines.FlowPreview::class)

package dev.algospider.agent

import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.config.PermissionStatusSnapshot
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.config.StudioConfigState
import dev.algospider.agent.config.StudioConfigStore
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.config.StudioThemePalette
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentRunConfig
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.ApprovalDecision
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.AutonomyPolicy
import dev.algospider.agent.kernel.ContextAttachment
import dev.algospider.agent.kernel.ContextAttachmentKind
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.MissionRecord
import dev.algospider.agent.kernel.MissionRepository
import dev.algospider.agent.kernel.NeedsYouGate
import dev.algospider.agent.kernel.RewindMode
import dev.algospider.agent.kernel.SlashAction
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.ToolCapabilityGroup
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.bus.AgentDomainEvent
import dev.algospider.agent.kernel.context.ExperienceCard
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.kernel.skills.SkillDefinition
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.ProviderManager
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.mcp.McpDiscoveredPrompt
import dev.algospider.agent.mcp.McpDiscoveredResource
import dev.algospider.agent.mcp.McpServerProfile
import dev.algospider.agent.mcp.McpTransportKind
import dev.algospider.agent.terminal.runtime.LinuxToolchainPreset
import dev.algospider.agent.terminal.runtime.RunnableModuleTarget
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.GitSummary
import dev.algospider.agent.workspace.LocalStoragePaths
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.ToolchainProbeResult
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceInfo
import dev.algospider.agent.workspace.WorkspaceStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class StudioDestination(val label: String) {
    MISSION("Mission"),
    WORKBENCH("Code & Git"),
    TERMINAL("Terminal"),
    BROWSER("Browser"),
    ARTIFACTS("Artifacts"),
}

enum class DockPanel(val label: String) {
    CODE_AND_GIT("Code & Git"),
    TERMINAL("Terminal"),
    BROWSER("Browser"),
    ARTIFACTS("Artifacts"),
}

data class CodeEditorBuffer(
    val absolutePath: String,
    val relativePath: String,
    val savedText: String,
    val draftText: String,
) {
    val isDirty: Boolean
        get() = savedText != draftText
}

data class ComposerDraft(val text: String = "", val mediaParts: List<UIMessagePart> = emptyList())

data class PendingSetupTerminalTask(
    val label: String,
    val isRunning: Boolean = true,
    val exitCode: Int? = null,
    val returnStepIndex: Int = 3,
)

class StudioCoordinator(
    val configStore: StudioConfigStore,
    val workspaceStore: WorkspaceStore,
    val gitEngine: GitEngine,
    val terminalRuntime: TerminalRuntime,
    val browserController: BrowserSessionController,
    val mcpClient: DynamicMcpClient,
    private val providerManager: ProviderManager,
    private val missionRepo: MissionRepository,
    val kernel: DynamicAgentKernel,
    catalogCacheDir: File? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeDestination = MutableStateFlow(StudioDestination.MISSION)
    val activeDestination: StateFlow<StudioDestination> = _activeDestination.asStateFlow()

    private val _desktopDockPanel = MutableStateFlow(DockPanel.CODE_AND_GIT)
    val desktopDockPanel: StateFlow<DockPanel> = _desktopDockPanel.asStateFlow()

    private val _showDesktopDock = MutableStateFlow(true)
    val showDesktopDock: StateFlow<Boolean> = _showDesktopDock.asStateFlow()

    private val _requestedWorkbenchSubMode = MutableStateFlow<String?>(null)
    val requestedWorkbenchSubMode: StateFlow<String?> = _requestedWorkbenchSubMode.asStateFlow()

    private val _activeMissionId =
        MutableStateFlow(
            missionRepo
                .getOrCreateDefaultForWorkspace(
                    workspaceStore.activeWorkspace.value.id,
                    configStore.state.value.defaultMode,
                )
                .id
        )
    val activeMissionId: StateFlow<String> = _activeMissionId.asStateFlow()

    val activeMission: StateFlow<MissionRecord?> =
        combine(missionRepo.missions, _activeMissionId) { missions, id ->
                missions.firstOrNull { it.id == id } ?: missions.firstOrNull()
            }
            .stateIn(scope, SharingStarted.Eagerly, null)

    private val _attachments = MutableStateFlow<List<ContextAttachment>>(emptyList())
    val attachments: StateFlow<List<ContextAttachment>> = _attachments.asStateFlow()

    private val _draftsByMission = MutableStateFlow<Map<String, ComposerDraft>>(emptyMap())
    val draftsByMission: StateFlow<Map<String, ComposerDraft>> = _draftsByMission.asStateFlow()

    private val _selectedArtifact = MutableStateFlow<ArtifactRecord?>(null)
    val selectedArtifact: StateFlow<ArtifactRecord?> = _selectedArtifact.asStateFlow()

    private val _toastBanner = MutableStateFlow<String?>(null)
    val toastBanner: StateFlow<String?> = _toastBanner.asStateFlow()

    private val _permissions = MutableStateFlow<PermissionStatusSnapshot?>(null)
    val permissions: StateFlow<PermissionStatusSnapshot?> = _permissions.asStateFlow()

    private val _pendingSetupTask = MutableStateFlow<PendingSetupTerminalTask?>(null)
    val pendingSetupTask: StateFlow<PendingSetupTerminalTask?> = _pendingSetupTask.asStateFlow()

    private val _returnToSetupGuideStep = MutableStateFlow<Int?>(null)
    val returnToSetupGuideStep: StateFlow<Int?> = _returnToSetupGuideStep.asStateFlow()

    private val _activeCheckpoints = MutableStateFlow<List<CheckpointService.CheckpointEntry>>(emptyList())
    val activeCheckpoints: StateFlow<List<CheckpointService.CheckpointEntry>> = _activeCheckpoints.asStateFlow()

    private val _mcpResources = MutableStateFlow<List<McpDiscoveredResource>>(emptyList())
    val mcpResources: StateFlow<List<McpDiscoveredResource>> = _mcpResources.asStateFlow()

    private val _mcpPrompts = MutableStateFlow<List<McpDiscoveredPrompt>>(emptyList())
    val mcpPrompts: StateFlow<List<McpDiscoveredPrompt>> = _mcpPrompts.asStateFlow()

    val providerCatalog =
        ProviderCatalogController(
            configStore = configStore,
            providerManager = providerManager,
            scope = scope,
            onToast = { _toastBanner.value = it },
            catalogCacheDir = catalogCacheDir,
        )

    val workspaceEditor =
        WorkspaceEditorController(
            workspaceStore = workspaceStore,
            gitEngine = gitEngine,
            terminalRuntime = terminalRuntime,
            kernel = kernel,
            scope = scope,
            onToast = { _toastBanner.value = it },
            onNavigateDestination = { _activeDestination.value = it },
            onSelectDesktopDock = { selectDesktopDock(it) },
            onRefreshCheckpoints = { missionId ->
                if (missionId.isNotBlank()) {
                    _activeCheckpoints.value = kernel.listCheckpoints(missionId)
                }
            },
            activeMissionIdProvider = { _activeMissionId.value },
        )

    val workspaceFiles: StateFlow<List<File>> = workspaceEditor.workspaceFiles
    val gitSummary: StateFlow<GitSummary?> = workspaceEditor.gitSummary
    val editorBuffer: StateFlow<CodeEditorBuffer?> = workspaceEditor.editorBuffer
    val modelFetchStatus: StateFlow<String?> = providerCatalog.modelFetchStatus
    val catalogProviders: StateFlow<List<ModelsDevCatalog.CatalogProvider>> = providerCatalog.catalogProviders
    val slashActions: StateFlow<List<SlashAction>> = workspaceEditor.slashActions
    val discoveredHooks: StateFlow<List<WorkspaceDiscovery.DiscoveredHookEntry>> = workspaceEditor.discoveredHooks
    val loadedMemory: StateFlow<List<WorkspaceDiscovery.MemoryFileEntry>> = workspaceEditor.loadedMemory
    val experienceCards: StateFlow<List<ExperienceCard>> = workspaceEditor.experienceCards
    val preflightProbe: StateFlow<ToolchainProbeResult?> = workspaceEditor.preflightProbe

    fun refreshPermissions(context: android.content.Context) {
        val appCtx = context.applicationContext
        _permissions.value = AndroidPermissionsManager.inspect(appCtx)
        terminalRuntime.refreshStoragePermissionsState()
        // OEM ROMs (MIUI/ColorOS/OneUI) occasionally propagate MANAGE_EXTERNAL_STORAGE appops ~250ms after onResume.
        scope.launch {
            delay(300L)
            _permissions.value = AndroidPermissionsManager.inspect(appCtx)
            terminalRuntime.refreshStoragePermissionsState()
        }
    }

    val config: StateFlow<StudioConfigState> = configStore.state
    val isConfigLoaded: StateFlow<Boolean> = configStore.isLoaded
    val missions: StateFlow<List<MissionRecord>> = kernel.missions
    val needsYouGates: StateFlow<List<NeedsYouGate>> = kernel.needsYouGates
    val queuedPrompts = kernel.queuedPrompts
    val activeRunningMissionCount: StateFlow<Int> = kernel.activeRunningMissionCount

    init {
        missionRepo.clearAllRunningFlags()
        refreshWorkspaceData()
        scope.launch {
            configStore.state
                .map { it.mcpServers }
                .distinctUntilChanged()
                .collect { servers -> mcpClient.syncServers(servers) }
        }
        scope.launch {
            configStore.state
                .map { it.defaultSearchEngine to it.searxngUrl }
                .distinctUntilChanged()
                .collect { (engineKey, searxUrl) -> browserController.configureSearchDefaults(engineKey, searxUrl) }
        }
        scope.launch {
            mcpClient.statuses.debounce(150L).collect {
                _mcpResources.value = mcpClient.getDiscoveredResources()
                _mcpPrompts.value = mcpClient.getDiscoveredPrompts()
                workspaceEditor.refreshSlashActions()
            }
        }
        scope.launch {
            combine(_activeMissionId, kernel.missions) { id, allMissions ->
                    val promptCount =
                        allMissions.firstOrNull { it.id == id }?.timeline?.count { it is TimelineEntry.PromptEntry }
                            ?: 0
                    id to promptCount
                }
                .distinctUntilChanged()
                .collect { (missionId, _) ->
                    if (missionId.isNotBlank()) {
                        _activeCheckpoints.value = kernel.listCheckpoints(missionId)
                    }
                }
        }
        scope.launch {
            kernel.eventBus.events.collect { evt ->
                if (evt is AgentDomainEvent.CheckpointRecorded && evt.missionId == _activeMissionId.value) {
                    _activeCheckpoints.value = kernel.listCheckpoints(evt.missionId)
                }
            }
        }
        scope.launch {
            kernel.missions
                .map { allMissions ->
                    val running = allMissions.filter { it.isRunning }
                    val summary =
                        running.firstOrNull()?.let { first ->
                            if (running.size == 1) "${first.title}: ${first.statusLabel}"
                            else "${running.size} missions running · ${first.title}"
                        }
                    running.size to summary
                }
                .distinctUntilChanged()
                .collect { (runningCount, summary) ->
                    terminalRuntime.updateServiceActiveMissions(runningCount, summary)
                }
        }
    }

    fun selectDestination(dest: StudioDestination) {
        _activeDestination.value = dest
        if (dest == StudioDestination.WORKBENCH) refreshWorkspaceData()
    }

    fun selectDesktopDock(panel: DockPanel) {
        _desktopDockPanel.value = panel
        _showDesktopDock.value = true
        if (panel == DockPanel.CODE_AND_GIT) refreshWorkspaceData()
    }

    fun toggleDesktopDock() {
        _showDesktopDock.value = !_showDesktopDock.value
    }

    fun openGitWorkbench(isDesktopLayout: Boolean) {
        _requestedWorkbenchSubMode.value = "GIT"
        if (isDesktopLayout) {
            selectDesktopDock(DockPanel.CODE_AND_GIT)
        } else {
            selectDestination(StudioDestination.WORKBENCH)
        }
    }

    fun consumeRequestedWorkbenchSubMode() {
        _requestedWorkbenchSubMode.value = null
    }

    fun refreshWorkspaceData() = workspaceEditor.refreshWorkspaceData()

    fun switchWorkspace(ws: WorkspaceInfo) {
        workspaceStore.selectWorkspace(ws.id)
        workspaceEditor.clearEditor()
        val mission = missionRepo.getOrCreateDefaultForWorkspace(ws.id, config.value.defaultMode)
        _activeMissionId.value = mission.id
        refreshWorkspaceData()
    }

    fun createWorkspace(name: String, seedWebDemo: Boolean) {
        val created = workspaceStore.createWorkspace(name, seedWebDemo)
        workspaceEditor.clearEditor()
        val mission =
            missionRepo.createMission(created.id, title = "Mission: ${created.name}", mode = config.value.defaultMode)
        _activeMissionId.value = mission.id
        refreshWorkspaceData()
    }

    fun cloneGitWorkspace(remoteUrl: String) {
        scope.launch {
            _toastBanner.value = "Cloning repository…"
            val dest = workspaceStore.allocateCloneDirectory(remoteUrl)
            val result = gitEngine.cloneRepository(remoteUrl, dest)
            result.fold(
                onSuccess = { dir ->
                    val ws = workspaceStore.registerDirectory(dir, dir.name)
                    workspaceEditor.clearEditor()
                    val mission =
                        missionRepo.createMission(ws.id, title = "Explore ${ws.name}", mode = config.value.defaultMode)
                    _activeMissionId.value = mission.id
                    refreshWorkspaceData()
                    _toastBanner.value = "Cloned ${ws.name}"
                },
                onFailure = { err -> _toastBanner.value = "Clone failed: ${err.message}" },
            )
        }
    }

    fun registerLocalPath(path: String) {
        val dir = File(path.trim())
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) {
            _toastBanner.value =
                "Directory does not exist or is unreadable (grant Storage Access or use SAF import): $path"
            return
        }
        val ws = workspaceStore.registerDirectory(dir)
        workspaceEditor.clearEditor()
        _activeMissionId.value =
            missionRepo.createMission(ws.id, title = "Workspace ${ws.name}", mode = config.value.defaultMode).id
        refreshWorkspaceData()
    }

    /**
     * Imports a user-selected SAF tree URI via [DocumentFile] into fast App-Private POSIX storage so builds
     * (`./gradlew`, `npm`, `python -m venv`, `git`) work even without `MANAGE_EXTERNAL_STORAGE`.
     */
    fun importSafFolderAsWorkspace(context: android.content.Context, treeUri: android.net.Uri) {
        val appCtx = context.applicationContext
        scope.launch {
            val folderName = LocalStoragePaths.suggestSafDisplayName(appCtx, treeUri)
            _toastBanner.value = "Importing '$folderName' to fast POSIX workspace…"
            val dest = workspaceStore.allocateCloneDirectory(folderName)
            try {
                val res = LocalStoragePaths.importDocumentTreeToDirectory(appCtx, treeUri, dest)
                val ws = workspaceStore.registerDirectory(dest, folderName)
                workspaceEditor.clearEditor()
                _activeMissionId.value =
                    missionRepo.createMission(ws.id, title = "Workspace ${ws.name}", mode = config.value.defaultMode).id
                refreshWorkspaceData()
                val skippedNote = if (res.skippedEntries.isNotEmpty()) " (${res.skippedEntries.size} skipped)" else ""
                _toastBanner.value = "Imported ${res.filesCopied} files into '${ws.name}'$skippedNote"
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                runCatching { dest.deleteRecursively() }
                _toastBanner.value = "Folder import failed: ${err.message}"
            }
        }
    }

    /** Copies a shared `/sdcard` (FUSE `noexec`) workspace into fast App-Private POSIX storage. */
    fun copySharedWorkspaceToNative(ws: WorkspaceInfo) {
        scope.launch {
            val sourceDir = File(ws.path)
            _toastBanner.value = "Copying '${ws.name}' to fast POSIX workspace…"
            val dest = workspaceStore.allocateCloneDirectory("${ws.name}-posix")
            try {
                val res = LocalStoragePaths.copyDirectoryToPrivateWorkspace(sourceDir, dest)
                val newWs = workspaceStore.registerDirectory(dest, "${ws.name} (POSIX)")
                workspaceEditor.clearEditor()
                _activeMissionId.value =
                    missionRepo
                        .createMission(newWs.id, title = "Workspace ${newWs.name}", mode = config.value.defaultMode)
                        .id
                refreshWorkspaceData()
                _toastBanner.value = "Copied ${res.filesCopied} files to App-Private POSIX ('${newWs.name}')"
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                runCatching { dest.deleteRecursively() }
                _toastBanner.value = "Copy failed: ${err.message}"
            }
        }
    }

    fun createNewMission() {
        val wsId = workspaceStore.activeWorkspace.value.id
        val modelLimit =
            config.value
                .resolveActiveProviderAndModel()
                ?.second
                ?.modelId
                ?.let { dev.algospider.agent.llm.core.TokenLimits.tokenLimit(it) }
                ?: 200_000
        val created =
            missionRepo.createMission(
                workspaceId = wsId,
                title = "New Mission",
                mode = config.value.defaultMode,
                contextWindowLimit = modelLimit,
            )
        if (kernel.activeRunningMissionCount.value == 0) {
            browserController.releaseAgentControl()
        }
        _activeMissionId.value = created.id
        _activeDestination.value = StudioDestination.MISSION
    }

    fun selectMission(mission: MissionRecord) {
        if (workspaceStore.activeWorkspace.value.id != mission.workspaceId) {
            val ws = workspaceStore.workspaces.value.firstOrNull { it.id == mission.workspaceId }
            if (ws != null) {
                workspaceStore.selectWorkspace(ws.id)
                workspaceEditor.clearEditor()
                refreshWorkspaceData()
            }
        }
        _activeMissionId.value = mission.id
        _activeDestination.value = StudioDestination.MISSION
    }

    fun deleteMission(missionId: String) {
        missionRepo.deleteMission(missionId)
        if (_activeMissionId.value == missionId) {
            val replacement =
                missionRepo.getOrCreateDefaultForWorkspace(
                    workspaceStore.activeWorkspace.value.id,
                    config.value.defaultMode,
                )
            _activeMissionId.value = replacement.id
        }
    }

    fun togglePinMission(mission: MissionRecord) {
        missionRepo.upsert(mission.copy(isPinned = !mission.isPinned), persist = true)
    }

    fun addAttachment(attachment: ContextAttachment) {
        _attachments.value = (_attachments.value.filterNot { it.id == attachment.id } + attachment).takeLast(8)
    }

    fun removeAttachment(id: String) {
        _attachments.value = _attachments.value.filterNot { it.id == id }
    }

    fun attachFile(file: File) {
        val root = File(workspaceStore.activeWorkspace.value.path)
        addAttachment(
            ContextAttachment(
                id = "file:${file.absolutePath}",
                kind = ContextAttachmentKind.FILE,
                label = PathSafety.relativePath(root, file),
                refPath = file.absolutePath,
            )
        )
    }

    fun attachTerminalOutput() {
        addAttachment(ContextAttachment("terminal:latest", ContextAttachmentKind.TERMINAL, "Terminal"))
        _activeDestination.value = StudioDestination.MISSION
    }

    fun attachBrowserSnapshot() {
        val b = browserController.state.value
        val label =
            b.readerPage?.title?.takeIf { it.isNotBlank() }?.let { "Reader: ${it.take(36)}" }
                ?: b.lastSearchQuery.takeIf { it.isNotBlank() && b.showSearchResults }?.let { "Search: ${it.take(32)}" }
                ?: "Browser DOM"
        addAttachment(ContextAttachment("browser:latest", ContextAttachmentKind.BROWSER, label))
        _activeDestination.value = StudioDestination.MISSION
    }

    fun attachGitDiff() {
        addAttachment(ContextAttachment("git:diff", ContextAttachmentKind.CHANGES, "Git Diff"))
        _activeDestination.value = StudioDestination.MISSION
    }

    fun updateDraftText(missionId: String, text: String) {
        if (missionId.isBlank()) return
        val cur = _draftsByMission.value[missionId] ?: ComposerDraft()
        _draftsByMission.value = _draftsByMission.value + (missionId to cur.copy(text = text))
    }

    fun addDraftMedia(missionId: String, part: UIMessagePart) {
        if (missionId.isBlank()) return
        val cur = _draftsByMission.value[missionId] ?: ComposerDraft()
        _draftsByMission.value = _draftsByMission.value + (missionId to cur.copy(mediaParts = cur.mediaParts + part))
    }

    fun removeDraftMediaAt(missionId: String, index: Int) {
        if (missionId.isBlank()) return
        val cur = _draftsByMission.value[missionId] ?: return
        _draftsByMission.value =
            _draftsByMission.value +
                (missionId to cur.copy(mediaParts = cur.mediaParts.filterIndexed { i, _ -> i != index }))
    }

    fun clearDraft(missionId: String) {
        _draftsByMission.value = _draftsByMission.value - missionId
    }

    fun cancelQueuedPrompt(missionId: String, queueItemId: String) {
        kernel.cancelQueuedPrompt(missionId, queueItemId)
    }

    fun steerQueuedPromptNow(missionId: String, queueItemId: String) {
        kernel.steerQueuedPromptNow(missionId, queueItemId)
    }

    fun submitPrompt(prompt: String, extraParts: List<UIMessagePart> = emptyList()) {
        val cfg = config.value
        val resolved = cfg.resolveActiveProviderAndModel()
        if (resolved == null) {
            _toastBanner.value = "Configure an AI provider in Settings first."
            return
        }
        val (provider, model) = resolved
        val fallback = cfg.resolveFallbackProviderAndModel(provider)
        val fast = cfg.resolveFastSummarizerProviderAndModel()
        val missionId = _activeMissionId.value
        val sentAttachments = _attachments.value
        _attachments.value = emptyList()
        clearDraft(missionId)
        val effectiveApproval = if (cfg.defaultMode == AgentMode.AUTONOMOUS) ApprovalMode.YOLO else cfg.approvalMode

        val activeWs = workspaceStore.activeWorkspace.value
        val storageTierLabel =
            LocalStoragePaths.describeStorageTier(
                path = activeWs.path,
                privateRootPath = kernelStateDirPathOrNull(),
            )
        val gitSnap = gitSummary.value
        val editorSnap = editorBuffer.value
        val browserSnap = browserController.state.value
        val lastTermLine =
            terminalRuntime
                .getRecentTranscript(12)
                .lineSequence()
                .map { it.replace(Regex("""\u001B\[[0-9;]*[A-Za-z]"""), "").trim() }
                .filter { line ->
                    line.isNotBlank() &&
                        !line.matches(Regex("""^.*[@:~/#$]\s*[#$]\s*$""")) &&
                        !line.matches(Regex("""^[A-Za-z0-9_.-]+/[^\s]*\s+[#$]\s*$"""))
                }
                .lastOrNull()
                .orEmpty()
                .take(180)
        val devSnapshot =
            dev.algospider.agent.kernel.DeveloperContextSnapshot(
                workspaceName = activeWs.name,
                workspaceRootPath = activeWs.path,
                storageTierSummary = storageTierLabel,
                gitBranch = gitSnap?.branch.orEmpty(),
                gitDirtyCount = gitSnap?.changes?.size ?: 0,
                openEditorPath = editorSnap?.relativePath.orEmpty(),
                openEditorDirty = editorSnap?.isDirty == true,
                previewServerUrl = browserSnap.previewServerUrl.orEmpty(),
                recentTerminalHint = lastTermLine,
            )

        kernel.startTurn(
            missionId = missionId,
            promptText = prompt,
            attachments = sentAttachments,
            extraParts = extraParts,
            config =
                AgentRunConfig(
                    providerSetting = provider,
                    model = model,
                    fallbackProviderSetting = fallback?.first,
                    fallbackModel = fallback?.second,
                    fastProviderSetting = fast?.first,
                    fastModel = fast?.second,
                    mode = cfg.defaultMode,
                    autonomyPolicy =
                        if (cfg.defaultMode == AgentMode.AUTONOMOUS) AutonomyPolicy.FULL_AUTO else cfg.autonomyPolicy,
                    enabledGroups = cfg.enabledGroups,
                    thinkingMode = cfg.thinkingMode,
                    approvalModeOverride = effectiveApproval,
                    workspaceRootPath = activeWs.path,
                    enableNextSpeakerCheck = cfg.enableNextSpeakerCheck,
                    enableLoopDetection = cfg.enableLoopDetection,
                    autoCompressThresholdRatio = cfg.autoCompressThresholdRatio,
                    developerSnapshot = devSnapshot,
                ),
        )
    }

    private fun kernelStateDirPathOrNull(): String? = workspaceStore.workspacesRoot.parentFile?.absolutePath

    fun stopActiveMission() {
        kernel.stopMission(_activeMissionId.value)
    }

    fun resolveGate(gateId: String, decision: ApprovalDecision) {
        kernel.submitDecision(gateId, decision)
    }

    fun executeArtifactPlan(artifact: ArtifactRecord) {
        submitPrompt("Execute the approved plan from artifact '${artifact.title}':\n\n${artifact.markdown.take(6000)}")
        _activeDestination.value = StudioDestination.MISSION
    }

    fun openArtifact(artifact: ArtifactRecord, isTablet: Boolean) {
        _selectedArtifact.value = artifact
        if (isTablet) selectDesktopDock(DockPanel.ARTIFACTS) else _activeDestination.value = StudioDestination.ARTIFACTS
    }

    // ── Live Code Editor & Git actions ──────────────────────────────────

    fun openFileInEditor(file: File, switchView: Boolean = true) = workspaceEditor.openFileInEditor(file, switchView)

    fun updateEditorText(newText: String) = workspaceEditor.updateEditorText(newText)

    fun saveEditorBuffer() = workspaceEditor.saveEditorBuffer()

    fun discardEditorChanges() = workspaceEditor.discardEditorChanges()

    fun createNewFile(relativePath: String) = workspaceEditor.createNewFile(relativePath)

    fun initGit() = workspaceEditor.initGit()

    fun commitAll(message: String) = workspaceEditor.commitAll(message)

    fun checkoutBranch(name: String, createIfMissing: Boolean = false) =
        workspaceEditor.checkoutBranch(name, createIfMissing)

    // ── Browser & Terminal Helpers ──────────────────────────────────────

    fun serveAndOpenBrowser(isTablet: Boolean = false) {
        browserController.startOrOpenWorkspacePreview()
        if (isTablet) selectDesktopDock(DockPanel.BROWSER) else _activeDestination.value = StudioDestination.BROWSER
    }

    fun openUrlInBrowser(url: String, isTablet: Boolean = false) {
        browserController.navigateUser(url)
        if (isTablet) selectDesktopDock(DockPanel.BROWSER) else _activeDestination.value = StudioDestination.BROWSER
    }

    fun sendCodeToTerminal(snippet: String) {
        terminalRuntime.writeToActiveSession(snippet.trimEnd() + "\n")
        _activeDestination.value = StudioDestination.TERMINAL
    }

    fun discoverRunnableModules(): List<RunnableModuleTarget> = workspaceEditor.discoverRunnableModules()

    fun runModuleTarget(target: RunnableModuleTarget, isDesktopLayout: Boolean = false) =
        workspaceEditor.runModuleTarget(target, isDesktopLayout)

    fun runActiveEditorFile(isDesktopLayout: Boolean = false) = workspaceEditor.runActiveEditorFile(isDesktopLayout)

    // ── Config, Live Models & MCP Management ────────────────────────────

    fun setThemeMode(mode: StudioThemeMode) = scope.launch { configStore.update { it.copy(themeMode = mode) } }

    fun setThemePalette(palette: StudioThemePalette) =
        scope.launch { configStore.update { it.copy(themePalette = palette) } }

    fun setDefaultSearchEngine(engineKey: String) =
        scope.launch { configStore.update { it.copy(defaultSearchEngine = engineKey.trim()) } }

    fun setSearxngUrl(url: String) = scope.launch { configStore.update { it.copy(searxngUrl = url.trim()) } }

    fun completeSetupGuide() = scope.launch { configStore.update { it.copy(hasCompletedSetupGuide = true) } }

    fun startSetupToolchainInstall(preset: LinuxToolchainPreset, isDesktopLayout: Boolean) {
        _pendingSetupTask.value =
            PendingSetupTerminalTask(label = preset.label, isRunning = true, exitCode = null, returnStepIndex = 3)
        if (isDesktopLayout) {
            selectDesktopDock(DockPanel.TERMINAL)
        } else {
            _activeDestination.value = StudioDestination.TERMINAL
        }
        terminalRuntime.installLinuxDevTools(preset) { exitCode ->
            if (exitCode == 0) {
                _pendingSetupTask.value = null
                if (!isDesktopLayout) {
                    _activeDestination.value = StudioDestination.MISSION
                }
                _returnToSetupGuideStep.value = 3
                _toastBanner.value = "Installed ${preset.label} successfully!"
            } else {
                _pendingSetupTask.value =
                    PendingSetupTerminalTask(
                        label = preset.label,
                        isRunning = false,
                        exitCode = exitCode,
                        returnStepIndex = 3,
                    )
            }
        }
    }

    fun startSetupUbuntuInstall(watchInTerminal: Boolean, isDesktopLayout: Boolean) {
        if (watchInTerminal) {
            _pendingSetupTask.value =
                PendingSetupTerminalTask(
                    label = "Ubuntu 24.04 Linux",
                    isRunning = true,
                    exitCode = null,
                    returnStepIndex = 3,
                )
            if (isDesktopLayout) {
                selectDesktopDock(DockPanel.TERMINAL)
            } else {
                _activeDestination.value = StudioDestination.TERMINAL
            }
        }
        terminalRuntime.installUbuntuSandbox { ready ->
            if (watchInTerminal) {
                if (ready) {
                    _pendingSetupTask.value = null
                    if (!isDesktopLayout) {
                        _activeDestination.value = StudioDestination.MISSION
                    }
                    _returnToSetupGuideStep.value = 3
                    _toastBanner.value = "Ubuntu Linux installed and ready!"
                } else {
                    _pendingSetupTask.value =
                        PendingSetupTerminalTask(
                            label = "Ubuntu 24.04 Linux",
                            isRunning = false,
                            exitCode = 1,
                            returnStepIndex = 3,
                        )
                }
            }
        }
    }

    fun returnToSetupGuideFromTerminal(isDesktopLayout: Boolean) {
        val step = _pendingSetupTask.value?.returnStepIndex ?: 3
        if (_pendingSetupTask.value?.isRunning != true) {
            _pendingSetupTask.value = null
        }
        if (!isDesktopLayout) {
            _activeDestination.value = StudioDestination.MISSION
        }
        _returnToSetupGuideStep.value = step
    }

    fun consumeReturnToSetupGuide() {
        _returnToSetupGuideStep.value = null
    }

    fun dismissPendingSetupTask() {
        _pendingSetupTask.value = null
    }

    fun setMode(mode: AgentMode) {
        if (mode == AgentMode.AUTONOMOUS) {
            kernel.setMissionApprovalMode(_activeMissionId.value, ApprovalMode.YOLO)
        }
        scope.launch {
            configStore.update { cfg ->
                if (mode == AgentMode.AUTONOMOUS) {
                    cfg.copy(
                        defaultMode = mode,
                        autonomyPolicy = AutonomyPolicy.FULL_AUTO,
                        approvalMode = ApprovalMode.YOLO,
                    )
                } else {
                    val nextPolicy =
                        if (cfg.autonomyPolicy == AutonomyPolicy.FULL_AUTO) AutonomyPolicy.AUTO_WORKSPACE
                        else cfg.autonomyPolicy
                    cfg.copy(
                        defaultMode = mode,
                        autonomyPolicy = nextPolicy,
                        approvalMode = nextPolicy.toApprovalMode(mode),
                    )
                }
            }
        }
    }

    fun setPolicy(policy: AutonomyPolicy) =
        scope.launch {
            configStore.update {
                it.copy(autonomyPolicy = policy, approvalMode = policy.toApprovalMode(it.defaultMode))
            }
        }

    fun setApprovalMode(mode: ApprovalMode) {
        kernel.setMissionApprovalMode(_activeMissionId.value, mode)
        val mappedPolicy =
            when (mode) {
                ApprovalMode.YOLO -> AutonomyPolicy.FULL_AUTO
                ApprovalMode.AUTO_EDIT -> AutonomyPolicy.AUTO_WORKSPACE
                ApprovalMode.DEFAULT,
                ApprovalMode.PLAN -> AutonomyPolicy.ASK_MUTATIONS
            }
        scope.launch { configStore.update { it.copy(approvalMode = mode, autonomyPolicy = mappedPolicy) } }
    }

    fun cycleApprovalMode() {
        val all = ApprovalMode.entries
        val cur = config.value.approvalMode
        setApprovalMode(all[(all.indexOf(cur) + 1) % all.size])
    }

    fun compressActiveMission() {
        scope.launch {
            val ok = kernel.compressMissionContext(_activeMissionId.value)
            _toastBanner.value = if (ok) "Compressed & archived older turns." else "History is already compact."
        }
    }

    fun toggleLoopDetection() =
        scope.launch { configStore.update { it.copy(enableLoopDetection = !it.enableLoopDetection) } }

    fun toggleNextSpeakerCheck() =
        scope.launch { configStore.update { it.copy(enableNextSpeakerCheck = !it.enableNextSpeakerCheck) } }

    fun setFastSummarizer(enabled: Boolean, providerId: String? = null, modelId: String? = null) =
        scope.launch {
            configStore.update { cfg ->
                cfg.copy(
                    useFastSummarizerModel = enabled,
                    fastProviderId = providerId ?: cfg.fastProviderId.ifBlank { cfg.activeProviderId },
                    fastModelId = modelId ?: cfg.fastModelId,
                )
            }
        }

    fun rewindMission(promptEntryId: String, mode: RewindMode) {
        val missionId = _activeMissionId.value
        scope.launch {
            val result = kernel.rewindMission(missionId, promptEntryId, mode)
            if (result.prefillPrompt.isNotBlank()) {
                updateDraftText(missionId, result.prefillPrompt)
            }
            refreshWorkspaceData()
            _toastBanner.value = result.summary
        }
    }

    fun forkMission(promptEntryId: String) {
        val missionId = _activeMissionId.value
        scope.launch {
            val forked = kernel.forkMission(missionId, promptEntryId)
            if (forked != null) {
                _activeMissionId.value = forked.id
                _activeDestination.value = StudioDestination.MISSION
                _activeCheckpoints.value = kernel.listCheckpoints(forked.id)
                _toastBanner.value = "Forked mission: ${forked.title}"
            } else {
                _toastBanner.value = "Could not fork at that turn."
            }
        }
    }

    fun restoreCheckpoint(checkpointId: String) {
        val missionId = _activeMissionId.value
        scope.launch {
            val res = kernel.restoreCheckpoint(missionId, checkpointId)
            refreshWorkspaceData()
            _toastBanner.value =
                "Restored checkpoint ${res.label} (${res.restoredFiles.size} restored, ${res.deletedNewFiles.size} deleted)"
        }
    }

    fun attachCheckpoint(cp: CheckpointService.CheckpointEntry) {
        addAttachment(
            ContextAttachment(
                id = "cp:${cp.id}",
                kind = ContextAttachmentKind.CHECKPOINT,
                label = "Checkpoint: ${cp.label.take(24)}",
                refPath = cp.id,
            )
        )
        _activeDestination.value = StudioDestination.MISSION
    }

    fun attachMcpResource(resource: McpDiscoveredResource) {
        addAttachment(
            ContextAttachment(
                id = "mcp:${resource.serverId}:${resource.uri}",
                kind = ContextAttachmentKind.MCP_RESOURCE,
                label = "MCP: ${resource.name.take(22)}",
                refPath = "${resource.serverId}|${resource.uri}",
            )
        )
        _activeDestination.value = StudioDestination.MISSION
    }

    fun insertSlashPromptCommand(command: String) {
        val clean = "/" + command.trimStart('/')
        updateDraftText(_activeMissionId.value, "$clean ")
        _activeDestination.value = StudioDestination.MISSION
    }

    fun commentDiffToPrompt(filePath: String, diffSnippet: String) {
        val missionId = _activeMissionId.value
        val cur = _draftsByMission.value[missionId]?.text.orEmpty()
        val note = buildString {
            if (cur.isNotBlank()) appendLine(cur.trimEnd())
            appendLine("Review changes in `$filePath`:")
            if (diffSnippet.isNotBlank()) {
                appendLine("```diff")
                appendLine(diffSnippet.take(800).trimEnd())
                append("```")
            }
        }
        updateDraftText(missionId, note + "\n")
        addAttachment(ContextAttachment("git:diff", ContextAttachmentKind.CHANGES, "Git Diff"))
        _activeDestination.value = StudioDestination.MISSION
    }

    suspend fun inspectWorktreeDiff(worktreeId: String): GitSummary? =
        kernel.inspectWorktreeDiff(_activeMissionId.value, worktreeId)

    fun mergeWorktree(worktreeId: String) {
        val missionId = _activeMissionId.value
        scope.launch {
            val res = kernel.mergeWorktree(missionId, worktreeId)
            refreshWorkspaceData()
            _toastBanner.value = res.summary
        }
    }

    fun discardWorktree(worktreeId: String) {
        val missionId = _activeMissionId.value
        scope.launch {
            val msg = kernel.discardWorktree(missionId, worktreeId)
            refreshWorkspaceData()
            _toastBanner.value = msg
        }
    }

    fun readHooksJson(): String = kernel.readWorkspaceHooksJson(File(workspaceStore.activeWorkspace.value.path))

    fun saveHooksJson(jsonText: String) = workspaceEditor.saveHooksJson(jsonText)

    fun saveExperienceCard(
        title: String,
        problem: String,
        rootCause: String,
        verifiedSolution: String,
        tagsCsv: String,
    ) = workspaceEditor.saveExperienceCard(title, problem, rootCause, verifiedSolution, tagsCsv)

    fun listSavedPolicies(): List<PolicyRule> = kernel.listSavedPolicies()

    fun removeSavedPolicy(ruleId: String) {
        kernel.removeSavedPolicy(ruleId)
        _toastBanner.value = "Removed saved rule."
    }

    fun readExecutionRules(): String = kernel.readExecutionRules(File(workspaceStore.activeWorkspace.value.path))

    fun saveExecutionRules(rawContent: String): DynamicAgentKernel.ExecutionRulesSaveResult {
        val result = kernel.saveExecutionRules(rawContent, File(workspaceStore.activeWorkspace.value.path))
        if (result.ok) {
            _toastBanner.value = "Saved ${result.ruleCount} native execution rule(s)."
            refreshWorkspaceData()
        }
        return result
    }

    fun testExecutionCommandPolicy(
        command: String,
        rulesDraftOverride: String? = null,
    ): DynamicAgentKernel.ExecutionRuleTestResult =
        kernel.testExecutionCommandPolicy(
            command = command,
            rulesDraftOverride = rulesDraftOverride,
            workspaceRoot = File(workspaceStore.activeWorkspace.value.path),
        )

    fun inspectSkills(): List<SkillDefinition> = kernel.inspectSkills()

    fun inspectSubagents(): List<LocalAgentDefinition> = kernel.inspectSubagents(config.value.approvalMode)

    fun setThinkingMode(thinking: AgentThinkingMode) =
        scope.launch { configStore.update { it.copy(thinkingMode = thinking) } }

    fun toggleToolGroup(group: ToolCapabilityGroup) =
        scope.launch {
            configStore.update { cfg ->
                val next = if (group in cfg.enabledGroups) cfg.enabledGroups - group else cfg.enabledGroups + group
                cfg.copy(enabledGroups = next)
            }
        }

    fun selectModel(providerId: String, modelId: String) = providerCatalog.selectModel(providerId, modelId)

    fun syncOpenCodeCatalog() = providerCatalog.syncOpenCodeCatalog()

    fun applyCatalogProvider(catalogProvider: ModelsDevCatalog.CatalogProvider, apiKey: String = "") =
        providerCatalog.applyCatalogProvider(catalogProvider, apiKey)

    fun upsertProvider(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        providerCatalog.upsertProvider(preset, apiKey, baseUrl, customModelId)

    fun fetchLiveModelsForPreset(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        providerCatalog.fetchLiveModelsForPreset(preset, apiKey, baseUrl, customModelId)

    fun activateKiloKeylessDefault(fetchLiveModels: Boolean = true) =
        providerCatalog.activateKiloKeylessDefault(fetchLiveModels)

    fun fetchLiveModels(providerSetting: ProviderSetting) = providerCatalog.fetchLiveModels(providerSetting)

    fun addMcpServer(name: String, url: String, transport: McpTransportKind) =
        scope.launch {
            if (name.isBlank() || url.isBlank()) return@launch
            val profile =
                McpServerProfile(
                    id = UUID.randomUUID().toString().take(8),
                    name = name.trim(),
                    url = url.trim(),
                    transport = transport,
                )
            configStore.update { it.copy(mcpServers = it.mcpServers + profile) }
        }

    fun removeMcpServer(id: String) =
        scope.launch {
            mcpClient.disconnect(id)
            configStore.update { it.copy(mcpServers = it.mcpServers.filterNot { s -> s.id == id }) }
        }

    fun toggleMcpServer(id: String) =
        scope.launch {
            configStore.update { cfg ->
                cfg.copy(mcpServers = cfg.mcpServers.map { s -> if (s.id == id) s.copy(enabled = !s.enabled) else s })
            }
        }

    fun saveWorkspaceInstructions(content: String) = workspaceEditor.saveWorkspaceInstructions(content)

    fun createSampleSkill(name: String, description: String, body: String) =
        workspaceEditor.createSampleSkill(name, description, body)

    fun clearToastBanner() {
        _toastBanner.value = null
    }

    fun shutdown() {
        scope.cancel()
    }
}
