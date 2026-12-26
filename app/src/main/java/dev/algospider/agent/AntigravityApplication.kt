package dev.algospider.agent

import android.app.Application
import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.browser.WorkspacePreviewServer
import dev.algospider.agent.config.StudioConfigStore
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.DynamicToolHub
import dev.algospider.agent.kernel.MissionRepository
import dev.algospider.agent.llm.providers.Provider
import dev.algospider.agent.llm.providers.ProviderManager
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.WorkspaceStore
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
            OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()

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
