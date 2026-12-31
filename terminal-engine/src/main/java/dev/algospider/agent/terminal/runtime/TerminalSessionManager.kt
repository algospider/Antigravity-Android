package dev.algospider.agent.terminal.runtime

import dev.algospider.agent.terminal.pty.TerminalSession
import dev.algospider.agent.terminal.view.TerminalView
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Thread-safe registry for interactive PTY terminal tabs, active tab selection, and screen revision notifications. */
internal class TerminalSessionManager {

    private val sessions = ConcurrentHashMap<String, TerminalSession>()
    private var attachedView: WeakReference<TerminalView>? = null
    private var serviceBinder: TerminalSessionService.LocalBinder? = null

    private val _tabs = MutableStateFlow<List<TerminalTabInfo>>(emptyList())
    val tabs: StateFlow<List<TerminalTabInfo>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    private val _screenRevision = MutableStateFlow(0)
    val screenRevision: StateFlow<Int> = _screenRevision.asStateFlow()

    fun attachView(view: TerminalView) {
        attachedView = WeakReference(view)
    }

    fun getAttachedView(): TerminalView? = attachedView?.get()

    fun bindService(binder: TerminalSessionService.LocalBinder?) {
        serviceBinder = binder
        val svc = binder?.getService() ?: return
        sessions.forEach { (id, session) -> if (session.isRunning) svc.trackSession(id, session) }
    }

    fun updateActiveMissions(count: Int, summary: String? = null) {
        serviceBinder?.getService()?.updateActiveMissions(count, summary)
    }

    fun getActiveSession(): TerminalSession? = _activeTabId.value?.let { sessions[it] }

    fun getSession(tabId: String): TerminalSession? = sessions[tabId]

    fun sessionCount(): Int = sessions.size

    fun findBySession(session: TerminalSession): Map.Entry<String, TerminalSession>? =
        sessions.entries.firstOrNull { it.value === session }

    fun register(id: String, title: String, mode: ShellMode, workDir: String, session: TerminalSession) {
        sessions[id] = session
        _activeTabId.value = id
        _tabs.update { current -> current + TerminalTabInfo(id = id, title = title, mode = mode, workDir = workDir) }
        serviceBinder?.getService()?.trackSession(id, session)
        attachedView?.get()?.let { view ->
            view.attachSession(session)
            view.onScreenUpdated()
        }
    }

    fun selectTab(tabId: String): Boolean {
        val session = sessions[tabId] ?: return false
        _activeTabId.value = tabId
        attachedView?.get()?.let { view ->
            view.attachSession(session)
            view.onScreenUpdated()
        }
        return true
    }

    fun closeTab(tabId: String): String? {
        val removed = sessions.remove(tabId)
        val svc = serviceBinder?.getService()
        if (svc != null) {
            // untrackSession calls finishIfRunning() on the tracked instance; avoid double termination.
            svc.untrackSession(tabId)
            if (removed != null && removed.isRunning) {
                runCatching { removed.finishIfRunning() }
            }
        } else {
            removed?.finishIfRunning()
        }
        _tabs.update { current -> current.filterNot { it.id == tabId } }
        if (_activeTabId.value == tabId) {
            val nextId = _tabs.value.lastOrNull()?.id
            _activeTabId.value = nextId
            if (nextId != null) {
                selectTab(nextId)
            }
            return nextId
        }
        return _activeTabId.value
    }

    fun renameTab(tabId: String, newTitle: String) {
        val clean = newTitle.trim().take(28)
        if (clean.isEmpty()) return
        sessions[tabId]?.mSessionName = clean
        _tabs.update { current -> current.map { if (it.id == tabId) it.copy(title = clean) else it } }
    }

    fun markSessionSetupReady(tabId: String) {
        sessions[tabId]?.mSessionName = "ubuntu"
        _tabs.update { current ->
            current.map { if (it.id == tabId && it.title == "ubuntu-setup") it.copy(title = "ubuntu") else it }
        }
    }

    fun updatePtsIfMissing(tabId: String, pts: String) {
        _tabs.update { current ->
            current.map { if (it.id == tabId && it.ptsDevice == null) it.copy(ptsDevice = pts) else it }
        }
    }

    fun markFinished(tabId: String, exitCode: Int) {
        _tabs.update { current ->
            current.map { if (it.id == tabId) it.copy(isRunning = false, exitCode = exitCode) else it }
        }
    }

    fun bumpScreenRevision() {
        _screenRevision.update { it + 1 }
    }

    fun shutdownAll() {
        val svc = serviceBinder?.getService()
        sessions.keys.toList().forEach { id ->
            val s = sessions.remove(id)
            svc?.untrackSession(id)
            runCatching { s?.finishIfRunning() }
        }
        _tabs.value = emptyList()
        _activeTabId.value = null
    }
}
