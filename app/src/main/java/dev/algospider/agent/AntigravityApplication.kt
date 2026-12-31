package dev.algospider.agent

import android.app.Application
import androidx.core.net.toUri
import dev.algospider.agent.browser.BrowserSessionController
import dev.algospider.agent.browser.WorkspacePreviewServer
import dev.algospider.agent.config.StudioConfigStore
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.DynamicToolHub
import dev.algospider.agent.kernel.MissionRepository
import dev.algospider.agent.llm.models.registerContentUriResolver
import dev.algospider.agent.llm.providers.ProviderManager
import dev.algospider.agent.mcp.DynamicMcpClient
import dev.algospider.agent.terminal.runtime.TerminalPaths
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.workspace.DefaultGitCliRunner
import dev.algospider.agent.workspace.GitCliOutput
import dev.algospider.agent.workspace.GitEngine
import dev.algospider.agent.workspace.WorkspaceStore
import java.io.ByteArrayOutputStream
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
                .readTimeout(180, TimeUnit.SECONDS)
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

        val mcpClient = DynamicMcpClient(httpClient = httpClient, cacheDir = File(app.cacheDir, "mcp-catalog"))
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

        val kernel =
            DynamicAgentKernel(
                providerResolver = { setting -> providerManager.getProviderByType(setting) },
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
                catalogCacheDir = File(app.cacheDir, "models-dev"),
            )

        init {
            registerContentUriResolver { rawUri ->
                if (!rawUri.startsWith("content://", ignoreCase = true)) return@registerContentUriResolver null
                runCatching {
                        val parsed = rawUri.toUri()
                        val mime = app.contentResolver.getType(parsed)
                        val maxBytes = 16 * 1024 * 1024
                        val bytes =
                            app.contentResolver.openInputStream(parsed)?.use { input ->
                                val out = ByteArrayOutputStream()
                                val buf = ByteArray(16 * 1024)
                                var total = 0
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > maxBytes) return@use null
                                    out.write(buf, 0, n)
                                }
                                out.toByteArray()
                            } ?: return@registerContentUriResolver null
                        bytes to mime
                    }
                    .getOrNull()
            }
            gitEngine.attachCliRunner { workDir, args, timeoutSeconds ->
                if (TerminalPaths.isSandboxReady(app)) {
                    val res =
                        terminalRuntime.execute(
                            command = buildGitShellCommand(args),
                            workDir = workDir,
                            timeoutSeconds = timeoutSeconds,
                            preferUbuntu = true,
                        )
                    if (res.exitCode != 127) {
                        return@attachCliRunner GitCliOutput(
                            exitCode = res.exitCode,
                            stdout = res.output,
                            stderr = res.error,
                        )
                    }
                }
                DefaultGitCliRunner.run(workDir, args, timeoutSeconds)
            }
            onWorkspaceRefreshRequested = { coordinator.refreshWorkspaceData() }
            terminalRuntime.onBackgroundProcessEvent = { notice -> kernel.notifyBackgroundProcessEvent(notice) }
        }

        fun shutdown() {
            registerContentUriResolver(null)
            coordinator.shutdown()
            kernel.shutdown()
            terminalRuntime.shutdown()
            browserController.destroy()
            mcpClient.shutdown()
            previewServer.stop()
        }
    }

    internal companion object {
        fun buildGitShellCommand(args: List<String>): String =
            if (args.isEmpty()) "git" else "git " + args.joinToString(" ") { arg -> "'${arg.replace("'", "'\"'\"'")}'" }
    }
}
