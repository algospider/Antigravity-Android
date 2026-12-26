package dev.algospider.agent.terminal.runtime

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.system.Os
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
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val warmWorker by lazy {
        ProotWarmWorker(
            workerRootDir = File(TerminalPaths.tmpDir(appContext), "ag_worker"),
            privateDir = appContext.filesDir?.parentFile,
            processBuilderFactory = { workDir, guestCommandArgs ->
                buildProotRsProcessBuilder(workDir, guestCommandArgs)
            },
        )
    }

    private val sessions = linkedMapOf<String, TerminalSession>()
    private val backgroundProcesses = ConcurrentHashMap<String, Process>()
    private var attachedTerminalView: WeakReference<TerminalView>? = null
    private var serviceBinder: TerminalSessionService.LocalBinder? = null

    private val transcriptBuffer = ArrayDeque<String>()
    private val transcriptLock = Any()
    private val maxTranscriptLines = 450

    private val _tabs = MutableStateFlow<List<TerminalTabInfo>>(emptyList())
    val tabs: StateFlow<List<TerminalTabInfo>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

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

    private val _screenRevision = MutableStateFlow(0)
    val screenRevision: StateFlow<Int> = _screenRevision.asStateFlow()

    private val _backendSummary = MutableStateFlow(computeBackendSummary(allowBlockingProbe = false))
    val backendSummary: StateFlow<String> = _backendSummary.asStateFlow()

    private val _installedToolchains = MutableStateFlow(scanInstalledToolchains())
    val installedToolchains: StateFlow<Set<LinuxToolchainPreset>> = _installedToolchains.asStateFlow()

    private val _shellDiagnostics = MutableStateFlow<List<ShellDiagnosticEntry>>(emptyList())
    val shellDiagnostics: StateFlow<List<ShellDiagnosticEntry>> = _shellDiagnostics.asStateFlow()

    @Volatile private var pendingSandboxInstallCallback: ((Boolean) -> Unit)? = null

    init {
        scope.launch {
            runCatching { installer.probeProotSupport() }
            _backendSummary.value = computeBackendSummary(allowBlockingProbe = true)
            _installedToolchains.value = scanInstalledToolchains()
        }
    }

    private val sessionClient =
        object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {
                if (sessions[_activeTabId.value] === changedSession) {
                    attachedTerminalView?.get()?.onScreenUpdated()
                }
                val entry = sessions.entries.firstOrNull { it.value === changedSession }
                if (entry != null) {
                    val pts = runCatching { changedSession.getPtsDeviceName() }.getOrNull()
                    if (!pts.isNullOrBlank()) {
                        _tabs.value =
                            _tabs.value.map {
                                if (it.id == entry.key && it.ptsDevice == null) it.copy(ptsDevice = pts) else it
                            }
                    }
                }
                _screenRevision.value = _screenRevision.value + 1
                inspectSessionTranscript(changedSession)
            }

            override fun onTitleChanged(changedSession: TerminalSession) {
                val newTitle = changedSession.title?.trim().orEmpty()
                if (newTitle.isNotEmpty()) {
                    val entry = sessions.entries.firstOrNull { it.value === changedSession } ?: return
                    _tabs.value = _tabs.value.map { if (it.id == entry.key) it.copy(title = newTitle.take(28)) else it }
                }
            }

            override fun onSessionFinished(finishedSession: TerminalSession) {
                val entry = sessions.entries.firstOrNull { it.value === finishedSession }
                val wasSetup = finishedSession.mSessionName == SETUP_SESSION_NAME
                val code = finishedSession.exitStatus
                if (entry != null) {
                    _tabs.value =
                        _tabs.value.map { if (it.id == entry.key) it.copy(isRunning = false, exitCode = code) else it }
                }
                if (wasSetup) {
                    val ready = TerminalPaths.isSandboxReady(appContext)
                    if (ready) {
                        _sandboxStatus.value = SandboxStatus.READY
                        _sandboxStatusMessage.value = "Ubuntu Linux ready (${computeProotLabel()})"
                        _preferredMode.value = ShellMode.UBUNTU_PROOT
                        _backendSummary.value = computeBackendSummary()
                        _installedToolchains.value = scanInstalledToolchains()
                    } else {
                        _sandboxStatus.value = SandboxStatus.FAILED
                        _sandboxStatusMessage.value = "Linux sandbox setup did not complete. Host shell remains ready."
                    }
                    val cb = pendingSandboxInstallCallback
                    pendingSandboxInstallCallback = null
                    if (cb != null) {
                        scope.launch(Dispatchers.Main) { cb(ready) }
                    }
                }
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Antigravity Terminal", text))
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

    fun bindService(binder: TerminalSessionService.LocalBinder?) {
        serviceBinder = binder
        val svc = binder?.getService() ?: return
        sessions.forEach { (id, session) -> if (session.isRunning) svc.trackSession(id, session) }
    }

    fun updateServiceActiveMissions(count: Int, summary: String? = null) {
        serviceBinder?.getService()?.updateActiveMissions(count, summary)
    }

    fun formatShellDiagnosticsReport(onlyFailures: Boolean = false, limit: Int = 25): String {
        val entries =
            _shellDiagnostics.value
                .let { list -> if (onlyFailures) list.filter { it.failed } else list }
                .takeLast(limit)
        if (entries.isEmpty()) {
            val workerErr = warmWorker.lastBootError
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
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return buildString {
                entries.reversed().forEach { e ->
                    val ts = fmt.format(Date(e.timestampMs))
                    val status =
                        when {
                            e.timedOut -> "TIMEOUT"
                            e.exitCode == 0 -> "OK"
                            else -> "EXIT ${e.exitCode}"
                        }
                    appendLine("[$ts] [$status] (${e.runtimePath}, ${e.durationMs}ms) cwd=${e.workDir}")
                    appendLine("  $ ${e.command}")
                    if (e.errorSummary.isNotBlank()) {
                        appendLine("  err: ${e.errorSummary}")
                    }
                    if (e.failed && e.outputPreview.isNotBlank()) {
                        appendLine("  out: ${e.outputPreview}")
                    }
                }
            }
            .trimEnd()
    }

    fun clearShellDiagnostics() {
        _shellDiagnostics.value = emptyList()
        runCatching { File(TerminalPaths.localDir(appContext), "shell-diagnostics.log").delete() }
    }

    private fun recordShellDiagnostic(entry: ShellDiagnosticEntry) {
        val updated = (_shellDiagnostics.value + entry).takeLast(60)
        _shellDiagnostics.value = updated
        runCatching {
            val logFile = File(TerminalPaths.localDir(appContext), "shell-diagnostics.log")
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val line =
                "[${fmt.format(Date(entry.timestampMs))}] rc=${entry.exitCode} timedOut=${entry.timedOut} " +
                    "mode=${entry.runtimePath} ${entry.durationMs}ms cwd=${entry.workDir} cmd=${entry.command.replace('\n', ' ')} " +
                    "err=${entry.errorSummary.replace('\n', ' ')}\n"
            logFile.appendText(line)
        }
    }

    fun attachTerminalView(view: TerminalView) {
        attachedTerminalView = WeakReference(view)
        val active = getOrCreateActiveSession()
        if (active != null && view.mTermSession !== active) {
            view.attachSession(active)
        }
    }

    /** Focuses the attached [TerminalView] and opens/restarts the soft keyboard reliably. */
    fun focusAndShowKeyboard(restartInput: Boolean = false) {
        val view = attachedTerminalView?.get() ?: return
        view.post {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocusFromTouch()
            view.requestFocus()
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (restartInput || !imm.isActive(view)) {
                imm.restartInput(view)
            }
            imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun toggleSoftKeyboard() {
        val view = attachedTerminalView?.get() ?: return
        view.post {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocusFromTouch()
            view.requestFocus()
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (!imm.isActive(view)) {
                imm.restartInput(view)
            }
            @Suppress("DEPRECATION") imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    fun getOrCreateActiveSession(): TerminalSession? {
        val currentId = _activeTabId.value
        val existing = currentId?.let { sessions[it] }
        if (existing != null) return existing
        return createTab(mode = _preferredMode.value)
    }

    fun createTab(
        mode: ShellMode = _preferredMode.value,
        customTitle: String? = null,
        workDirOverride: File? = null,
        startupCommand: String? = null,
    ): TerminalSession {
        val resolvedMode =
            if (mode == ShellMode.UBUNTU_PROOT && !TerminalPaths.isSandboxReady(appContext)) {
                ShellMode.HOST_SH
            } else {
                mode
            }
        val workDir = (workDirOverride ?: activeWorkspaceProvider()).also { it.mkdirs() }
        val id = UUID.randomUUID().toString()
        val index = sessions.size + 1
        val title = customTitle ?: if (resolvedMode == ShellMode.UBUNTU_PROOT) "ubuntu #$index" else "sh #$index"

        installer.stageAssets()
        if (resolvedMode == ShellMode.UBUNTU_PROOT) ensureLinuxToolchainShims()
        val env = buildSessionEnv(workDir, resolvedMode, startupCommand)
        val (shellExe, shellArgs) =
            if (resolvedMode == ShellMode.UBUNTU_PROOT) {
                val sandboxSh = File(TerminalPaths.binDir(appContext), "sandbox")
                "/system/bin/sh" to arrayOf("/system/bin/sh", sandboxSh.absolutePath)
            } else {
                if (!startupCommand.isNullOrBlank()) {
                    "/system/bin/sh" to arrayOf("/system/bin/sh", "-c", "$startupCommand; exec /system/bin/sh -i")
                } else {
                    "/system/bin/sh" to arrayOf("/system/bin/sh")
                }
            }

        val session =
            TerminalSession(shellExe, workDir.absolutePath, shellArgs, env, 10_000, sessionClient).apply {
                mSessionName = title
            }

        registerSession(id, title, resolvedMode, workDir.absolutePath, session)
        return session
    }

    /** Launches an interactive PTY tab in the chosen shell mode running [command] immediately and visibly. */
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
        val activeTab = _activeTabId.value?.let { id -> _tabs.value.firstOrNull { it.id == id } }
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
            } else {
                null
            }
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
                val maxPolls = 1800 * 4 // 30 minutes max watcher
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
                _installedToolchains.value = scanInstalledToolchains()
                val resolvedCode = exitCode ?: -1
                withContext(Dispatchers.Main) { onCommandCompleted(resolvedCode) }
            }
        }
        return session
    }

    fun restartTab(tabId: String) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } ?: return
        val dir = File(tab.workDir)
        closeTab(tabId)
        createTab(mode = tab.mode, customTitle = tab.title, workDirOverride = dir)
    }

    fun renameTab(tabId: String, newTitle: String) {
        val clean = newTitle.trim().take(32)
        if (clean.isEmpty()) return
        sessions[tabId]?.mSessionName = clean
        _tabs.value = _tabs.value.map { if (it.id == tabId) it.copy(title = clean) else it }
    }

    fun sendInterruptToActiveTab() {
        val active = _activeTabId.value?.let { sessions[it] } ?: return
        if (active.isRunning) {
            active.sendSignal(OsConstants.SIGINT)
            active.write(byteArrayOf(3), 0, 1)
        }
    }

    fun clearActiveSessionScreen() {
        val active = _activeTabId.value?.let { sessions[it] } ?: return
        active.write(byteArrayOf(12), 0, 1) // Ctrl+L
    }

    fun scrollActiveToBottom() {
        attachedTerminalView?.get()?.scrollToBottom()
    }

    fun copyActiveSelectionOrVisible(): Boolean {
        val view = attachedTerminalView?.get()
        val selected = view?.selectedText?.takeIf { it.isNotEmpty() }
        val text = selected ?: getRecentTranscript(lines = 120)
        if (text.isBlank()) return false
        return copyText(text)
    }

    fun copyText(text: String): Boolean {
        if (text.isBlank()) return false
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Antigravity Terminal", text))
        return true
    }

    fun pasteFromClipboard(): Boolean {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        if (clip.isBlank()) return false
        val view = attachedTerminalView?.get()
        if (view?.mEmulator != null) {
            view.mEmulator.paste(clip)
        } else {
            writeToActiveSession(clip)
        }
        return true
    }

    fun searchTranscript(query: String): List<TranscriptSearchMatch> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val active = _activeTabId.value?.let { sessions[it] } ?: return emptyList()
        val emu = active.emulator ?: return emptyList()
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
        attachedTerminalView?.get()?.scrollToTranscriptLine(externalRow)
    }

    fun installUbuntuSandbox(onSetupCompleted: ((Boolean) -> Unit)? = null) {
        if (onSetupCompleted != null) {
            pendingSandboxInstallCallback = onSetupCompleted
        }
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
                        val env = buildSessionEnv(workDir, ShellMode.UBUNTU_PROOT)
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
                        registerSession(id, "ubuntu-setup", ShellMode.UBUNTU_PROOT, workDir.absolutePath, session)
                    }
                }
                .onFailure { err ->
                    _sandboxStatus.value = SandboxStatus.FAILED
                    _sandboxStatusMessage.value = err.message ?: "Download failed"
                }
        }
    }

    fun resetAndReinstallSandbox() {
        scope.launch {
            _sandboxStatus.value = SandboxStatus.NOT_INSTALLED
            _sandboxStatusMessage.value = "Cleaning previous Linux sandbox..."
            warmWorker.invalidate()
            withContext(Dispatchers.Main) {
                _tabs.value.filter { it.mode == ShellMode.UBUNTU_PROOT }.forEach { closeTab(it.id) }
            }
            installer.resetSandbox()
            _preferredMode.value = ShellMode.HOST_SH
            installUbuntuSandbox()
        }
    }

    fun selectTab(tabId: String) {
        val session = sessions[tabId] ?: return
        _activeTabId.value = tabId
        attachedTerminalView?.get()?.let { view ->
            view.attachSession(session)
            view.onScreenUpdated()
        }
    }

    fun closeTab(tabId: String) {
        val removed = sessions.remove(tabId)
        removed?.finishIfRunning()
        serviceBinder?.getService()?.untrackSession(tabId)
        _tabs.value = _tabs.value.filterNot { it.id == tabId }
        if (_activeTabId.value == tabId) {
            val nextId = _tabs.value.lastOrNull()?.id
            _activeTabId.value = nextId
            if (nextId != null) {
                selectTab(nextId)
            }
        }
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
        _installedToolchains.value = scanInstalledToolchains()
    }

    private fun scanInstalledToolchains(): Set<LinuxToolchainPreset> {
        if (!TerminalPaths.isSandboxReady(appContext)) return emptySet()
        val sb = TerminalPaths.sandboxDir(appContext)
        return buildSet {
            if (
                File(sb, "usr/bin/git").exists() &&
                    (File(sb, "usr/bin/python3").exists() || File(sb, "usr/bin/gcc").exists())
            ) {
                add(LinuxToolchainPreset.CORE_DEV)
            }
            if (File(sb, "usr/bin/vulkaninfo").exists() && File(sb, "usr/bin/clinfo").exists()) {
                add(LinuxToolchainPreset.GPU_COMPUTE)
            }
            if (
                File(sb, "usr/bin/pip3").exists() &&
                    (File(sb, "usr/bin/pytest").exists() || File(sb, "usr/lib/python3/dist-packages/numpy").exists())
            ) {
                add(LinuxToolchainPreset.PYTHON_LIBRARIES)
            }
            if (File(sb, "usr/bin/go").exists() && File(sb, "usr/bin/rustc").exists()) {
                add(LinuxToolchainPreset.GO_RUST)
            }
        }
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
        ensureLinuxToolchainShims()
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
            val pb = buildCommandProcessBuilder(resolvedDir, command, preferUbuntu = preferUbuntu)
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
            _backgroundServers.value = _backgroundServers.value + initialInfo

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
                            _backgroundServers.value =
                                _backgroundServers.value.map { s ->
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
                _backgroundServers.value =
                    _backgroundServers.value.map { s -> if (s.id == id) s.copy(isAlive = false) else s }
                backgroundProcesses.remove(id)
            }

            delay(450)
            _backgroundServers.value.firstOrNull { it.id == id } ?: initialInfo
        }

    fun stopBackgroundServer(id: String) {
        backgroundProcesses.remove(id)?.destroyForcibly()
        _backgroundServers.value = _backgroundServers.value.map { s -> if (s.id == id) s.copy(isAlive = false) else s }
    }

    fun getRecentTranscript(lines: Int? = null): String {
        val interactive =
            runCatching {
                    val emu = sessions[_activeTabId.value]?.emulator
                    if (emu != null) {
                        synchronized(emu) { emu.screen.getTranscriptTextWithoutJoinedLines() }
                    } else {
                        ""
                    }
                }
                .getOrDefault("")

        val combined = buildString {
            synchronized(transcriptLock) {
                if (transcriptBuffer.isNotEmpty()) {
                    appendLine(transcriptBuffer.joinToString("\n"))
                }
            }
            if (interactive.isNotBlank()) {
                if (isNotEmpty()) appendLine("--- interactive pty ---")
                append(interactive)
            }
        }
        val clean = TerminalTelemetry.stripAnsi(combined).trim()
        if (clean.isEmpty()) return ""
        return if (lines != null && lines > 0) {
            clean.lines().takeLast(lines).joinToString("\n")
        } else {
            clean
        }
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
            val resolvedWorkDir = workDir.also { if (!it.exists()) it.mkdirs() }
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
                    warmWorker.tryExecute(
                        command = command,
                        workDir = resolvedWorkDir,
                        timeoutSeconds = timeoutSeconds,
                        seccompFast = installer.isProotRsSeccompSupported(),
                        gpuEnabled = installer.isProotRsSeccompSupported() && installer.isAdrenoGpuSupported(),
                        storageAllowed = hasStorageAccess(),
                        onOutputLine = onOutputLine,
                        scope = this,
                    )
                }
                if (warmResult != null) {
                    if (warmResult.output.isNotEmpty()) appendTranscript(warmResult.output)
                    if (warmResult.error.isNotEmpty()) appendTranscript(warmResult.error)
                    recordUrlsFromText("${warmResult.output}\n${warmResult.error}")
                    val elapsed = SystemClock.elapsedRealtime() - start
                    if (warmResult.timedOut) appendTranscript("[timed out after ${elapsed}ms]")
                    recordShellDiagnostic(
                        ShellDiagnosticEntry(
                            id = UUID.randomUUID().toString().take(8),
                            timestampMs = System.currentTimeMillis(),
                            runtimePath = "warm-proot-rs",
                            workDir = resolvedWorkDir.absolutePath,
                            command = command,
                            exitCode = warmResult.exitCode,
                            timedOut = warmResult.timedOut,
                            durationMs = elapsed,
                            errorSummary = warmResult.error.lines().take(4).joinToString(" | ").take(320),
                            outputPreview = warmResult.output.lines().take(3).joinToString(" | ").take(240),
                        )
                    )
                    return@withContext warmResult
                }
            }

            val pb = buildCommandProcessBuilder(resolvedWorkDir, command, preferUbuntu = preferUbuntu)
            val runtimeTag =
                when {
                    (preferUbuntu ?: true) && TerminalPaths.isSandboxReady(appContext) ->
                        if (TerminalPaths.hasNativeProotRs(appContext)) "oneshot-proot-rs" else "c-proot"
                    else -> "host-sh"
                }
            val process = pb.start()
            // Close child stdin immediately for non-interactive commands so tools waiting on stdin do not hang
            runCatching { process.outputStream.close() }
            val stdoutSb = StringBuilder()
            val stderrSb = StringBuilder()
            val liveQueue = if (onOutputLine != null) ConcurrentLinkedQueue<String>() else null

            val outThread = Thread {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        stdoutSb.appendLine(line)
                        liveQueue?.add(TerminalTelemetry.stripAnsi(line))
                    }
                }
            }
            val errThread = Thread {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        stderrSb.appendLine(line)
                        liveQueue?.add(TerminalTelemetry.stripAnsi(line))
                    }
                }
            }
            outThread.start()
            errThread.start()

            val finished = coroutineScope {
                val pumpJob =
                    if (onOutputLine != null && liveQueue != null) {
                        launch {
                            while (isActive) {
                                delay(220)
                                val batch = mutableListOf<String>()
                                while (true) {
                                    val next = liveQueue.poll() ?: break
                                    batch.add(next)
                                }
                                if (batch.isNotEmpty()) {
                                    onOutputLine(batch.joinToString("\n"))
                                }
                            }
                        }
                    } else null

                val done = process.waitFor(timeoutSeconds.coerceIn(1, 900), TimeUnit.SECONDS)
                if (!done) process.destroyForcibly()
                outThread.join(1500)
                errThread.join(1500)
                pumpJob?.cancel()
                if (onOutputLine != null && liveQueue != null) {
                    val tail = mutableListOf<String>()
                    while (true) {
                        val next = liveQueue.poll() ?: break
                        tail.add(next)
                    }
                    if (tail.isNotEmpty()) {
                        onOutputLine(tail.joinToString("\n"))
                    }
                }
                done
            }

            val outText = TerminalTelemetry.stripAnsi(stdoutSb.toString()).trimEnd()
            val errText = TerminalTelemetry.stripAnsi(stderrSb.toString()).trimEnd()
            if (outText.isNotEmpty()) appendTranscript(outText)
            if (errText.isNotEmpty()) appendTranscript(errText)
            recordUrlsFromText("$outText\n$errText")

            val elapsed = SystemClock.elapsedRealtime() - start
            val exitCode = if (finished) process.exitValue() else -1
            if (!finished) appendTranscript("[timed out after ${elapsed}ms]")
            val bootNote = warmWorker.lastBootError?.takeIf { canUseWarmWorker }
            val diagErr =
                buildString {
                        if (errText.isNotBlank()) append(errText.lines().take(4).joinToString(" | "))
                        if (!bootNote.isNullOrBlank()) {
                            if (isNotEmpty()) append(" | ")
                            append("warm-fallback: ").append(bootNote)
                        }
                    }
                    .take(360)
            recordShellDiagnostic(
                ShellDiagnosticEntry(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    runtimePath = runtimeTag,
                    workDir = resolvedWorkDir.absolutePath,
                    command = command,
                    exitCode = exitCode,
                    timedOut = !finished,
                    durationMs = elapsed,
                    errorSummary = diagErr,
                    outputPreview = outText.lines().take(3).joinToString(" | ").take(240),
                )
            )

            ShellResult(output = outText, error = errText, exitCode = exitCode, timedOut = !finished)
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
            if (!hasProotRs) {
                "c-proot"
            } else if (allowBlockingProbe) {
                computeProotLabel()
            } else {
                "proot-rs"
            }
        val gpuTag =
            if (
                hasProotRs &&
                    allowBlockingProbe &&
                    installer.isProotRsSeccompSupported() &&
                    installer.isAdrenoGpuSupported()
            ) {
                " · Adreno GPU"
            } else {
                ""
            }
        return "$ptyKind · $prootKind · ${cpuCount}c$gpuTag"
    }

    private fun computeProotLabel(): String =
        if (TerminalPaths.hasNativeProotRs(appContext)) {
            if (installer.isProotRsSeccompSupported()) "proot-rs (seccomp)" else "proot-rs"
        } else {
            "c-proot"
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

    private fun buildCommandProcessBuilder(
        workDir: File,
        command: String,
        preferUbuntu: Boolean? = null,
    ): ProcessBuilder {
        // Default agent and runner execution to full Ubuntu PRoot Linux whenever installed,
        // even if an interactive tab happens to view Host sh; explicit preferUbuntu = false forces host sh.
        val wantsUbuntu = preferUbuntu ?: true
        val useProot = wantsUbuntu && TerminalPaths.isSandboxReady(appContext)
        return if (useProot) {
            buildProotProcessBuilder(workDir, command)
        } else {
            ProcessBuilder("/system/bin/sh", "-c", command).apply {
                directory(workDir)
                val env = environment()
                env["HOME"] = workDir.absolutePath
                env["TMPDIR"] = TerminalPaths.tmpDir(appContext).absolutePath
                env["TERM"] = "xterm-256color"
                env["LANG"] = "C.UTF-8"
                env["WORKSPACE"] = workDir.absolutePath
                env["LOCAL"] = TerminalPaths.localDir(appContext).absolutePath
            }
        }
    }

    private fun registerSession(id: String, title: String, mode: ShellMode, workDir: String, session: TerminalSession) {
        sessions[id] = session
        _activeTabId.value = id
        _tabs.value = _tabs.value + TerminalTabInfo(id = id, title = title, mode = mode, workDir = workDir)
        serviceBinder?.getService()?.trackSession(id, session)
        attachedTerminalView?.get()?.let { view ->
            view.attachSession(session)
            view.onScreenUpdated()
        }
    }

    @Volatile private var linuxShimsPrepared = false

    private fun ensureLinuxToolchainShims() {
        val sandbox = TerminalPaths.sandboxDir(appContext)
        if (!TerminalPaths.isSandboxReady(appContext)) return
        if (linuxShimsPrepared && File(sandbox, "usr/local/bin/pip").exists()) return
        runCatching {
            val home = TerminalPaths.homeDir(appContext)
            listOf(".local/bin", ".npm-global/bin", ".cargo/bin", "go/bin", ".ccache").forEach { sub ->
                File(home, sub).mkdirs()
            }
            listOf("dev/dri", "dev/dma_heap", "sys/dev/char").forEach { sub -> File(sandbox, sub).mkdirs() }
            val aptConfD = File(sandbox, "etc/apt/apt.conf.d").apply { mkdirs() }
            File(aptConfD, "99proot-sandbox").writeText("APT::Sandbox::User \"root\";\n")
            File(aptConfD, "99norecommends")
                .writeText("APT::Install-Recommends \"false\";\nAPT::Install-Suggests \"false\";\n")
            File(aptConfD, "99fast-android")
                .writeText(
                    """
                    Acquire::Queue-Mode "host";
                    Acquire::Retries "3";
                    Acquire::Languages "none";
                    Acquire::http::Pipeline-Depth "5";
                    DPkg::Options { "--force-unsafe-io"; "--force-confold"; };
                    """
                        .trimIndent() + "\n"
                )
            val dpkgCfgD = File(sandbox, "etc/dpkg/dpkg.cfg.d").apply { mkdirs() }
            File(dpkgCfgD, "01-fast-android")
                .writeText(
                    """
                    force-unsafe-io
                    path-exclude=/usr/share/doc/*
                    path-exclude=/usr/share/man/*
                    path-exclude=/usr/share/groff/*
                    path-exclude=/usr/share/info/*
                    path-exclude=/usr/share/lintian/*
                    path-exclude=/usr/share/linda/*
                    path-exclude=/usr/share/locale/*
                    path-include=/usr/share/locale/en*
                    """
                        .trimIndent() + "\n"
                )

            val pipConf = File(sandbox, "etc/pip.conf")
            if (!pipConf.exists()) {
                pipConf.parentFile?.mkdirs()
                pipConf.writeText("[global]\nbreak-system-packages = true\n")
            }

            val resolvConf = File(sandbox, "etc/resolv.conf")
            if (!resolvConf.exists() || resolvConf.length() < 8L) {
                resolvConf.parentFile?.mkdirs()
                resolvConf.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
            }

            val sandboxTmp = File(sandbox, "tmp").apply { mkdirs() }
            runCatching { Os.chmod(sandboxTmp.absolutePath, 1023 /* 01777 */) }

            val usrLocalBin = File(sandbox, "usr/local/bin").apply { mkdirs() }
            File(usrLocalBin, "sudo").apply {
                writeText(
                    """
                    #!/bin/sh
                    while [ ${'$'}# -gt 0 ]; do
                        case "${'$'}1" in
                            -E|-H|-n|-S|-k|-b|-P|-A|--preserve-env|--non-interactive) shift ;;
                            -u|-g) shift 2 2>/dev/null || shift ;;
                            --) shift; break ;;
                            -*) shift ;;
                            *) break ;;
                        esac
                    done
                    [ ${'$'}# -gt 0 ] || exit 0
                    exec "${'$'}@"
                    """
                        .trimIndent() + "\n"
                )
                setExecutable(true, false)
            }
            if (File(sandbox, "usr/bin/python3").exists()) {
                File(usrLocalBin, "python").apply {
                    writeText("#!/bin/sh\nexec /usr/bin/python3 \"\$@\"\n")
                    setExecutable(true, false)
                }
            }
            if (File(sandbox, "usr/bin/pip3").exists()) {
                File(usrLocalBin, "pip").apply {
                    writeText(
                        "#!/bin/sh\nexport PIP_BREAK_SYSTEM_PACKAGES=\"\${PIP_BREAK_SYSTEM_PACKAGES:-1}\"\nexec /usr/bin/pip3 \"\$@\"\n"
                    )
                    setExecutable(true, false)
                }
            }
            val l2sWrap =
                """
                #!/bin/sh
                db=/var/lib/dpkg
                if [ -d "${'$'}db" ]; then
                    for f in "${'$'}db"/.l2s.*; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                    for f in "${'$'}db"/*-old "${'$'}db"/*-new; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                    for f in "${'$'}db"/.l2s.*.*; do
                        [ -f "${'$'}f" ] || continue
                        b=${'$'}{f##*/}
                        [ -e "${'$'}db/${'$'}{b%.*}" ] || rm -f "${'$'}f" 2>/dev/null
                    done
                fi
                exec "/usr/bin/${'$'}{0##*/}" "${'$'}@"
                """
                    .trimIndent() + "\n"
            val fastExec =
                """
                #!/bin/sh
                db=/var/lib/dpkg
                if [ -d "${'$'}db" ]; then
                    for f in "${'$'}db"/.l2s.*; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                    for f in "${'$'}db"/*-old "${'$'}db"/*-new; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                    for f in "${'$'}db"/.l2s.*.*; do
                        [ -f "${'$'}f" ] || continue
                        b=${'$'}{f##*/}
                        [ -e "${'$'}db/${'$'}{b%.*}" ] || rm -f "${'$'}f" 2>/dev/null
                    done
                fi
                bin="/usr/bin/${'$'}{0##*/}"
                if [ -x /usr/bin/eatmydata ] && [ "${'$'}{ANTIGRAVITY_NO_EATMYDATA:-0}" != "1" ]; then
                    exec /usr/bin/eatmydata "${'$'}bin" "${'$'}@"
                fi
                exec "${'$'}bin" "${'$'}@"
                """
                    .trimIndent() + "\n"
            listOf("dpkg", "apt", "apt-get").forEach { toolName ->
                File(usrLocalBin, toolName).apply {
                    writeText(fastExec)
                    setExecutable(true, false)
                }
            }
            linuxShimsPrepared = true
        }
    }

    private fun buildProotGuestEnvPairs(
        workDir: File,
        localDir: File,
        seccompFast: Boolean = true,
        gpuEnabled: Boolean = false,
    ): List<String> {
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        return buildList {
            addAll(
                listOf(
                    "HOME=/home",
                    "USER=root",
                    "LANG=C.UTF-8",
                    "LC_ALL=C.UTF-8",
                    "TERM=xterm-256color",
                    "COLORTERM=truecolor",
                    "DEBIAN_FRONTEND=noninteractive",
                    "APT_LISTCHANGES_FRONTEND=none",
                    "MAKEFLAGS=-j$cpuCores",
                    "CMAKE_BUILD_PARALLEL_LEVEL=$cpuCores",
                    "CARGO_BUILD_JOBS=$cpuCores",
                    "GOMAXPROCS=$cpuCores",
                    "OMP_NUM_THREADS=$cpuCores",
                    "OPENBLAS_NUM_THREADS=$cpuCores",
                    "BLIS_NUM_THREADS=$cpuCores",
                    "MKL_NUM_THREADS=$cpuCores",
                    "RAYON_NUM_THREADS=$cpuCores",
                    "TOKIO_WORKER_THREADS=$cpuCores",
                    "MALLOC_ARENA_MAX=4",
                    "NINJA_STATUS=[%f/%t] ",
                    "UV_THREADPOOL_SIZE=${if (seccompFast) cpuCores else 1}",
                    "CCACHE_DIR=/home/.ccache",
                    "TMPDIR=/tmp",
                    "XDG_RUNTIME_DIR=/tmp",
                    "GIT_TERMINAL_PROMPT=0",
                    "PAGER=cat",
                    "GIT_PAGER=cat",
                    "SYSTEMD_PAGER=cat",
                    "PIP_BREAK_SYSTEM_PACKAGES=1",
                    "PIP_PREFER_BINARY=1",
                    "PIP_ROOT_USER_ACTION=ignore",
                    "PIP_NO_INPUT=1",
                    "PIP_DISABLE_PIP_VERSION_CHECK=1",
                    "NPM_CONFIG_YES=true",
                    "CI=true",
                    "SUDO_ASKPASS=/bin/false",
                    "PYTHONUNBUFFERED=1",
                    "PYTHONIOENCODING=UTF-8",
                    "NPM_CONFIG_PREFIX=/home/.npm-global",
                    "CARGO_HOME=/home/.cargo",
                    "RUSTUP_HOME=/home/.rustup",
                    "GOPATH=/home/go",
                    "PKG_CONFIG_PATH=/usr/local/lib/pkgconfig:/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/lib/pkgconfig",
                    "PATH=/usr/lib/ccache:/usr/local/sbin:/usr/local/bin:/home/.local/bin:/home/.npm-global/bin:/home/.cargo/bin:/home/go/bin:/usr/local/go/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "LOCAL=${localDir.absolutePath}",
                    "WORKSPACE=${workDir.absolutePath}",
                    "WKDIR=${workDir.absolutePath}",
                )
            )
            val sandbox = TerminalPaths.sandboxDir(appContext)
            if (File(sandbox, "etc/ssl/certs/ca-certificates.crt").exists()) {
                add("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt")
                add("REQUESTS_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt")
                add("CURL_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt")
            }
            if (gpuEnabled) {
                add("ANTIGRAVITY_GPU_ENABLED=true")
                add("MESA_LOADER_DRIVER_OVERRIDE=zink")
                add("GALLIUM_DRIVER=zink")
                add("TU_DEBUG=noconform")
            }
        }
    }

    private fun buildProotRsProcessBuilder(workDir: File, guestCommandArgs: List<String>): ProcessBuilder? {
        installer.stageAssets()
        ensureLinuxToolchainShims()
        val localDir = TerminalPaths.localDir(appContext)
        val procStubs = TerminalPaths.procStubsDir(appContext)
        val sandbox = TerminalPaths.sandboxDir(appContext)
        val home = TerminalPaths.homeDir(appContext)
        val shmDir = File(sandbox, "tmp").apply { mkdirs() }
        val privateDir = appContext.filesDir?.parentFile
        val prootRs = TerminalPaths.prootRsBinary(appContext) ?: return null
        val prootLoader = TerminalPaths.prootRsLoader(appContext) ?: return null
        val storageAllowed = hasStorageAccess()
        val seccompFast = installer.isProotRsSeccompSupported()
        val gpuChipId = if (seccompFast) installer.detectedGpuChipId() else 0L
        val gpuEnabled = seccompFast && gpuChipId > 0L && File("/dev/kgsl-3d0").exists()
        val guestEnv = buildProotGuestEnvPairs(workDir, localDir, seccompFast = seccompFast, gpuEnabled = gpuEnabled)

        val args = mutableListOf(prootRs.absolutePath, "-r", sandbox.absolutePath)
        listOf("/system", "/vendor", "/product", "/system_ext", "/odm", "/apex", "/dev", "/proc", "/sys").forEach { mnt
            ->
            val f = File(mnt)
            if (f.exists()) args.add("--bind=${runCatching { f.canonicalPath }.getOrDefault(mnt)}")
        }
        if (gpuEnabled) {
            args.add("--bind=/dev/kgsl-3d0:/dev/dri/renderD128")
            if (File("/dev/dma_heap").exists()) {
                args.add("--bind=/dev/dma_heap")
            }
        }
        if (storageAllowed) {
            if (File("/sdcard").exists()) {
                args.add("--bind=/sdcard:/android")
                args.add("--bind=/sdcard:/home/Android")
            }
            if (File("/storage").exists()) args.add("--bind=/storage:/storage")
        }
        if (privateDir != null && privateDir.exists()) {
            args.add("--bind=${privateDir.absolutePath}:${privateDir.absolutePath}")
        }
        if (File("/proc/self/fd").exists()) {
            args.add("--bind=/proc/self/fd:/dev/fd")
        }
        val workAbs = runCatching { workDir.canonicalPath }.getOrElse { workDir.absolutePath }
        val privAbs = privateDir?.let { dir -> runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } }
        val alreadyBoundViaPrivate = !privAbs.isNullOrEmpty() && (workAbs == privAbs || workAbs.startsWith("$privAbs/"))
        val alreadyBoundViaStorage =
            storageAllowed && (workAbs.startsWith("/storage/") || workAbs.startsWith("/sdcard/"))

        if (!alreadyBoundViaPrivate && !alreadyBoundViaStorage) {
            args.add("--bind=$workAbs:$workAbs")
        }
        listOf(
                "/dev/urandom:/dev/random",
                "${home.absolutePath}:/home",
                "${home.absolutePath}:/root",
                "${shmDir.absolutePath}:/dev/shm",
                "${TerminalPaths.selinuxEmptyDir(appContext).absolutePath}:/sys/fs/selinux",
                "${File(procStubs, "cgroup").absolutePath}:/proc/1/cgroup",
                "${File(procStubs, "loadavg").absolutePath}:/proc/loadavg",
                "${File(procStubs, "stat").absolutePath}:/proc/stat",
                "${File(procStubs, "uptime").absolutePath}:/proc/uptime",
                "${File(procStubs, "version").absolutePath}:/proc/version",
                "${File(procStubs, "vmstat").absolutePath}:/proc/vmstat",
                "${File(procStubs, "cap_last_cap").absolutePath}:/proc/sys/kernel/cap_last_cap",
                "${File(procStubs, "inotify_max_user_watches").absolutePath}:/proc/sys/fs/inotify/max_user_watches",
                "${File(procStubs, "pci_devices").absolutePath}:/proc/bus/pci/devices",
                "${File(procStubs, "fips_enabled").absolutePath}:/proc/sys/crypto/fips_enabled",
            )
            .forEach { mapping -> args.add("--bind=$mapping") }

        args.addAll(listOf("-w", workDir.absolutePath, "/usr/bin/env", "-i"))
        args.addAll(guestEnv)
        args.addAll(guestCommandArgs)
        return ProcessBuilder(args).apply {
            directory(workDir)
            val env = environment()
            env["PROOT_LOADER"] = prootLoader.absolutePath
            env["PROOT_TMP_DIR"] = TerminalPaths.tmpDir(appContext).absolutePath
            if (seccompFast) {
                env.remove("PROOT_NO_SECCOMP")
            } else {
                env["PROOT_NO_SECCOMP"] = "1"
            }
            if (gpuEnabled && gpuChipId > 0L) {
                env["PROOT_GPU_CHIP"] = gpuChipId.toString()
            } else {
                env.remove("PROOT_GPU_CHIP")
            }
        }
    }

    private fun buildProotProcessBuilder(workDir: File, command: String): ProcessBuilder {
        buildProotRsProcessBuilder(workDir, listOf("/bin/bash", "--norc", "-c", command))?.let {
            return it
        }
        installer.stageAssets()
        ensureLinuxToolchainShims()
        val localDir = TerminalPaths.localDir(appContext)
        val sandbox = TerminalPaths.sandboxDir(appContext)
        val home = TerminalPaths.homeDir(appContext)
        val l2sDir = File(sandbox, ".l2s").apply { mkdirs() }
        val shmDir = File(sandbox, "tmp").apply { mkdirs() }
        val privateDir = appContext.filesDir?.parentFile
        val storageAllowed = hasStorageAccess()

        // Fallback C PRoot for non-arm64 emulators
        val guestEnv = buildProotGuestEnvPairs(workDir, localDir, seccompFast = false)
        val proot = File(TerminalPaths.binDir(appContext), "proot")
        val linker = if (File("/system/bin/linker64").exists()) "/system/bin/linker64" else "/system/bin/linker"
        val args =
            mutableListOf(
                linker,
                proot.absolutePath,
                "--kill-on-exit",
                "-0",
                "--link2symlink",
                "--sysvipc",
                "-L",
                "-r",
                sandbox.absolutePath,
                "-w",
                workDir.absolutePath,
            )
        listOf("/apex", "/odm", "/product", "/system", "/system_ext", "/vendor", "/dev", "/proc", "/sys").forEach { mnt
            ->
            val f = File(mnt)
            if (f.exists()) {
                args.add("-b")
                args.add(runCatching { f.canonicalPath }.getOrDefault(mnt))
            }
        }
        if (storageAllowed) {
            listOf("/sdcard", "/storage").forEach { mnt ->
                val f = File(mnt)
                if (f.exists()) {
                    args.add("-b")
                    args.add(mnt)
                }
            }
        }
        if (privateDir != null && privateDir.exists()) {
            args.add("-b")
            args.add(privateDir.absolutePath)
        }
        listOf(
                "${File(localDir, "stat").absolutePath}:/proc/stat",
                "${File(localDir, "vmstat").absolutePath}:/proc/vmstat",
                "${File(localDir, "fips_enabled").absolutePath}:/proc/sys/crypto/fips_enabled",
                "/dev/urandom:/dev/random",
                "${home.absolutePath}:/home",
                "${home.absolutePath}:/root",
                "${shmDir.absolutePath}:/dev/shm",
                "${workDir.absolutePath}:${workDir.absolutePath}",
            )
            .forEach { mapping ->
                args.add("-b")
                args.add(mapping)
            }
        args.addAll(listOf("/usr/bin/env", "-i"))
        args.addAll(guestEnv)
        args.addAll(listOf("/bin/bash", "--norc", "-c", command))

        return ProcessBuilder(args).apply {
            directory(workDir)
            val env = environment()
            env["PROOT_NO_SECCOMP"] = "1"
            env["PROOT_ASSUME_NEW_SECCOMP"] = "1"
            env["PROOT_F2FS_WORKAROUND"] = "1"
            env["PROOT_L2S_DIR"] = l2sDir.absolutePath
            env["PROOT_TMP_DIR"] = TerminalPaths.tmpDir(appContext).absolutePath
            env["LD_LIBRARY_PATH"] = TerminalPaths.libDir(appContext).absolutePath
            env["LOCAL"] = localDir.absolutePath
            env["EXT_HOME"] = home.absolutePath
        }
    }

    private fun buildSessionEnv(workDir: File, mode: ShellMode, startupCommand: String? = null): Array<String> {
        val localDir = TerminalPaths.localDir(appContext)
        val binDir = TerminalPaths.binDir(appContext)
        val libDir = TerminalPaths.libDir(appContext)
        val tmpDir = TerminalPaths.tmpDir(appContext)
        val prootRs = TerminalPaths.prootRsBinary(appContext)
        val prootLoader = TerminalPaths.prootRsLoader(appContext)
        val home = if (mode == ShellMode.UBUNTU_PROOT) "/home" else workDir.absolutePath
        val basePath = System.getenv("PATH").orEmpty()
        return buildList {
                add("TERM=xterm-256color")
                add("COLORTERM=truecolor")
                add("LANG=C.UTF-8")
                add("TZ=UTC")
                add("FDROID=false")
                add("DEBUG=false")
                add("HOME=$home")
                add("WKDIR=${workDir.absolutePath}")
                add("WORKSPACE=${workDir.absolutePath}")
                add("LOCAL=${localDir.absolutePath}")
                add("PRIVATE_DIR=${appContext.filesDir?.parentFile?.absolutePath.orEmpty()}")
                add("EXT_HOME=${TerminalPaths.homeDir(appContext).absolutePath}")
                add("TMP_DIR=${tmpDir.absolutePath}")
                add("TMPDIR=${tmpDir.absolutePath}")
                add("PROOT_TMP_DIR=${tmpDir.absolutePath}")
                val seccompFast = prootRs != null && prootLoader != null && installer.isProotRsSeccompSupported()
                val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
                val gpuChip = if (seccompFast) installer.detectedGpuChipId() else 0L
                val gpuEnabled = seccompFast && gpuChip > 0L && File("/dev/kgsl-3d0").exists()
                add("PROOT_RS_SECCOMP=$seccompFast")
                add("UV_THREADPOOL_SIZE=${if (seccompFast) cpuCores else 1}")
                add("ANTIGRAVITY_GPU_ENABLED=$gpuEnabled")
                if (gpuEnabled && gpuChip > 0L) {
                    add("ANTIGRAVITY_GPU_CHIP=$gpuChip")
                }
                if (!seccompFast) {
                    add("PROOT_NO_SECCOMP=1")
                    add("PROOT_ASSUME_NEW_SECCOMP=1")
                    add("PROOT_F2FS_WORKAROUND=1")
                }
                add(
                    "PROOT_L2S_DIR=${File(TerminalPaths.sandboxDir(appContext), ".l2s").apply { mkdirs() }.absolutePath}"
                )
                add("LD_LIBRARY_PATH=${libDir.absolutePath}")
                add(
                    "LINKER=${if (File("/system/bin/linker64").exists()) "/system/bin/linker64" else "/system/bin/linker"}"
                )
                add("SANDBOX=${mode == ShellMode.UBUNTU_PROOT}")
                add("HAS_STORAGE_ACCESS=${hasStorageAccess()}")
                if (prootRs != null && prootLoader != null) {
                    add("PROOT_RS_BIN=${prootRs.absolutePath}")
                    add("PROOT_LOADER=${prootLoader.absolutePath}")
                }
                if (!startupCommand.isNullOrBlank()) {
                    add("ANTIGRAVITY_CMD=$startupCommand")
                }
                add("ROOTFS_URL=${TerminalPaths.rootfsUrl()}")
                add("ROOTFS_SHA256=${TerminalPaths.rootfsSha256()}")
                add("ROOTFS_FALLBACK_URL=${TerminalPaths.rootfsFallbackUrl()}")
                add("ROOTFS_FALLBACK_SHA256=${TerminalPaths.rootfsFallbackSha256()}")
                add("PATH=$basePath:${binDir.absolutePath}")
                add("ANDROID_DATA=${System.getenv("ANDROID_DATA").orEmpty()}")
                add("ANDROID_ROOT=${System.getenv("ANDROID_ROOT").orEmpty()}")
                add("ANDROID_RUNTIME_ROOT=${System.getenv("ANDROID_RUNTIME_ROOT").orEmpty()}")
                add("ANDROID_TZDATA_ROOT=${System.getenv("ANDROID_TZDATA_ROOT").orEmpty()}")
                add("ANDROID_ART_ROOT=${System.getenv("ANDROID_ART_ROOT").orEmpty()}")
                add("ANDROID_I18N_ROOT=${System.getenv("ANDROID_I18N_ROOT").orEmpty()}")
                add("PS1=antigravity \\$ ")
            }
            .toTypedArray()
    }

    private fun appendTranscript(chunk: String) {
        val newLines = chunk.lines()
        synchronized(transcriptLock) {
            newLines.forEach { line ->
                if (transcriptBuffer.size >= maxTranscriptLines) {
                    transcriptBuffer.removeFirst()
                }
                transcriptBuffer.addLast(line)
            }
        }
    }

    @Volatile private var lastInspectMs = 0L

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
        val merged = (found + _detectedUrls.value).distinct().take(6)
        if (merged != _detectedUrls.value) {
            _detectedUrls.value = merged
        }
    }

    companion object {
        private const val SETUP_SESSION_NAME = "__antigravity_setup__"
    }
}
