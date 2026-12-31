package dev.algospider.agent.terminal.runtime

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.LinkProperties
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import dev.algospider.agent.terminal.pty.JNI
import dev.algospider.agent.terminal.pty.TerminalColors
import dev.algospider.agent.terminal.pty.TerminalEmulator
import dev.algospider.agent.terminal.pty.TerminalSession
import dev.algospider.agent.terminal.pty.TerminalSessionClient
import dev.algospider.agent.terminal.view.TerminalView
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

data class ShellResult(val output: String, val error: String, val exitCode: Int, val timedOut: Boolean)

data class ShellDiagnosticEntry(
    val id: String,
    val timestampMs: Long,
    val runtimePath: String,
    val workDir: String,
    val command: String,
    val exitCode: Int,
    val timedOut: Boolean,
    val durationMs: Long,
    val errorSummary: String,
    val outputPreview: String,
) {
    val failed: Boolean
        get() = timedOut || exitCode != 0
}

fun interface ShellExecutor {
    suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult
}

data class TerminalTabInfo(
    val id: String,
    val title: String,
    val mode: ShellMode,
    val workDir: String,
    val isRunning: Boolean = true,
    val exitCode: Int? = null,
    val ptsDevice: String? = null,
)

data class BackgroundServerInfo(
    val id: String,
    val name: String,
    val command: String,
    val workDir: String,
    val isAlive: Boolean = true,
    val detectedUrls: List<String> = emptyList(),
    val logTail: String = "",
)

data class TranscriptSearchMatch(val externalRow: Int, val previewLine: String)

