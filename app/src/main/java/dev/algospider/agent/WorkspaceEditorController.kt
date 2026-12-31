package dev.algospider.agent

import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.SlashAction
import dev.algospider.agent.kernel.context.ExperienceCard
import dev.algospider.agent.terminal.runtime.ModuleRunner
import dev.algospider.agent.terminal.runtime.RunnableModuleTarget
import dev.algospider.agent.terminal.runtime.TerminalPaths
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.EnvironmentPreflight
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.GitSummary
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.ToolchainProbeResult
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceFiles
import dev.algospider.agent.workspace.WorkspaceStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns workspace discovery, live code editor buffer, Git operations, module runner execution, hooks/memory/skill
 * persistence, and offloaded background workspace refreshes on behalf of [StudioCoordinator].
 */
class WorkspaceEditorController(
    private val workspaceStore: WorkspaceStore,
    private val gitEngine: GitEngine,
    private val terminalRuntime: TerminalRuntime,
    private val kernel: DynamicAgentKernel,
    private val scope: CoroutineScope,
    private val onToast: (String) -> Unit,
    private val onNavigateDestination: (StudioDestination) -> Unit,
    private val onSelectDesktopDock: (DockPanel) -> Unit,
    private val onRefreshCheckpoints: (String) -> Unit,
    private val activeMissionIdProvider: () -> String,
) {
    private val _workspaceFiles = MutableStateFlow<List<File>>(emptyList())
    val workspaceFiles: StateFlow<List<File>> = _workspaceFiles.asStateFlow()

    private val _gitSummary = MutableStateFlow<GitSummary?>(null)
    val gitSummary: StateFlow<GitSummary?> = _gitSummary.asStateFlow()

    private val _editorBuffer = MutableStateFlow<CodeEditorBuffer?>(null)
    val editorBuffer: StateFlow<CodeEditorBuffer?> = _editorBuffer.asStateFlow()

    private val _slashActions = MutableStateFlow<List<SlashAction>>(emptyList())
    val slashActions: StateFlow<List<SlashAction>> = _slashActions.asStateFlow()

    private val _discoveredHooks = MutableStateFlow<List<WorkspaceDiscovery.DiscoveredHookEntry>>(emptyList())
    val discoveredHooks: StateFlow<List<WorkspaceDiscovery.DiscoveredHookEntry>> = _discoveredHooks.asStateFlow()

    private val _loadedMemory = MutableStateFlow<List<WorkspaceDiscovery.MemoryFileEntry>>(emptyList())
    val loadedMemory: StateFlow<List<WorkspaceDiscovery.MemoryFileEntry>> = _loadedMemory.asStateFlow()

    private val _experienceCards = MutableStateFlow<List<ExperienceCard>>(emptyList())
    val experienceCards: StateFlow<List<ExperienceCard>> = _experienceCards.asStateFlow()

    private val _preflightProbe = MutableStateFlow<ToolchainProbeResult?>(null)
    val preflightProbe: StateFlow<ToolchainProbeResult?> = _preflightProbe.asStateFlow()

    private val refreshJobLock = Any()
    private var refreshJob: Job? = null

    fun clearEditor() {
        _editorBuffer.value = null
    }

    fun refreshSlashActions() {
        val root = File(workspaceStore.activeWorkspace.value.path)
        _slashActions.value = kernel.inspectSlashActions(root)
    }

    fun refreshWorkspaceData() {
        synchronized(refreshJobLock) {
            refreshJob?.cancel()
            refreshJob =
                scope.launch {
                    val root = File(workspaceStore.activeWorkspace.value.path)
                    val discovered =
                        WorkspaceDiscovery.fuzzySearchFiles(root, "", respectIgnoreFiles = true, maxResults = 600)
                    val files =
                        discovered.ifEmpty {
                            WorkspaceFiles.listFiles(root, recursive = true, maxFiles = 250).filter { it.isFile }
                        }
                    _workspaceFiles.value = files
                    _gitSummary.value = gitEngine.inspectSummary(root.absolutePath)
                    _slashActions.value = kernel.inspectSlashActions(root)
                    _discoveredHooks.value = kernel.inspectHooks(root)
                    _loadedMemory.value = kernel.inspectMemoryEntries(root)
                    _experienceCards.value = kernel.inspectExperienceCards(root)
                    val filesRoot = workspaceStore.workspacesRoot.parentFile
                    val extraBinDirs =
                        if (filesRoot != null) TerminalPaths.resolveGuestPathDirs(filesRoot) else emptyList()
                    val hasSandbox = filesRoot != null && File(filesRoot, "local/sandbox/usr/bin").isDirectory
                    _preflightProbe.value =
                        runCatching {
                                EnvironmentPreflight.probe(
                                    root,
                                    extraBinDirs = extraBinDirs,
                                    includeHostPath = !hasSandbox,
                                )
                            }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrNull()
                    val missionId = activeMissionIdProvider()
                    if (missionId.isNotBlank()) {
                        onRefreshCheckpoints(missionId)
                    }
                    if (_editorBuffer.value == null && files.isNotEmpty()) {
                        val starter = files.firstOrNull { it.name == "index.html" } ?: files.first()
                        openFileInEditorSuspend(starter, switchView = false)
                    }
                }
        }
    }

    fun openFileInEditor(file: File, switchView: Boolean = true) {
        if (switchView) onNavigateDestination(StudioDestination.WORKBENCH)
        scope.launch { openFileInEditorSuspend(file, switchView = false) }
    }

    private suspend fun openFileInEditorSuspend(file: File, switchView: Boolean) {
        val loaded =
            withContext(Dispatchers.IO) {
                if (!file.isFile) return@withContext null
                val root = File(workspaceStore.activeWorkspace.value.path)
                val content = runCatching { file.readText().take(250_000) }.getOrNull() ?: return@withContext null
                CodeEditorBuffer(
                    absolutePath = file.absolutePath,
                    relativePath = PathSafety.relativePath(root, file),
                    savedText = content,
                    draftText = content,
                )
            } ?: return
        _editorBuffer.value = loaded
        if (switchView) onNavigateDestination(StudioDestination.WORKBENCH)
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
            onToast("Saved ${buf.relativePath}")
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
            openFileInEditorSuspend(safe, switchView = true)
        }
    }

    fun initGit() {
        scope.launch {
            onToast(gitEngine.initRepository(workspaceStore.activeWorkspace.value.path))
            refreshWorkspaceData()
        }
    }

    fun commitAll(message: String) {
        scope.launch {
            onToast(
                gitEngine.commit(
                    workspaceStore.activeWorkspace.value.path,
                    message.ifBlank { "Checkpoint from Botix" },
                    all = true,
                )
            )
            refreshWorkspaceData()
        }
    }

    fun checkoutBranch(name: String, createIfMissing: Boolean = false) {
        scope.launch {
            onToast(gitEngine.checkout(workspaceStore.activeWorkspace.value.path, name, createIfMissing))
            refreshWorkspaceData()
        }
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
            onSelectDesktopDock(DockPanel.TERMINAL)
        } else {
            onNavigateDestination(StudioDestination.TERMINAL)
        }
    }

    fun runActiveEditorFile(isDesktopLayout: Boolean = false) {
        val buf = _editorBuffer.value ?: return
        scope.launch {
            val file = File(buf.absolutePath)
            val root = File(workspaceStore.activeWorkspace.value.path)
            if (buf.isDirty) {
                runCatching { file.writeText(buf.draftText) }
                _editorBuffer.value = buf.copy(savedText = buf.draftText)
            }
            val target = ModuleRunner.buildTargetForFile(root, file)
            if (target != null) {
                withContext(Dispatchers.Main) { runModuleTarget(target, isDesktopLayout) }
            } else {
                onToast("Cannot execute ${file.name} directly")
            }
        }
    }

    fun saveHooksJson(jsonText: String) {
        scope.launch {
            val root = File(workspaceStore.activeWorkspace.value.path)
            runCatching {
                    val entries = kernel.saveWorkspaceHooksJson(root, jsonText)
                    _discoveredHooks.value = entries
                    onToast("Saved .agent/hooks.json (${entries.size} hooks)")
                }
                .onFailure { err -> onToast("Invalid hooks JSON: ${err.message}") }
        }
    }

    fun saveExperienceCard(
        title: String,
        problem: String,
        rootCause: String,
        verifiedSolution: String,
        tagsCsv: String,
    ) {
        if (title.isBlank() || verifiedSolution.isBlank()) return
        scope.launch {
            val root = File(workspaceStore.activeWorkspace.value.path)
            val tags = tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            kernel.saveExperienceCard(
                ExperienceCard(
                    title = title.trim(),
                    problem = problem.trim().ifBlank { title.trim() },
                    rootCause = rootCause.trim(),
                    verifiedSolution = verifiedSolution.trim(),
                    tags = tags,
                ),
                workspaceRoot = root,
            )
            _experienceCards.value = kernel.inspectExperienceCards(root)
            onToast("Saved REM Experience Card")
        }
    }

    fun saveWorkspaceInstructions(content: String) {
        scope.launch {
            val root = File(workspaceStore.activeWorkspace.value.path)
            File(root, "AGENTS.md").writeText(content)
            refreshWorkspaceData()
            onToast("Saved AGENTS.md")
        }
    }

    fun createSampleSkill(name: String, description: String, body: String) {
        scope.launch {
            val cleanSlug = slugifySkillName(name)
            val dir = File(workspaceStore.activeWorkspace.value.path, ".agent/skills/$cleanSlug").apply { mkdirs() }
            File(dir, "SKILL.md").writeText(buildSkillMarkdown(cleanSlug, description, body))
            refreshWorkspaceData()
            onToast("Created skill $cleanSlug")
        }
    }

    internal companion object {
        fun slugifySkillName(raw: String): String =
            raw.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').ifEmpty { "custom-skill" }

        fun buildSkillMarkdown(slug: String, description: String, body: String): String =
            """
                ---
                name: $slug
                description: $description
                ---

                $body
            """
                .trimIndent() + "\n"
    }
}
