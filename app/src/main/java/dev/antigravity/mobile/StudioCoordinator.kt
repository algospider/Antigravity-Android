@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.antigravity.mobile

import dev.antigravity.mobile.browser.BrowserSessionController
import dev.antigravity.mobile.config.AndroidPermissionsManager
import dev.antigravity.mobile.config.PermissionStatusSnapshot
import dev.antigravity.mobile.config.ProviderPreset
import dev.antigravity.mobile.config.ProviderPresetKind
import dev.antigravity.mobile.config.StudioConfigState
import dev.antigravity.mobile.config.StudioConfigStore
import dev.antigravity.mobile.config.StudioThemeMode
import dev.antigravity.mobile.kernel.AgentMode
import dev.antigravity.mobile.kernel.AgentRunConfig
import dev.antigravity.mobile.kernel.AgentThinkingMode
import dev.antigravity.mobile.kernel.ApprovalDecision
import dev.antigravity.mobile.kernel.ArtifactRecord
import dev.antigravity.mobile.kernel.AutonomyPolicy
import dev.antigravity.mobile.kernel.ContextAttachment
import dev.antigravity.mobile.kernel.ContextAttachmentKind
import dev.antigravity.mobile.kernel.DynamicAgentKernel
import dev.antigravity.mobile.kernel.MissionRecord
import dev.antigravity.mobile.kernel.MissionRepository
import dev.antigravity.mobile.kernel.NeedsYouGate
import dev.antigravity.mobile.kernel.ToolCapabilityGroup
import dev.antigravity.mobile.kernel.agents.LocalAgentDefinition
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyRule
import dev.antigravity.mobile.kernel.skills.SkillDefinition
import dev.antigravity.mobile.llm.core.ProviderUrlNormalizer
import dev.antigravity.mobile.llm.models.UIMessagePart
import dev.antigravity.mobile.llm.providers.Model
import dev.antigravity.mobile.llm.providers.ModelAbility
import dev.antigravity.mobile.llm.providers.Provider
import dev.antigravity.mobile.llm.providers.ProviderManager
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.mcp.DynamicMcpClient
import dev.antigravity.mobile.mcp.McpServerProfile
import dev.antigravity.mobile.mcp.McpTransportKind
import dev.antigravity.mobile.terminal.runtime.ModuleRunner
import dev.antigravity.mobile.terminal.runtime.RunnableModuleTarget
import dev.antigravity.mobile.terminal.runtime.TerminalRuntime
import dev.antigravity.mobile.workspace.GitEngine
import dev.antigravity.mobile.workspace.GitSummary
import dev.antigravity.mobile.workspace.PathSafety
import dev.antigravity.mobile.workspace.WorkspaceFiles
import dev.antigravity.mobile.workspace.WorkspaceInfo
import dev.antigravity.mobile.workspace.WorkspaceStore
import java.io.File
import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeDestination = MutableStateFlow(StudioDestination.MISSION)
    val activeDestination: StateFlow<StudioDestination> = _activeDestination.asStateFlow()

    private val _desktopDockPanel = MutableStateFlow(DockPanel.CODE_AND_GIT)
    val desktopDockPanel: StateFlow<DockPanel> = _desktopDockPanel.asStateFlow()

    private val _showDesktopDock = MutableStateFlow(true)
    val showDesktopDock: StateFlow<Boolean> = _showDesktopDock.asStateFlow()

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

    private val _workspaceFiles = MutableStateFlow<List<File>>(emptyList())
    val workspaceFiles: StateFlow<List<File>> = _workspaceFiles.asStateFlow()

    private val _gitSummary = MutableStateFlow<GitSummary?>(null)
    val gitSummary: StateFlow<GitSummary?> = _gitSummary.asStateFlow()

    private val _editorBuffer = MutableStateFlow<CodeEditorBuffer?>(null)
    val editorBuffer: StateFlow<CodeEditorBuffer?> = _editorBuffer.asStateFlow()

    private val _selectedArtifact = MutableStateFlow<ArtifactRecord?>(null)
    val selectedArtifact: StateFlow<ArtifactRecord?> = _selectedArtifact.asStateFlow()

    private val _toastBanner = MutableStateFlow<String?>(null)
    val toastBanner: StateFlow<String?> = _toastBanner.asStateFlow()

    private val _modelFetchStatus = MutableStateFlow<String?>(null)
    val modelFetchStatus: StateFlow<String?> = _modelFetchStatus.asStateFlow()

    private val _permissions = MutableStateFlow<PermissionStatusSnapshot?>(null)
    val permissions: StateFlow<PermissionStatusSnapshot?> = _permissions.asStateFlow()

    fun refreshPermissions(context: android.content.Context) {
        _permissions.value = AndroidPermissionsManager.inspect(context)
    }

    val config: StateFlow<StudioConfigState> = configStore.state
    val missions: StateFlow<List<MissionRecord>> = kernel.missions
    val needsYouGates: StateFlow<List<NeedsYouGate>> = kernel.needsYouGates

    init {
        missionRepo.clearAllRunningFlags()
        refreshWorkspaceData()
        scope.launch { configStore.state.collect { cfg -> mcpClient.syncServers(cfg.mcpServers) } }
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

    fun refreshWorkspaceData() {
        scope.launch {
            val root = File(workspaceStore.activeWorkspace.value.path)
            val files = WorkspaceFiles.listFiles(root, recursive = true, maxFiles = 250).filter { it.isFile }
            _workspaceFiles.value = files
            _gitSummary.value = gitEngine.inspectSummary(root.absolutePath)
            if (_editorBuffer.value == null && files.isNotEmpty()) {
                val starter = files.firstOrNull { it.name == "index.html" } ?: files.first()
                openFileInEditor(starter, switchView = false)
            }
        }
    }

    fun switchWorkspace(ws: WorkspaceInfo) {
        workspaceStore.selectWorkspace(ws.id)
        _editorBuffer.value = null
        val mission = missionRepo.getOrCreateDefaultForWorkspace(ws.id, config.value.defaultMode)
        _activeMissionId.value = mission.id
        refreshWorkspaceData()
    }

    fun createWorkspace(name: String, seedWebDemo: Boolean) {
        val created = workspaceStore.createWorkspace(name, seedWebDemo)
        _editorBuffer.value = null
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
                    _editorBuffer.value = null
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
        if (!dir.exists() || !dir.isDirectory) {
            _toastBanner.value = "Directory does not exist or is unreadable: $path"
            return
        }
        val ws = workspaceStore.registerDirectory(dir)
        _editorBuffer.value = null
        _activeMissionId.value =
            missionRepo.createMission(ws.id, title = "Workspace ${ws.name}", mode = config.value.defaultMode).id
        refreshWorkspaceData()
    }

    fun createNewMission() {
        val wsId = workspaceStore.activeWorkspace.value.id
        val created = missionRepo.createMission(wsId, title = "New Mission", mode = config.value.defaultMode)
        _activeMissionId.value = created.id
        _activeDestination.value = StudioDestination.MISSION
    }

    fun selectMission(mission: MissionRecord) {
        if (workspaceStore.activeWorkspace.value.id != mission.workspaceId) {
            val ws = workspaceStore.workspaces.value.firstOrNull { it.id == mission.workspaceId }
            if (ws != null) {
                workspaceStore.selectWorkspace(ws.id)
                _editorBuffer.value = null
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
        addAttachment(ContextAttachment("browser:latest", ContextAttachmentKind.BROWSER, "Browser DOM"))
        _activeDestination.value = StudioDestination.MISSION
    }

    fun attachGitDiff() {
        addAttachment(ContextAttachment("git:diff", ContextAttachmentKind.CHANGES, "Git Diff"))
        _activeDestination.value = StudioDestination.MISSION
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
        val missionId = _activeMissionId.value
        val sentAttachments = _attachments.value
        _attachments.value = emptyList()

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
                    mode = cfg.defaultMode,
                    autonomyPolicy = cfg.autonomyPolicy,
                    enabledGroups = cfg.enabledGroups,
                    thinkingMode = cfg.thinkingMode,
                    approvalModeOverride = cfg.approvalMode,
                    enableNextSpeakerCheck = cfg.enableNextSpeakerCheck,
                    enableLoopDetection = cfg.enableLoopDetection,
                    autoCompressThresholdRatio = cfg.autoCompressThresholdRatio,
                ),
        )
    }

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

    fun openFileInEditor(file: File, switchView: Boolean = true) {
        if (!file.isFile) return
        val root = File(workspaceStore.activeWorkspace.value.path)
        val content = runCatching { file.readText().take(250_000) }.getOrNull() ?: return
        _editorBuffer.value =
            CodeEditorBuffer(
                absolutePath = file.absolutePath,
                relativePath = PathSafety.relativePath(root, file),
                savedText = content,
                draftText = content,
            )
        if (switchView) _activeDestination.value = StudioDestination.WORKBENCH
    }

    fun updateEditorText(newText: String) {
        _editorBuffer.value = _editorBuffer.value?.copy(draftText = newText)
    }

    fun saveEditorBuffer() {
        val buf = _editorBuffer.value ?: return
        scope.launch {
            runCatching { File(buf.absolutePath).writeText(buf.draftText) }
            _editorBuffer.value = buf.copy(savedText = buf.draftText)
            refreshWorkspaceData()
            _toastBanner.value = "Saved ${buf.relativePath}"
        }
    }

    fun discardEditorChanges() {
        _editorBuffer.value = _editorBuffer.value?.let { it.copy(draftText = it.savedText) }
    }

    fun createNewFile(relativePath: String) {
        val root = File(workspaceStore.activeWorkspace.value.path)
        val safe = PathSafety.resolveSafePath(root, relativePath) ?: return
        scope.launch {
            safe.parentFile?.mkdirs()
            if (!safe.exists()) safe.writeText("")
            refreshWorkspaceData()
            openFileInEditor(safe, switchView = true)
        }
    }

    fun initGit() {
        scope.launch {
            _toastBanner.value = gitEngine.initRepository(workspaceStore.activeWorkspace.value.path)
            refreshWorkspaceData()
        }
    }

    fun commitAll(message: String) {
        scope.launch {
            _toastBanner.value =
                gitEngine.commit(
                    workspaceStore.activeWorkspace.value.path,
                    message.ifBlank { "Checkpoint from Antigravity" },
                    all = true,
                )
            refreshWorkspaceData()
        }
    }

    fun checkoutBranch(name: String, createIfMissing: Boolean = false) {
        scope.launch {
            _toastBanner.value = gitEngine.checkout(workspaceStore.activeWorkspace.value.path, name, createIfMissing)
            refreshWorkspaceData()
        }
    }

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

    fun discoverRunnableModules(): List<RunnableModuleTarget> {
        val root = File(workspaceStore.activeWorkspace.value.path)
        val openFile = _editorBuffer.value?.absolutePath?.let(::File)?.takeIf { it.isFile }
        return ModuleRunner.discoverTargets(root, openFile)
    }

    fun runModuleTarget(target: RunnableModuleTarget, isDesktopLayout: Boolean = false) {
        terminalRuntime.runInInteractiveTab(
            command = target.command,
            title = target.title.take(24),
            workDir = target.workingDir,
            preferUbuntu = target.prefersUbuntuProot,
        )
        if (isDesktopLayout) {
            selectDesktopDock(DockPanel.TERMINAL)
        } else {
            _activeDestination.value = StudioDestination.TERMINAL
        }
    }

    fun runActiveEditorFile(isDesktopLayout: Boolean = false) {
        val buf = _editorBuffer.value ?: return
        val file = File(buf.absolutePath)
        val root = File(workspaceStore.activeWorkspace.value.path)
        if (buf.isDirty) {
            runCatching { file.writeText(buf.draftText) }
            _editorBuffer.value = buf.copy(savedText = buf.draftText)
        }
        val target = ModuleRunner.buildTargetForFile(root, file)
        if (target != null) {
            runModuleTarget(target, isDesktopLayout)
        } else {
            _toastBanner.value = "Cannot execute ${file.name} directly"
        }
    }

    // ── Config, Live Models & MCP Management ────────────────────────────

    fun setThemeMode(mode: StudioThemeMode) = scope.launch { configStore.update { it.copy(themeMode = mode) } }

    fun setMode(mode: AgentMode) = scope.launch { configStore.update { it.copy(defaultMode = mode) } }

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

    fun listSavedPolicies(): List<PolicyRule> = kernel.listSavedPolicies()

    fun removeSavedPolicy(ruleId: String) {
        kernel.removeSavedPolicy(ruleId)
        _toastBanner.value = "Removed saved rule."
    }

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

    fun selectModel(providerId: String, modelId: String) =
        scope.launch { configStore.update { it.copy(activeProviderId = providerId, activeModelId = modelId) } }

    private fun normalizeBaseUrl(kind: ProviderPresetKind, rawUrl: String): String =
        when (kind) {
            ProviderPresetKind.GOOGLE -> ProviderUrlNormalizer.normalizeGoogleBaseUrl(rawUrl)
            ProviderPresetKind.CLAUDE -> ProviderUrlNormalizer.normalizeClaudeBaseUrl(rawUrl)
            ProviderPresetKind.OPENAI_COMPAT -> ProviderUrlNormalizer.normalizeOpenAiBaseUrl(rawUrl)
        }

    private fun normalizeProviderSetting(provider: ProviderSetting): ProviderSetting =
        when (provider) {
            is ProviderSetting.OpenAI ->
                provider.copy(baseUrl = ProviderUrlNormalizer.normalizeOpenAiBaseUrl(provider.baseUrl))
            is ProviderSetting.Claude ->
                provider.copy(baseUrl = ProviderUrlNormalizer.normalizeClaudeBaseUrl(provider.baseUrl))
            is ProviderSetting.Google ->
                provider.copy(baseUrl = ProviderUrlNormalizer.normalizeGoogleBaseUrl(provider.baseUrl))
        }

    private fun buildOrUpdatePresetProvider(
        existing: ProviderSetting?,
        preset: ProviderPreset,
        cleanKey: String,
        cleanUrl: String,
        cleanModel: String,
    ): ProviderSetting {
        val provId = existing?.id ?: Uuid.random()
        val preserved = existing?.models.orEmpty().filter { it.modelId != cleanModel }
        val defaults =
            preset.sampleModels
                .filter { id -> id != cleanModel && preserved.none { it.modelId == id } }
                .map {
                    Model(modelId = it, displayName = it, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
                }
        val models =
            listOf(
                Model(
                    modelId = cleanModel,
                    displayName = cleanModel,
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                )
            ) + preserved + defaults
        return when (preset.kind) {
            ProviderPresetKind.GOOGLE ->
                ProviderSetting.Google(
                    id = provId,
                    name = preset.displayName,
                    apiKey = cleanKey,
                    baseUrl = cleanUrl,
                    enabled = true,
                    models = models,
                )
            ProviderPresetKind.CLAUDE ->
                ProviderSetting.Claude(
                    id = provId,
                    name = preset.displayName,
                    apiKey = cleanKey,
                    baseUrl = cleanUrl,
                    enabled = true,
                    models = models,
                )
            ProviderPresetKind.OPENAI_COMPAT ->
                ProviderSetting.OpenAI(
                    id = provId,
                    name = preset.displayName,
                    apiKey = cleanKey,
                    baseUrl = cleanUrl,
                    enabled = true,
                    models = models,
                )
        }
    }

    fun upsertProvider(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        scope.launch {
            val cleanModel = customModelId.trim().ifEmpty { preset.sampleModels.first() }
            val cleanUrl = normalizeBaseUrl(preset.kind, baseUrl.trim().ifEmpty { preset.defaultBaseUrl })
            val cleanKey = apiKey.trim()
            configStore.update { cfg ->
                val existing = cfg.providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
                val updatedProv = buildOrUpdatePresetProvider(existing, preset, cleanKey, cleanUrl, cleanModel)
                val others = cfg.providers.filterNot { it.id == updatedProv.id }
                cfg.copy(
                    providers = listOf(updatedProv) + others,
                    activeProviderId = updatedProv.id.toString(),
                    activeModelId = cleanModel,
                )
            }
            _toastBanner.value = "Saved ${preset.displayName} ($cleanModel)"
        }

    fun fetchLiveModelsForPreset(preset: ProviderPreset, apiKey: String, baseUrl: String, customModelId: String) =
        scope.launch {
            val cleanModel = customModelId.trim().ifEmpty { preset.sampleModels.first() }
            val cleanUrl = normalizeBaseUrl(preset.kind, baseUrl.trim().ifEmpty { preset.defaultBaseUrl })
            val cleanKey = apiKey.trim()
            var savedProv: ProviderSetting? = null
            configStore.update { cfg ->
                val existing = cfg.providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
                val updatedProv = buildOrUpdatePresetProvider(existing, preset, cleanKey, cleanUrl, cleanModel)
                savedProv = updatedProv
                val others = cfg.providers.filterNot { it.id == updatedProv.id }
                cfg.copy(
                    providers = listOf(updatedProv) + others,
                    activeProviderId = updatedProv.id.toString(),
                    activeModelId = cleanModel,
                )
            }
            savedProv?.let { fetchLiveModelsInternal(it) }
        }

    fun fetchLiveModels(providerSetting: ProviderSetting) {
        scope.launch { fetchLiveModelsInternal(providerSetting) }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun fetchLiveModelsInternal(providerSetting: ProviderSetting) {
        val normalizedSetting = normalizeProviderSetting(providerSetting)
        _modelFetchStatus.value = "Fetching models from ${normalizedSetting.name}…"
        val provider = providerManager.getProviderByType(normalizedSetting) as Provider<ProviderSetting>
        runCatching { provider.listModels(normalizedSetting) }
            .onSuccess { fetched ->
                if (fetched.isEmpty()) {
                    _modelFetchStatus.value = "${normalizedSetting.name} returned 0 models."
                } else {
                    configStore.update { cfg ->
                        val updated =
                            cfg.providers.map { p ->
                                if (p.id == normalizedSetting.id) {
                                    normalizedSetting.copyProvider(models = fetched)
                                } else {
                                    p
                                }
                            }
                        val isActiveProvider = cfg.activeProviderId == normalizedSetting.id.toString()
                        val nextActiveModel =
                            if (isActiveProvider && cfg.activeModelId.isBlank()) {
                                fetched.first().modelId
                            } else {
                                cfg.activeModelId
                            }
                        cfg.copy(providers = updated, activeModelId = nextActiveModel)
                    }
                    _modelFetchStatus.value = "Loaded ${fetched.size} live models from ${normalizedSetting.name}"
                }
            }
            .onFailure { err ->
                val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                _modelFetchStatus.value = "Fetch failed: $detail"
            }
    }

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

    fun saveWorkspaceInstructions(content: String) {
        scope.launch {
            val root = File(workspaceStore.activeWorkspace.value.path)
            File(root, "AGENTS.md").writeText(content)
            refreshWorkspaceData()
            _toastBanner.value = "Saved AGENTS.md"
        }
    }

    fun createSampleSkill(name: String, description: String, body: String) {
        scope.launch {
            val cleanSlug = name.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').ifEmpty { "custom-skill" }
            val dir = File(workspaceStore.activeWorkspace.value.path, ".agent/skills/$cleanSlug").apply { mkdirs() }
            val md =
                """
                ---
                name: $cleanSlug
                description: $description
                ---

                $body
            """
                    .trimIndent() + "\n"
            File(dir, "SKILL.md").writeText(md)
            refreshWorkspaceData()
            _toastBanner.value = "Created skill $cleanSlug"
        }
    }

    fun clearToastBanner() {
        _toastBanner.value = null
    }
}