class TerminalRuntime(context: Context, httpClient: OkHttpClient, private val activeWorkspaceProvider: () -> File) :
    ShellExecutor {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installer = RootfsInstaller(appContext, httpClient)
    private val dnsSync = GuestNetworkDnsSync(appContext, scope)
    private val shims = GuestToolchainShims(appContext) { dnsSync.syncNow() }
    private val commandBuilder = ProotCommandBuilder(appContext, installer, shims) { hasStorageAccess() }
    private val sessionManager = TerminalSessionManager()
    private val initialTabRequested = AtomicBoolean(false)

    private val warmWorkers by lazy {
        WarmWorkerPool(
            workerPoolRoot = TerminalPaths.workerDir(appContext),
            privateDir = appContext.filesDir?.parentFile,
        ) { workDir, guestCommandArgs ->
            commandBuilder.buildProotRsProcessBuilder(workDir, guestCommandArgs, nonInteractive = true)
        }
    }

    private val backgroundProcesses = ConcurrentHashMap<String, Process>()
    private val transcriptBuffer = ArrayDeque<String>()
    private val transcriptLock = Any()
    private val maxTranscriptLines = 450

    val tabs: StateFlow<List<TerminalTabInfo>> = sessionManager.tabs
    val activeTabId: StateFlow<String?> = sessionManager.activeTabId
    val screenRevision: StateFlow<Int> = sessionManager.screenRevision

    private val _preferredMode =
        MutableStateFlow(if (TerminalPaths.isSandboxReady(appContext)) ShellMode.UBUNTU_PROOT else ShellMode.HOST_SH)
    val preferredMode: StateFlow<ShellMode> = _preferredMode.asStateFlow()

    private val _sandboxStatus =
        MutableStateFlow(
            if (TerminalPaths.isSandboxReady(appContext)) SandboxStatus.READY else SandboxStatus.NOT_INSTALLED
        )
    val sandboxStatus: StateFlow<SandboxStatus> = _sandboxStatus.asStateFlow()

    private val _sandboxStatusMessage = MutableStateFlow<String?>(null)
    val sandboxStatusMessage: StateFlow<String?> = _sandboxStatusMessage.asStateFlow()

    private val _detectedUrls = MutableStateFlow<List<String>>(emptyList())
    val detectedUrls: StateFlow<List<String>> = _detectedUrls.asStateFlow()

    private val _backgroundServers = MutableStateFlow<List<BackgroundServerInfo>>(emptyList())
    val backgroundServers: StateFlow<List<BackgroundServerInfo>> = _backgroundServers.asStateFlow()

    private val _backendSummary = MutableStateFlow(computeBackendSummary(allowBlockingProbe = false))
    val backendSummary: StateFlow<String> = _backendSummary.asStateFlow()

    private val _installedToolchains = MutableStateFlow<Set<LinuxToolchainPreset>>(emptySet())
    val installedToolchains: StateFlow<Set<LinuxToolchainPreset>> = _installedToolchains.asStateFlow()

    private val _shellDiagnostics = MutableStateFlow<List<ShellDiagnosticEntry>>(emptyList())
    val shellDiagnostics: StateFlow<List<ShellDiagnosticEntry>> = _shellDiagnostics.asStateFlow()

    private val _storageAccessGranted = MutableStateFlow(false)
    val storageAccessGranted: StateFlow<Boolean> = _storageAccessGranted.asStateFlow()

    private val _lastFailureDiagnosis = MutableStateFlow<TerminalFailureDiagnosis?>(null)
    val lastFailureDiagnosis: StateFlow<TerminalFailureDiagnosis?> = _lastFailureDiagnosis.asStateFlow()

    @Volatile private var pendingSandboxInstallCallback: ((Boolean) -> Unit)? = null
    @Volatile private var lastObservedStorageAccess: Boolean = false
    @Volatile var onBackgroundProcessEvent: ((String) -> Unit)? = null
    @Volatile private var lastInspectMs = 0L

    init {
        scope.launch {
            val access = hasStorageAccess()
            lastObservedStorageAccess = access
            _storageAccessGranted.value = access
            runCatching { installer.probeProotSupport() }
            runCatching { installer.stageAssets() }
            runCatching { shims.ensurePrepared() }
            _backendSummary.value = computeBackendSummary(allowBlockingProbe = true)
            _installedToolchains.value = shims.scanInstalledToolchains()
            dnsSync.syncNow()
            HeadTailOutputBuffer.cleanupOldCaptures(captureDir())
        }
        dnsSync.register()
    }

    private val sessionClient =
        object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {
                if (sessionManager.getActiveSession() === changedSession) {
                    sessionManager.getAttachedView()?.onScreenUpdated()
                }
                val entry = sessionManager.findBySession(changedSession)
                if (entry != null) {
                    val pts = runCatching { changedSession.getPtsDeviceName() }.getOrNull()
                    if (!pts.isNullOrBlank()) {
                        sessionManager.updatePtsIfMissing(entry.key, pts)
                    }
                }
                sessionManager.bumpScreenRevision()
                inspectSessionTranscript(changedSession)
            }

            override fun onTitleChanged(changedSession: TerminalSession) {
                val newTitle = changedSession.title?.trim().orEmpty()
                if (newTitle.isNotEmpty()) {
                    val entry = sessionManager.findBySession(changedSession) ?: return
                    sessionManager.renameTab(entry.key, newTitle)
                }
            }

            override fun onSessionFinished(finishedSession: TerminalSession) {
                val entry = sessionManager.findBySession(finishedSession)
                val wasSetup = finishedSession.mSessionName == SETUP_SESSION_NAME
                val code = finishedSession.exitStatus
                if (entry != null) {
                    val tabInfo = tabs.value.firstOrNull { it.id == entry.key }
                    val tabTitle = tabInfo?.title ?: finishedSession.title ?: "Shell"
                    sessionManager.markFinished(entry.key, code)
                    if (!wasSetup && code != 0) {
                        scope.launch(Dispatchers.Default) {
                            val tailText =
                                runCatching {
                                        val emu = finishedSession.emulator
                                        if (emu != null) {
                                            synchronized(emu) { emu.screen.getTranscriptTextWithoutJoinedLines() }
                                        } else {
                                            ""
                                        }
                                    }
                                    .getOrDefault("")
                                    .takeLast(1800)
                            val diag =
                                TerminalStoragePolicy.diagnoseFailure(
                                    outputText = tailText,
                                    errorText = "",
                                    workDirPath = tabInfo?.workDir,
                                    hasFullStorage = hasStorageAccess(),
                                    exitCode = code,
                                    timedOut = false,
                                    privateRootPath = appContext.filesDir?.parentFile?.absolutePath,
                                )
                            if (diag != null) {
                                _lastFailureDiagnosis.value = diag
                                onBackgroundProcessEvent?.invoke("Shell '$tabTitle': ${diag.title}. ${diag.actionHint}")
                            } else {
                                onBackgroundProcessEvent?.invoke("Background shell '$tabTitle' exited with code $code.")
                            }
                        }
                    }
                }
                if (wasSetup) {
                    val ready = TerminalPaths.isSandboxReady(appContext)
                    if (ready) {
                        finalizeSandboxReady()
                    } else {
                        _sandboxStatus.value = SandboxStatus.FAILED
                        _sandboxStatusMessage.value = "Linux sandbox setup did not complete. Host shell remains ready."
                        dispatchPendingSetupCallback(false)
                    }
                }
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Botix Terminal", text))
            }

            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                pasteFromClipboard()
            }

            override fun onBell(session: TerminalSession) {}

            override fun onColorsChanged(session: TerminalSession) {}

            override fun onTerminalCursorStateChange(state: Boolean) {}

            override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}

            override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK

            override fun logError(tag: String, message: String) {
                Log.e(tag, message)
            }

            override fun logWarn(tag: String, message: String) {
                Log.w(tag, message)
            }

            override fun logInfo(tag: String, message: String) {
                Log.i(tag, message)
            }

            override fun logDebug(tag: String, message: String) {
                Log.d(tag, message)
            }

            override fun logVerbose(tag: String, message: String) {
                Log.v(tag, message)
            }

            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
                Log.e(tag, message, e)
            }

            override fun logStackTrace(tag: String, e: Exception) {
                Log.e(tag, "error", e)
            }
        }

    fun bindService(binder: TerminalSessionService.LocalBinder?) = sessionManager.bindService(binder)

    fun updateServiceActiveMissions(count: Int, summary: String? = null) =
        sessionManager.updateActiveMissions(count, summary)

    fun formatShellDiagnosticsReport(onlyFailures: Boolean = false, limit: Int = 25): String {
        val entries =
            _shellDiagnostics.value
                .let { list -> if (onlyFailures) list.filter { it.failed } else list }
                .takeLast(limit)
        if (entries.isEmpty()) {
            val workerErr = warmWorkers.lastBootError
            return buildString {
                append(
                    if (onlyFailures) "No failed shell commands recorded in this session."
                    else "No shell commands executed yet."
                )
                if (!workerErr.isNullOrBlank()) {
                    append("\nWarm worker note: ").append(workerErr)
                }
            }
        }
        return buildString {
                entries.reversed().forEach { e ->
                    val ts = TIME_FORMATTER.format(Instant.ofEpochMilli(e.timestampMs).atZone(ZoneId.systemDefault()))
                    val status =
                        when {
                            e.timedOut -> "TIMEOUT"
                            e.exitCode == 0 -> "OK"
                            else -> "EXIT ${e.exitCode}"
                        }
                    appendLine("[$ts] [$status] (${e.runtimePath}, ${e.durationMs}ms) cwd=${e.workDir}")
                    appendLine("  $ ${e.command}")
                    if (e.errorSummary.isNotBlank()) appendLine("  err: ${e.errorSummary}")
                    if (e.failed && e.outputPreview.isNotBlank()) appendLine("  out: ${e.outputPreview}")
                }
            }
            .trimEnd()
    }

    fun clearShellDiagnostics() {
        _shellDiagnostics.value = emptyList()
        runCatching { File(TerminalPaths.localDir(appContext), "shell-diagnostics.log").delete() }
    }

    private fun recordShellDiagnostic(entry: ShellDiagnosticEntry) {
        val sanitized =
            entry.copy(
                command = EnvironmentSanitizer.redactSecrets(entry.command),
                errorSummary = EnvironmentSanitizer.redactSecrets(entry.errorSummary),
                outputPreview = EnvironmentSanitizer.redactSecrets(entry.outputPreview),
            )
        _shellDiagnostics.update { current -> (current + sanitized).takeLast(60) }
        runCatching {
            val logFile = File(TerminalPaths.localDir(appContext), "shell-diagnostics.log")
            val ts =
                LOG_TIME_FORMATTER.format(Instant.ofEpochMilli(sanitized.timestampMs).atZone(ZoneId.systemDefault()))
            val line =
                "[$ts] rc=${sanitized.exitCode} timedOut=${sanitized.timedOut} mode=${sanitized.runtimePath} " +
                    "${sanitized.durationMs}ms cwd=${sanitized.workDir} cmd=${sanitized.command.replace('\n', ' ')} " +
                    "err=${sanitized.errorSummary.replace('\n', ' ')}\n"
            logFile.appendText(line)
        }
    }

    fun attachTerminalView(view: TerminalView) {
        sessionManager.attachView(view)
        val existing = sessionManager.getActiveSession()
        if (existing != null) {
            if (view.mTermSession !== existing) {
                view.attachSession(existing)
            }
            return
        }
        // Prepare PRoot/rootfs assets & probes off Main thread before creating the initial interactive tab.
        if (initialTabRequested.compareAndSet(false, true)) {
            scope.launch {
                installer.stageAssets()
                if (_preferredMode.value == ShellMode.UBUNTU_PROOT) shims.ensurePrepared()
                withContext(Dispatchers.Main) {
                    if (sessionManager.getActiveSession() == null) {
                        createTab(mode = _preferredMode.value)
                    }
                    initialTabRequested.set(false)
                }
            }
        }
    }

    fun focusAndShowKeyboard(restartInput: Boolean = false) {
        val view = sessionManager.getAttachedView() ?: return
        view.post {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocusFromTouch()
            view.requestFocus()
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (restartInput || !imm.isActive(view)) imm.restartInput(view)
            imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun toggleSoftKeyboard() {
        val view = sessionManager.getAttachedView() ?: return
        view.post {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocusFromTouch()
            view.requestFocus()
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (!imm.isActive(view)) imm.restartInput(view)
            @Suppress("DEPRECATION") imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    fun getOrCreateActiveSession(): TerminalSession? =
        sessionManager.getActiveSession() ?: createTab(mode = _preferredMode.value)

    fun createTab(
        mode: ShellMode = _preferredMode.value,
        customTitle: String? = null,
        workDirOverride: File? = null,
        startupCommand: String? = null,
    ): TerminalSession {
        val resolvedMode =
            if (mode == ShellMode.UBUNTU_PROOT && !TerminalPaths.isSandboxReady(appContext)) ShellMode.HOST_SH else mode
        val requestedWorkDir = workDirOverride ?: activeWorkspaceProvider()
        val workDirReadable =
            runCatching {
                    if (!requestedWorkDir.exists()) requestedWorkDir.mkdirs()
                    requestedWorkDir.exists() && requestedWorkDir.isDirectory && requestedWorkDir.canRead()
                }
                .getOrDefault(false)
        val workDir =
            if (workDirReadable) {
                requestedWorkDir
            } else {
                TerminalStoragePolicy.diagnoseFailure(
                        outputText = "",
                        errorText = "Permission denied accessing ${requestedWorkDir.absolutePath}",
                        workDirPath = requestedWorkDir.absolutePath,
                        hasFullStorage = hasStorageAccess(),
                        exitCode = 13,
                        privateRootPath = appContext.filesDir?.parentFile?.absolutePath,
                    )
                    ?.let { _lastFailureDiagnosis.value = it }
                TerminalPaths.homeDir(appContext).apply { mkdirs() }
            }
        val id = UUID.randomUUID().toString()
        val index = sessionManager.sessionCount() + 1
        val title = customTitle ?: if (resolvedMode == ShellMode.UBUNTU_PROOT) "ubuntu #$index" else "sh #$index"

        installer.stageAssets()
        if (resolvedMode == ShellMode.UBUNTU_PROOT) shims.ensurePrepared()
        val env = commandBuilder.buildSessionEnv(workDir, resolvedMode, startupCommand)
        val (shellExe, shellArgs) =
            if (resolvedMode == ShellMode.UBUNTU_PROOT) {
                "/system/bin/sh" to
                    arrayOf("/system/bin/sh", File(TerminalPaths.binDir(appContext), "sandbox").absolutePath)
            } else if (!startupCommand.isNullOrBlank()) {
                "/system/bin/sh" to arrayOf("/system/bin/sh", "-c", "$startupCommand; exec /system/bin/sh -i")
            } else {
                "/system/bin/sh" to arrayOf("/system/bin/sh")
            }

        val session =
            TerminalSession(shellExe, workDir.absolutePath, shellArgs, env, 10_000, sessionClient).apply {
                mSessionName = title
            }
        sessionManager.register(id, title, resolvedMode, workDir.absolutePath, session)
        return session
    }

    fun runInInteractiveTab(
        command: String,
        title: String = command.trim().take(24),
        workDir: File = activeWorkspaceProvider(),
        preferUbuntu: Boolean = true,
        onCommandCompleted: ((Int) -> Unit)? = null,
    ): TerminalSession {
        val targetMode =
            if (preferUbuntu && TerminalPaths.isSandboxReady(appContext)) ShellMode.UBUNTU_PROOT
            else _preferredMode.value
        val activeTab = tabs.value.firstOrNull { it.id == activeTabId.value }
        if (activeTab != null && !activeTab.isRunning) {
            closeTab(activeTab.id)
        }
        val interactiveTail =
            if (targetMode == ShellMode.UBUNTU_PROOT) "exec /bin/bash --rcfile \"\$LOCAL/bin/init\" -i"
            else "exec /system/bin/sh -i"
        val sentinelFile =
            if (onCommandCompleted != null) {
                File(
                        TerminalPaths.tmpDir(appContext).apply { mkdirs() },
                        "ag_done_${UUID.randomUUID().toString().take(8)}.rc",
                    )
                    .also { runCatching { it.delete() } }
            } else null
        val startupCmd =
            if (sentinelFile != null) {
                val p = sentinelFile.absolutePath.replace("'", "'\"'\"'")
                "$command; __rc=\$?; printf '%s\\n' \"\$__rc\" > '$p'; echo; echo \"[Done exit=\$__rc]\"; $interactiveTail"
            } else {
                "$command; __rc=\$?; echo; echo \"[Done exit=\$__rc]\"; $interactiveTail"
            }
        val session =
            createTab(mode = targetMode, customTitle = title, workDirOverride = workDir, startupCommand = startupCmd)
        if (sentinelFile != null && onCommandCompleted != null) {
            scope.launch {
                val maxPolls = 1800 * 4
                var exitCode: Int? = null
                for (i in 0 until maxPolls) {
                    if (sentinelFile.isFile) {
                        val raw = runCatching { sentinelFile.readText().trim() }.getOrNull()
                        if (!raw.isNullOrEmpty()) {
                            exitCode = raw.toIntOrNull() ?: 0
                            break
                        }
                    }
                    if (!session.isRunning && i > 8) {
                        exitCode = session.exitStatus
                        break
                    }
                    delay(250)
                }
                runCatching { sentinelFile.delete() }
                _installedToolchains.value = shims.scanInstalledToolchains()
                val resolvedCode = exitCode ?: -1
                withContext(Dispatchers.Main) { onCommandCompleted(resolvedCode) }
            }
        }
        return session
    }

    fun restartTab(tabId: String) {
        val tab = tabs.value.firstOrNull { it.id == tabId } ?: return
        val dir = File(tab.workDir)
        closeTab(tabId)
        createTab(mode = tab.mode, customTitle = tab.title, workDirOverride = dir)
    }

    fun renameTab(tabId: String, newTitle: String) = sessionManager.renameTab(tabId, newTitle)

    fun sendInterruptToActiveTab() {
        val active = sessionManager.getActiveSession() ?: return
        if (active.isRunning) {
            active.sendSignal(OsConstants.SIGINT)
            active.write(byteArrayOf(3), 0, 1)
        }
    }

    fun clearActiveSessionScreen() {
        sessionManager.getActiveSession()?.write(byteArrayOf(12), 0, 1)
    }

    fun scrollActiveToBottom() {
        sessionManager.getAttachedView()?.scrollToBottom()
    }

    fun copyActiveSelectionOrVisible(): Boolean {
        val selected = sessionManager.getAttachedView()?.selectedText?.takeIf { it.isNotEmpty() }
        val text = selected ?: getRecentTranscript(lines = 120)
        return if (text.isBlank()) false else copyText(text)
    }

    fun copyText(text: String): Boolean {
        if (text.isBlank()) return false
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Botix Terminal", text))
        return true
    }

    fun pasteFromClipboard(): Boolean {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        if (clip.isBlank()) return false
        val view = sessionManager.getAttachedView()
        if (view?.mEmulator != null) view.mEmulator.paste(clip) else writeToActiveSession(clip)
        return true
    }

    fun searchTranscript(query: String): List<TranscriptSearchMatch> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val emu = sessionManager.getActiveSession()?.emulator ?: return emptyList()
        val screen = emu.screen
        val top = -screen.activeTranscriptRows
        val bottom = emu.mRows - 1
        val matches = mutableListOf<TranscriptSearchMatch>()
        synchronized(emu) {
            for (row in top..bottom) {
                val lineText = screen.getSelectedText(0, row, emu.mColumns - 1, row, false, false).trimEnd()
                if (lineText.contains(cleanQuery, ignoreCase = true)) {
                    matches += TranscriptSearchMatch(row, lineText)
                }
            }
        }
        return matches
    }

    fun jumpToTranscriptRow(externalRow: Int) {
        sessionManager.getAttachedView()?.scrollToTranscriptLine(externalRow)
    }

    fun installUbuntuSandbox(onSetupCompleted: ((Boolean) -> Unit)? = null) {
        if (onSetupCompleted != null) pendingSandboxInstallCallback = onSetupCompleted
        if (
            _sandboxStatus.value == SandboxStatus.DOWNLOADING_HELPERS ||
                _sandboxStatus.value == SandboxStatus.EXTRACTING_ROOTFS
        ) {
            return
        }
        _sandboxStatus.value = SandboxStatus.DOWNLOADING_HELPERS
        _sandboxStatusMessage.value = "Checking PRoot engine..."
        scope.launch {
            runCatching { installer.downloadHelpers { msg -> _sandboxStatusMessage.value = msg } }
                .onSuccess {
                    withContext(Dispatchers.Main) {
                        _sandboxStatus.value = SandboxStatus.EXTRACTING_ROOTFS
                        _sandboxStatusMessage.value =
                            "Downloading & unpacking Ubuntu rootfs (${computeProotLabel()})..."
                        val workDir = activeWorkspaceProvider().also { it.mkdirs() }
                        val setupSh = File(TerminalPaths.binDir(appContext), "setup")
                        val sandboxSh = File(TerminalPaths.binDir(appContext), "sandbox")
                        val env = commandBuilder.buildSessionEnv(workDir, ShellMode.UBUNTU_PROOT)
                        val session =
                            TerminalSession(
                                    "/system/bin/sh",
                                    TerminalPaths.localDir(appContext).absolutePath,
                                    arrayOf("/system/bin/sh", setupSh.absolutePath, sandboxSh.absolutePath),
                                    env,
                                    4000,
                                    sessionClient,
                                )
                                .apply { mSessionName = SETUP_SESSION_NAME }
                        val id = UUID.randomUUID().toString()
                        sessionManager.register(
                            id,
                            "ubuntu-setup",
                            ShellMode.UBUNTU_PROOT,
                            workDir.absolutePath,
                            session,
                        )
                        watchSetupCompletion(session, id)
                    }
                }
                .onFailure { err ->
                    _sandboxStatus.value = SandboxStatus.FAILED
                    _sandboxStatusMessage.value = err.message ?: "Download failed"
                    dispatchPendingSetupCallback(false)
                }
        }
    }

    private fun watchSetupCompletion(setupSession: TerminalSession, tabId: String) {
        scope.launch {
            for (tick in 0 until 1000) {
                if (_sandboxStatus.value != SandboxStatus.EXTRACTING_ROOTFS) return@launch
                if (TerminalPaths.isSandboxReady(appContext)) {
                    withContext(Dispatchers.Main) { finalizeSandboxReady(tabId) }
                    return@launch
                }
                if (!setupSession.isRunning && tick > 5) return@launch
                delay(300L)
            }
        }
    }

    private fun finalizeSandboxReady(tabId: String? = null) {
        warmWorkers.invalidate()
        shims.invalidate()
        shims.ensurePrepared()
        scope.launch { dnsSync.syncNow() }
        _sandboxStatus.value = SandboxStatus.READY
        _sandboxStatusMessage.value = "Ubuntu Linux ready (${computeProotLabel()})"
        _preferredMode.value = ShellMode.UBUNTU_PROOT
        _backendSummary.value = computeBackendSummary()
        _installedToolchains.value = shims.scanInstalledToolchains()
        if (tabId != null) sessionManager.markSessionSetupReady(tabId)
        dispatchPendingSetupCallback(true)
    }

    private fun dispatchPendingSetupCallback(ready: Boolean) {
        val cb = pendingSandboxInstallCallback ?: return
        pendingSandboxInstallCallback = null
        scope.launch(Dispatchers.Main) { cb(ready) }
    }

    fun resetAndReinstallSandbox() {
        scope.launch {
            _sandboxStatus.value = SandboxStatus.NOT_INSTALLED
            _sandboxStatusMessage.value = "Cleaning previous Linux sandbox..."
            warmWorkers.invalidate()
            shims.invalidate()
            withContext(Dispatchers.Main) {
                tabs.value.filter { it.mode == ShellMode.UBUNTU_PROOT }.forEach { closeTab(it.id) }
            }
            installer.resetSandbox()
            _preferredMode.value = ShellMode.HOST_SH
            installUbuntuSandbox()
        }
    }

    fun selectTab(tabId: String) {
        sessionManager.selectTab(tabId)
    }

    fun closeTab(tabId: String) {
        sessionManager.closeTab(tabId)
    }

    fun setPreferredMode(mode: ShellMode) {
        if (mode == ShellMode.UBUNTU_PROOT && !TerminalPaths.isSandboxReady(appContext)) {
            installUbuntuSandbox()
            return
        }
        _preferredMode.value = mode
        _backendSummary.value = computeBackendSummary()
    }

    fun writeToActiveSession(text: String) {
        val session = getOrCreateActiveSession() ?: return
        val bytes = text.toByteArray(Charsets.UTF_8)
        session.write(bytes, 0, bytes.size)
    }

    fun writeCtrlChar(letter: Char) {
        val c = letter.lowercaseChar()
        if (c in 'a'..'z') {
            val ctrlCode = (c - 'a' + 1).toByte()
            getOrCreateActiveSession()?.write(byteArrayOf(ctrlCode), 0, 1)
        }
    }

    fun refreshInstalledToolchains() {
        scope.launch { _installedToolchains.value = shims.scanInstalledToolchains() }
    }

    fun installLinuxDevTools(
        preset: LinuxToolchainPreset = LinuxToolchainPreset.CORE_DEV,
        onCommandCompleted: ((Int) -> Unit)? = null,
    ) {
        if (!TerminalPaths.isSandboxReady(appContext)) {
            installUbuntuSandbox { ready ->
                if (ready) installLinuxDevTools(preset, onCommandCompleted) else onCommandCompleted?.invoke(-1)
            }
            return
        }
        _preferredMode.value = ShellMode.UBUNTU_PROOT
        shims.ensurePrepared()
        val tabTitle =
            when (preset) {
                LinuxToolchainPreset.CORE_DEV -> "dev-tools"
                LinuxToolchainPreset.GPU_COMPUTE -> "gpu-compute"
                LinuxToolchainPreset.PYTHON_LIBRARIES -> "python-libs"
                LinuxToolchainPreset.GO_RUST -> "go-rust"
            }
        runInInteractiveTab(
            preset.command,
            title = tabTitle,
            preferUbuntu = true,
            onCommandCompleted = onCommandCompleted,
        )
    }

    suspend fun startBackgroundServer(
        name: String,
        command: String,
        workDir: File = activeWorkspaceProvider(),
        preferUbuntu: Boolean? = null,
    ): BackgroundServerInfo =
        withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString().take(8)
            val resolvedDir = workDir.also { it.mkdirs() }
            val pb = commandBuilder.buildCommandProcessBuilder(resolvedDir, command, preferUbuntu = preferUbuntu)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            backgroundProcesses[id] = proc

            val initialInfo =
                BackgroundServerInfo(
                    id = id,
                    name = name.ifBlank { "server-$id" },
                    command = command,
                    workDir = resolvedDir.absolutePath,
                    isAlive = true,
                )
            _backgroundServers.update { current -> current + initialInfo }

            scope.launch {
                val lines = ArrayDeque<String>()
                runCatching {
                    proc.inputStream.bufferedReader().useLines { seq ->
                        seq.forEach { rawLine ->
                            val clean = TerminalTelemetry.stripAnsi(rawLine)
                            synchronized(lines) {
                                if (lines.size >= 120) lines.removeFirst()
                                lines.addLast(clean)
                            }
                            appendTranscript("[$id] $clean")
                            val urls = TerminalTelemetry.detectLocalhostUrls(clean)
                            if (urls.isNotEmpty()) recordUrlsFromText(clean)
                            val snapshot = synchronized(lines) { lines.joinToString("\n") }
                            _backgroundServers.update { servers ->
                                servers.map { s ->
                                    if (s.id == id) {
                                        s.copy(
                                            logTail = snapshot,
                                            detectedUrls = (s.detectedUrls + urls).distinct(),
                                            isAlive = proc.isAlive,
                                        )
                                    } else s
                                }
                            }
                        }
                    }
                }
                _backgroundServers.update { servers ->
                    servers.map { s -> if (s.id == id) s.copy(isAlive = false) else s }
                }
                backgroundProcesses.remove(id)
            }

            delay(450)
            _backgroundServers.value.firstOrNull { it.id == id } ?: initialInfo
        }

    fun stopBackgroundServer(id: String) {
        backgroundProcesses.remove(id)?.destroyForcibly()
        _backgroundServers.update { servers -> servers.map { s -> if (s.id == id) s.copy(isAlive = false) else s } }
    }

    fun getRecentTranscript(lines: Int? = null): String {
        val interactive =
            runCatching {
                    val emu = sessionManager.getActiveSession()?.emulator
                    if (emu != null) synchronized(emu) { emu.screen.getTranscriptTextWithoutJoinedLines() } else ""
                }
                .getOrDefault("")
        val combined = buildString {
            synchronized(transcriptLock) {
                if (transcriptBuffer.isNotEmpty()) appendLine(transcriptBuffer.joinToString("\n"))
            }
            if (interactive.isNotBlank()) {
                if (isNotEmpty()) appendLine("--- interactive pty ---")
                append(interactive)
            }
        }
        val clean = TerminalTelemetry.stripAnsi(combined).trim()
        if (clean.isEmpty()) return ""
        return if (lines != null && lines > 0) clean.lines().takeLast(lines).joinToString("\n") else clean
    }

    override suspend fun execute(command: String, workDir: File, timeoutSeconds: Long): ShellResult =
        execute(command, workDir, timeoutSeconds, preferUbuntu = null, onOutputLine = null)

    suspend fun execute(
        command: String,
        workDir: File,
        timeoutSeconds: Long,
        preferUbuntu: Boolean? = null,
        onOutputLine: (suspend (String) -> Unit)? = null,
    ): ShellResult =
        withContext(Dispatchers.IO) {
            val dirAccessible =
                runCatching {
                        if (!workDir.exists()) workDir.mkdirs()
                        workDir.exists() && workDir.isDirectory && workDir.canRead()
                    }
                    .getOrDefault(false)
            if (!dirAccessible) {
                val diag =
                    TerminalStoragePolicy.diagnoseFailure(
                        outputText = "",
                        errorText = "Permission denied accessing ${workDir.absolutePath}",
                        workDirPath = workDir.absolutePath,
                        hasFullStorage = hasStorageAccess(),
                        exitCode = 13,
                        privateRootPath = appContext.filesDir?.parentFile?.absolutePath,
                    )
                if (diag != null) _lastFailureDiagnosis.value = diag
                val errMsg =
                    diag?.let { "${it.title}: ${it.detail} ${it.actionHint}" }
                        ?: "Working directory is not readable: ${workDir.absolutePath}"
                appendTranscript("$ $command")
                appendTranscript(errMsg)
                recordShellDiagnostic(
                    ShellDiagnosticEntry(
                        id = UUID.randomUUID().toString().take(8),
                        timestampMs = System.currentTimeMillis(),
                        runtimePath = "storage-preflight",
                        workDir = workDir.absolutePath,
                        command = command,
                        exitCode = 13,
                        timedOut = false,
                        durationMs = 0L,
                        errorSummary = errMsg.take(360),
                        outputPreview = "",
                    )
                )
                return@withContext ShellResult(output = "", error = errMsg, exitCode = 13, timedOut = false)
            }

            appendTranscript("$ $command")
            val start = SystemClock.elapsedRealtime()
            val wantsUbuntu = preferUbuntu ?: true
            val canUseWarmWorker =
                wantsUbuntu &&
                    TerminalPaths.isSandboxReady(appContext) &&
                    TerminalPaths.prootRsBinary(appContext) != null &&
                    TerminalPaths.prootRsLoader(appContext) != null

            if (canUseWarmWorker) {
                val warmResult = coroutineScope {
                    warmWorkers.tryExecute(
                        command = command,
                        workDir = workDir,
                        timeoutSeconds = timeoutSeconds,
                        seccompFast = installer.isProotRsSeccompSupported(),
                        gpuEnabled = installer.isProotRsSeccompSupported() && installer.isAdrenoGpuSupported(),
                        storageAllowed = hasStorageAccess(),
                        onOutputLine = onOutputLine,
                        scope = this,
                    )
                }
                if (warmResult != null) {
                    return@withContext finalizeShellResult(
                        command = command,
                        workDir = workDir,
                        runtimeTag = "warm-proot-rs",
                        result = warmResult,
                        elapsedMs = SystemClock.elapsedRealtime() - start,
                        warmFallbackNote = null,
                    )
                }
            }

            val pb = commandBuilder.buildCommandProcessBuilder(workDir, command, preferUbuntu = preferUbuntu)
            val runtimeTag =
                when {
                    wantsUbuntu && TerminalPaths.isSandboxReady(appContext) ->
                        if (TerminalPaths.hasNativeProotRs(appContext)) "oneshot-proot-rs" else "c-proot"
                    else -> "host-sh"
                }
            val process = pb.start()
            runCatching { process.outputStream.close() }

            val captureFile = File(captureDir(), "cmd_${UUID.randomUUID().toString().take(8)}.log")
            val liveQueue = if (onOutputLine != null) ConcurrentLinkedQueue<String>() else null
            var outBuffer: HeadTailOutputBuffer? = null
            var errBuffer: HeadTailOutputBuffer? = null

            val outThread = Thread {
                outBuffer =
                    HeadTailOutputBuffer.drainStreamBounded(
                        stream = process.inputStream,
                        captureFile = captureFile,
                        onCleanLineBatch = if (liveQueue != null) { line -> liveQueue.add(line) } else null,
                    )
            }
            val errThread = Thread {
                errBuffer =
                    HeadTailOutputBuffer.drainStreamBounded(
                        stream = process.errorStream,
                        captureFile = null,
                        onCleanLineBatch = if (liveQueue != null) { line -> liveQueue.add(line) } else null,
                    )
            }
            outThread.start()
            errThread.start()

            val finished = coroutineScope {
                val pumpJob =
                    if (onOutputLine != null && liveQueue != null) {
                        launch {
                            while (isActive) {
                                delay(220)
                                drainQueue(liveQueue)?.let { onOutputLine(it) }
                            }
                        }
                    } else null

                val done = process.waitFor(timeoutSeconds.coerceIn(1, 900), TimeUnit.SECONDS)
                if (!done) process.destroyForcibly()
                outThread.join(1500)
                errThread.join(1500)
                pumpJob?.cancel()
                if (onOutputLine != null && liveQueue != null) {
                    drainQueue(liveQueue)?.let { onOutputLine(it) }
                }
                done
            }

            val elapsed = SystemClock.elapsedRealtime() - start
            val exitCode = if (finished) process.exitValue() else -1
            val finalOut = outBuffer ?: HeadTailOutputBuffer()
            val finalErr = errBuffer ?: HeadTailOutputBuffer()
            val spilled = finalOut.omittedBytes > 0L
            if (!spilled) runCatching { captureFile.delete() }
            val outText = finalOut.toFormattedText(savedCapturePath = if (spilled) captureFile.absolutePath else null)
            val errText = finalErr.toFormattedText()

            finalizeShellResult(
                command = command,
                workDir = workDir,
                runtimeTag = runtimeTag,
                result = ShellResult(output = outText, error = errText, exitCode = exitCode, timedOut = !finished),
                elapsedMs = elapsed,
                warmFallbackNote = warmWorkers.lastBootError?.takeIf { canUseWarmWorker },
            )
        }

    private fun finalizeShellResult(
        command: String,
        workDir: File,
        runtimeTag: String,
        result: ShellResult,
        elapsedMs: Long,
        warmFallbackNote: String?,
    ): ShellResult {
        if (result.output.isNotEmpty()) appendTranscript(result.output)
        if (result.error.isNotEmpty()) appendTranscript(result.error)
        recordUrlsFromText("${result.output}\n${result.error}")
        if (result.timedOut) appendTranscript("[timed out after ${elapsedMs}ms]")

        val promptHint =
            if (
                result.timedOut &&
                    Osc633StreamParser.classifyPromptWait("${result.output}\n${result.error}") ==
                        PromptWaitConfidence.STRONG
            ) {
                "Command appears stalled waiting for interactive TTY input."
            } else null

        val diag =
            if (result.exitCode != 0 || result.timedOut) {
                TerminalStoragePolicy.diagnoseFailure(
                    outputText = result.output,
                    errorText = result.error,
                    workDirPath = workDir.absolutePath,
                    hasFullStorage = hasStorageAccess(),
                    exitCode = result.exitCode,
                    timedOut = result.timedOut,
                    privateRootPath = appContext.filesDir?.parentFile?.absolutePath,
                )
            } else null
        if (diag != null) {
            _lastFailureDiagnosis.value = diag
        } else if (result.exitCode == 0 && !result.timedOut) {
            _lastFailureDiagnosis.value = null
        }

        val errSummary =
            listOfNotNull(
                    diag?.let { "${it.title} (${it.actionHint})" },
                    promptHint,
                    result.error.lines().take(4).joinToString(" | ").takeIf { it.isNotBlank() },
                    warmFallbackNote?.let { "warm-fallback: $it" },
                )
                .joinToString(" | ")
                .take(360)

        recordShellDiagnostic(
            ShellDiagnosticEntry(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                runtimePath = runtimeTag,
                workDir = workDir.absolutePath,
                command = command,
                exitCode = result.exitCode,
                timedOut = result.timedOut,
                durationMs = elapsedMs,
                errorSummary = errSummary,
                outputPreview = result.output.lines().take(3).joinToString(" | ").take(240),
            )
        )
        return result
    }

    private fun drainQueue(queue: ConcurrentLinkedQueue<String>): String? {
        val batch = mutableListOf<String>()
        while (true) {
            val next = queue.poll() ?: break
            batch.add(next)
        }
        return if (batch.isNotEmpty()) batch.joinToString("\n") else null
    }

    fun applyThemeToView(view: TerminalView, isDark: Boolean) {
        val props = Properties()
        if (isDark) {
            props.setProperty("background", "#101010")
            props.setProperty("foreground", "#CCCCCC")
            props.setProperty("cursor", "#007ACC")
        } else {
            props.setProperty("background", "#FFFFFF")
            props.setProperty("foreground", "#18181B")
            props.setProperty("cursor", "#007ACC")
        }
        view.setBackgroundColor(if (isDark) Color.parseColor("#101010") else Color.parseColor("#FFFFFF"))
        val emulator = view.mEmulator ?: return
        emulator.mColors.reset()
        TerminalColors.COLOR_SCHEME.updateWith(props)
        emulator.mColors.reset()
    }

    fun isAdrenoGpuActive(): Boolean =
        TerminalPaths.hasNativeProotRs(appContext) &&
            installer.isProotRsSeccompSupported() &&
            installer.isAdrenoGpuSupported()

    fun adrenoChipHex(): String? {
        val chip = installer.detectedGpuChipId()
        return if (chip > 0L) "0x" + chip.toString(16) else null
    }

    private fun computeBackendSummary(allowBlockingProbe: Boolean = true): String {
        val cpuCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        val ptyKind = if (JNI.isUsingRustBackend()) "rustix PTY" else "NDK PTY"
        val hasProotRs = TerminalPaths.hasNativeProotRs(appContext)
        val prootKind =
            when {
                !hasProotRs -> "c-proot"
                allowBlockingProbe -> computeProotLabel()
                else -> "proot-rs"
            }
        val gpuTag =
            if (
                hasProotRs &&
                    allowBlockingProbe &&
                    installer.isProotRsSeccompSupported() &&
                    installer.isAdrenoGpuSupported()
            ) {
                " · Adreno GPU"
            } else ""
        return "$ptyKind · $prootKind · ${cpuCount}c$gpuTag"
    }

    private fun computeProotLabel(): String =
        if (TerminalPaths.hasNativeProotRs(appContext)) {
            if (installer.isProotRsSeccompSupported()) "proot-rs (seccomp)" else "proot-rs"
        } else "c-proot"

    fun clearFailureDiagnosis() {
        _lastFailureDiagnosis.value = null
    }

    fun refreshStoragePermissionsState() {
        val current = hasStorageAccess()
        _storageAccessGranted.value = current
        val prev = lastObservedStorageAccess
        if (current != prev) {
            lastObservedStorageAccess = current
            warmWorkers.invalidate()
            if (current && _lastFailureDiagnosis.value?.kind == TerminalDiagnosticKind.STORAGE_PERMISSION_DENIED) {
                _lastFailureDiagnosis.value = null
            }
        }
    }

    fun syncGuestDns(explicitLinkProperties: LinkProperties? = null) = dnsSync.syncNow(explicitLinkProperties)

    fun shutdown() {
        dnsSync.unregister()
        warmWorkers.shutdown()
        sessionManager.shutdownAll()
        backgroundProcesses.values.forEach { runCatching { it.destroyForcibly() } }
        backgroundProcesses.clear()
        scope.cancel()
    }

    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun captureDir(): File = File(TerminalPaths.localDir(appContext), "captures").apply { mkdirs() }

    private fun appendTranscript(chunk: String) {
        val newLines = chunk.lines()
        synchronized(transcriptLock) {
            newLines.forEach { line ->
                if (transcriptBuffer.size >= maxTranscriptLines) transcriptBuffer.removeFirst()
                transcriptBuffer.addLast(line)
            }
        }
    }

    private fun inspectSessionTranscript(session: TerminalSession) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastInspectMs < 600L) return
        lastInspectMs = now
        scope.launch(Dispatchers.Default) {
            val emu = session.emulator ?: return@launch
            val text =
                runCatching { synchronized(emu) { emu.screen.getTranscriptTextWithoutJoinedLines() } }.getOrNull()
                    ?: return@launch
            recordUrlsFromText(text.takeLast(4000))
        }
    }

    private fun recordUrlsFromText(text: String) {
        val found = TerminalTelemetry.detectLocalhostUrls(text)
        if (found.isEmpty()) return
        val existing = _detectedUrls.value
        val newlyFound = found.filterNot { it in existing }
        val merged = (found + existing).distinct().take(6)
        if (merged != existing) _detectedUrls.value = merged
        if (newlyFound.isNotEmpty()) {
            onBackgroundProcessEvent?.invoke("Local server listening on ${newlyFound.joinToString(", ")}")
        }
    }

    companion object {
        private const val SETUP_SESSION_NAME = "__antigravity_setup__"
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
        private val LOG_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    }
}
