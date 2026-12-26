package dev.antigravity.mobile

import android.app.Application
import dev.antigravity.mobile.browser.BrowserSessionController
import dev.antigravity.mobile.browser.WorkspacePreviewServer
import dev.antigravity.mobile.config.StudioConfigStore
import dev.antigravity.mobile.kernel.DynamicAgentKernel
import dev.antigravity.mobile.kernel.DynamicToolHub
import dev.antigravity.mobile.kernel.MissionRepository
import dev.antigravity.mobile.llm.providers.Provider
import dev.antigravity.mobile.llm.providers.ProviderManager
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.mcp.DynamicMcpClient
import dev.antigravity.mobile.terminal.runtime.TerminalRuntime
import dev.antigravity.mobile.workspace.GitEngine
import dev.antigravity.mobile.workspace.WorkspaceStore
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

class AntigravityApplication : Application() {

    lateinit var graph: StudioGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = StudioGraph(this)
    }

    class StudioGraph(app: Application) {
        val httpClient: OkHttpClient =
            OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(5, TimeUnit.MINUTES).build()

        val configStore = StudioConfigStore(app)
        val workspaceStore = WorkspaceStore(app)
        val gitEngine = GitEngine()

        val terminalRuntime =
            TerminalRuntime(
                context = app,
                httpClient = httpClient,
                activeWorkspaceProvider = { File(workspaceStore.activeWorkspace.value.path) },
            )

        val previewServer =
            WorkspacePreviewServer(workspaceRootProvider = { File(workspaceStore.activeWorkspace.value.path) })

        val browserController = BrowserSessionController(context = app, previewServer = previewServer)

        val mcpClient = DynamicMcpClient(httpClient = httpClient)
        val providerManager = ProviderManager(client = httpClient, context = app)
        val missionRepo = MissionRepository(contextDir = app.filesDir)

        private var onWorkspaceRefreshRequested: () -> Unit = {}

        val toolHub =
            DynamicToolHub(
                workspaceRootProvider = { File(workspaceStore.activeWorkspace.value.path) },
                terminalRuntime = terminalRuntime,
                browserController = browserController,
                gitEngine = gitEngine,
                mcpClient = mcpClient,
                httpClient = httpClient,
                onWorkspaceMutated = { onWorkspaceRefreshRequested() },
            )

        @Suppress("UNCHECKED_CAST")
        val kernel =
            DynamicAgentKernel(
                providerResolver = { setting ->
                    providerManager.getProviderByType(setting) as Provider<ProviderSetting>
                },
                missionRepo = missionRepo,
                toolHub = toolHub,
                workspaceRootProvider = { File(workspaceStore.activeWorkspace.value.path) },
                gitEngine = gitEngine,
                terminalRuntime = terminalRuntime,
                browserController = browserController,
                mcpClient = mcpClient,
            )

        val coordinator =
            StudioCoordinator(
                configStore = configStore,
                workspaceStore = workspaceStore,
                gitEngine = gitEngine,
                terminalRuntime = terminalRuntime,
                browserController = browserController,
                mcpClient = mcpClient,
                providerManager = providerManager,
                missionRepo = missionRepo,
                kernel = kernel,
            )

        init {
            onWorkspaceRefreshRequested = { coordinator.refreshWorkspaceData() }
        }
    }
}
