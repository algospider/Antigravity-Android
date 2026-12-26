package dev.antigravity.mobile.workspace

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class WorkspaceInfo(
    val id: String,
    val name: String,
    val path: String,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = System.currentTimeMillis(),
    val isPinned: Boolean = false,
)

class WorkspaceStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val workspacesRoot: File = File(appContext.filesDir, "workspaces").apply { mkdirs() }
    val scratchDir: File = File(appContext.filesDir, "scratch").apply { mkdirs() }

    private val _workspaces = MutableStateFlow<List<WorkspaceInfo>>(emptyList())
    val workspaces: StateFlow<List<WorkspaceInfo>> = _workspaces.asStateFlow()

    private val _activeWorkspace = MutableStateFlow(seedDefaultWorkspace())
    val activeWorkspace: StateFlow<WorkspaceInfo> = _activeWorkspace.asStateFlow()

    init {
        val loaded = loadPersistedWorkspaces()
        val defaultWs = loaded.firstOrNull { it.id == DEFAULT_ID } ?: seedDefaultWorkspace()
        val merged = if (loaded.any { it.id == DEFAULT_ID }) loaded else listOf(defaultWs) + loaded
        _workspaces.value = merged.filter { File(it.path).exists() }.ifEmpty { listOf(seedDefaultWorkspace()) }

        val activeId = prefs.getString(KEY_ACTIVE_ID, null)
        _activeWorkspace.value = _workspaces.value.firstOrNull { it.id == activeId } ?: _workspaces.value.first()
        persistWorkspaces()
    }

    fun selectWorkspace(workspaceId: String) {
        val found = _workspaces.value.firstOrNull { it.id == workspaceId } ?: return
        val updated = found.copy(lastOpenedAt = System.currentTimeMillis())
        _workspaces.value = _workspaces.value.map { if (it.id == workspaceId) updated else it }
        _activeWorkspace.value = updated
        prefs.edit().putString(KEY_ACTIVE_ID, updated.id).apply()
        persistWorkspaces()
    }

    fun allocateCloneDirectory(repoNameOrUrl: String): File {
        val cleanName =
            repoNameOrUrl
                .trimEnd('/')
                .substringAfterLast('/')
                .removeSuffix(".git")
                .lowercase()
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-')
                .ifEmpty { "repo" }
        var target = File(workspacesRoot, cleanName)
        if (target.exists()) target = File(workspacesRoot, "$cleanName-${System.currentTimeMillis() % 1000}")
        return target
    }

    fun createWorkspace(name: String, seedWebDemo: Boolean = true): WorkspaceInfo {
        val cleanName = name.trim().ifEmpty { "workspace-${System.currentTimeMillis() % 10000}" }
        val slug = cleanName.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "workspace" }
        var target = File(workspacesRoot, slug)
        if (target.exists()) target = File(workspacesRoot, "$slug-${System.currentTimeMillis() % 1000}")
        target.mkdirs()
        if (seedWebDemo) {
            seedStarterFiles(target, cleanName)
        } else {
            File(target, "README.md").writeText("# $cleanName\n")
        }
        return registerDirectory(target, cleanName)
    }

    fun registerDirectory(directory: File, customName: String? = null): WorkspaceInfo {
        if (!directory.exists()) directory.mkdirs()
        val canonical = directory.canonicalFile
        val existing = _workspaces.value.firstOrNull { it.path == canonical.path }
        if (existing != null) {
            selectWorkspace(existing.id)
            return existing
        }
        val info =
            WorkspaceInfo(
                id = UUID.randomUUID().toString(),
                name = customName?.trim()?.ifEmpty { null } ?: canonical.name.ifEmpty { "Workspace" },
                path = canonical.path,
            )
        _workspaces.value = listOf(info) + _workspaces.value
        _activeWorkspace.value = info
        prefs.edit().putString(KEY_ACTIVE_ID, info.id).apply()
        persistWorkspaces()
        return info
    }

    private fun seedDefaultWorkspace(): WorkspaceInfo {
        val dir = File(workspacesRoot, "antigravity-studio").apply { mkdirs() }
        if (dir.listFiles().isNullOrEmpty()) {
            seedStarterFiles(dir, "antigravity-studio")
        }
        return WorkspaceInfo(id = DEFAULT_ID, name = "antigravity-studio", path = dir.canonicalPath, isPinned = true)
    }

    private fun seedStarterFiles(dir: File, title: String) {
        File(dir, ".gitignore").writeText("*.tmp\nnode_modules/\nbuild/\n")
        File(dir, "README.md")
            .writeText(
                """
            # $title

            Standalone Android Antigravity workspace with live Autonomous Kernel, Subagents, Artifacts, Code Editor, Shell Terminal, Built-in Browser, and MCP support.
            """
                    .trimIndent() + "\n"
            )
        File(dir, "index.html")
            .writeText(
                """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1" />
              <title>$title — Antigravity Live Canvas</title>
              <style>
                body { font-family: system-ui, sans-serif; background: #101010; color: #cccccc; margin: 0; padding: 24px; }
                .card { background: #191919; border: 1px solid #222222; border-radius: 12px; padding: 20px; max-width: 480px; }
                .pill { display: inline-block; font-size: 12px; color: #7aae66; border: 1px solid #222222; padding: 4px 10px; border-radius: 999px; }
                h1 { font-size: 20px; margin: 12px 0 8px; color: #ffffff; }
                p { font-size: 14px; line-height: 1.5; color: #9d9d9d; }
                button { margin-top: 12px; background: #007acc; color: #ffffff; border: 0; border-radius: 8px; padding: 10px 16px; font-weight: 600; }
              </style>
            </head>
            <body>
              <div class="card">
                <span class="pill">Antigravity Runtime Ready</span>
                <h1>$title</h1>
                <p id="status">Interactive WebView canvas ready for user & agent inspection.</p>
                <button id="ping-btn" onclick="document.getElementById('status').textContent = 'DOM check passed at ' + new Date().toLocaleTimeString();">Verify DOM</button>
              </div>
            </body>
            </html>
            """
                    .trimIndent() + "\n"
            )
    }

    private fun loadPersistedWorkspaces(): List<WorkspaceInfo> {
        val raw = prefs.getString(KEY_WORKSPACES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<WorkspaceInfo>>(raw) }.getOrDefault(emptyList())
    }

    private fun persistWorkspaces() {
        runCatching { prefs.edit().putString(KEY_WORKSPACES, json.encodeToString(_workspaces.value)).apply() }
    }

    companion object {
        private const val PREFS_NAME = "antigravity_workspaces_v2"
        private const val KEY_WORKSPACES = "workspaces_json"
        private const val KEY_ACTIVE_ID = "active_workspace_id"
        private const val DEFAULT_ID = "default-antigravity"
    }
}
