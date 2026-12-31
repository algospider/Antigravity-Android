package dev.algospider.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.terminal.runtime.TerminalSessionService
import dev.algospider.agent.ui.artifacts.ArtifactsPane
import dev.algospider.agent.ui.components.StudioTopBar
import dev.algospider.agent.ui.mission.MissionWorkspacePane
import dev.algospider.agent.ui.missioncontrol.MissionControlPane
import dev.algospider.agent.ui.settings.StudioSettingsSheet
import dev.algospider.agent.ui.setup.SetupGuideSheet
import dev.algospider.agent.ui.setup.SetupGuideStep
import dev.algospider.agent.ui.theme.AntigravityTheme
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.ui.theme.rememberWindowWidthDp
import dev.algospider.agent.ui.workbench.BrowserWorkbench
import dev.algospider.agent.ui.workbench.CodeAndGitWorkbench
import dev.algospider.agent.ui.workbench.TerminalWorkbench
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class AntigravityActivity : ComponentActivity() {

    private lateinit var coordinator: StudioCoordinator
    private var serviceBound = false

    private val terminalServiceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as? TerminalSessionService.LocalBinder
                coordinator.terminalRuntime.bindService(binder)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                coordinator.terminalRuntime.bindService(null)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coordinator = (application as AntigravityApplication).graph.coordinator
        enableEdgeToEdge()

        setContent {
            val config by coordinator.config.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val useDark =
                when (config.themeMode) {
                    StudioThemeMode.DARK -> true
                    StudioThemeMode.LIGHT -> false
                    StudioThemeMode.SYSTEM -> systemDark
                }

            LaunchedEffect(useDark) {
                val style =
                    if (useDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }

            AntigravityTheme(themeMode = config.themeMode, themePalette = config.themePalette) {
                AntigravityStudioRoot(coordinator = coordinator)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, TerminalSessionService::class.java)
        runCatching { startForegroundService(intent) }
        serviceBound = bindService(intent, terminalServiceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            runCatching { unbindService(terminalServiceConnection) }
            serviceBound = false
        }
    }
}

@Composable
private fun AntigravityStudioRoot(coordinator: StudioCoordinator) {
    val colors = LocalAntigravityColors.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    var showSettings by remember { mutableStateOf(false) }
    var showSetupGuide by remember { mutableStateOf(false) }
    var setupGuideStartStep by remember { mutableStateOf(SetupGuideStep.WELCOME) }
    var initialGuideChecked by remember { mutableStateOf(false) }

    val config by coordinator.config.collectAsState()
    val isConfigLoaded by coordinator.isConfigLoaded.collectAsState()

    val runtimePermLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            coordinator.refreshPermissions(context)
        }

    LaunchedEffect(Unit) { coordinator.refreshPermissions(context) }

    LaunchedEffect(isConfigLoaded, config.hasCompletedSetupGuide) {
        if (isConfigLoaded && !initialGuideChecked) {
            initialGuideChecked = true
            if (!config.hasCompletedSetupGuide) {
                setupGuideStartStep = SetupGuideStep.WELCOME
                showSetupGuide = true
            } else {
                val missing = AndroidPermissionsManager.missingRuntimePermissionsForPrompt(context)
                if (missing.isNotEmpty()) {
                    runtimePermLauncher.launch(missing)
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                coordinator.refreshPermissions(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isDesktopLayout = rememberWindowWidthDp() >= 720.dp

    val workspaces by coordinator.workspaceStore.workspaces.collectAsState()
    val activeWorkspace by coordinator.workspaceStore.activeWorkspace.collectAsState()
    val missions by coordinator.missions.collectAsState()
    val activeMission by coordinator.activeMission.collectAsState()
    val runningMissionsCount = remember(missions) { missions.count { it.isRunning } }
    val activeMissionId by coordinator.activeMissionId.collectAsState()
    val needsYouGates by coordinator.needsYouGates.collectAsState()
    val activeDestination by coordinator.activeDestination.collectAsState()
    val desktopDockPanel by coordinator.desktopDockPanel.collectAsState()
    val showDesktopDock by coordinator.showDesktopDock.collectAsState()
    val gitSummary by coordinator.gitSummary.collectAsState()
    val terminalTabs by coordinator.terminalRuntime.tabs.collectAsState()
    val browserState by coordinator.browserController.state.collectAsState()
    val selectedArtifact by coordinator.selectedArtifact.collectAsState()
    val toastBanner by coordinator.toastBanner.collectAsState()
    val returnToSetupStep by coordinator.returnToSetupGuideStep.collectAsState()

    LaunchedEffect(returnToSetupStep) {
        val stepIdx = returnToSetupStep
        if (stepIdx != null) {
            setupGuideStartStep = SetupGuideStep.entries[stepIdx.coerceIn(0, SetupGuideStep.entries.lastIndex)]
            showSetupGuide = true
            coordinator.consumeReturnToSetupGuide()
        }
    }

    LaunchedEffect(toastBanner) {
        if (toastBanner != null) {
            delay(3600)
            coordinator.clearToastBanner()
        }
    }

    BackHandler(
        enabled =
            drawerState.isOpen ||
                showSetupGuide ||
                showSettings ||
                (!isDesktopLayout && activeDestination != StudioDestination.MISSION)
    ) {
        when {
            showSetupGuide -> {
                coordinator.completeSetupGuide()
                showSetupGuide = false
            }
            showSettings -> showSettings = false
            drawerState.isOpen -> scope.launch { drawerState.close() }
            !isDesktopLayout && activeDestination != StudioDestination.MISSION ->
                coordinator.selectDestination(StudioDestination.MISSION)
        }
    }

    val missionControlContent: @Composable () -> Unit = {
        MissionControlPane(
            workspaces = workspaces,
            activeWorkspace = activeWorkspace,
            missions = missions,
            activeMissionId = activeMissionId,
            needsYouGates = needsYouGates,
            onSelectWorkspace = {
                coordinator.switchWorkspace(it)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onCreateWorkspace = { name, seedWeb ->
                coordinator.createWorkspace(name, seedWeb)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onCloneRepo = { url ->
                coordinator.cloneGitWorkspace(url)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onOpenLocalFolder = { path ->
                coordinator.registerLocalPath(path)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onImportSafTree = { uri ->
                coordinator.importSafFolderAsWorkspace(context, uri)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onCopyWorkspaceToNative = { ws ->
                coordinator.copySharedWorkspaceToNative(ws)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onCreateMission = {
                coordinator.createNewMission()
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onSelectMission = {
                coordinator.selectMission(it)
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
            onPinMission = coordinator::togglePinMission,
            onDeleteMission = coordinator::deleteMission,
            onResolveGate = coordinator::resolveGate,
            onJumpToMission = { mId ->
                missions.firstOrNull { it.id == mId }?.let { coordinator.selectMission(it) }
                if (!isDesktopLayout) scope.launch { drawerState.close() }
            },
        )
    }

    val shellScaffold: @Composable () -> Unit = {
        Box(modifier = Modifier.fillMaxSize().background(colors.canvas).statusBarsPadding()) {
            Column(modifier = Modifier.fillMaxSize()) {
                StudioTopBar(
                    workspaceName = activeWorkspace.name,
                    missionTitle = activeMission?.title ?: "Botix Mission",
                    missionStatus = activeMission?.statusLabel ?: "Idle",
                    isRunning = activeMission?.isRunning == true,
                    runningMissionsCount = runningMissionsCount,
                    needsYouCount = needsYouGates.size,
                    terminalTabCount = terminalTabs.size,
                    artifactCount = activeMission?.artifacts?.size ?: 0,
                    changesCount = gitSummary?.changes?.size ?: 0,
                    browserIsAgentActive =
                        browserState.controlMode == dev.algospider.agent.browser.BrowserControlMode.AGENT_ACTIVE,
                    isDesktopLayout = isDesktopLayout,
                    activeDestination = activeDestination,
                    desktopDockPanel = desktopDockPanel,
                    showDesktopDock = showDesktopDock,
                    onOpenMissionControl = { scope.launch { drawerState.open() } },
                    onSelectDestination = coordinator::selectDestination,
                    onSelectDesktopDock = coordinator::selectDesktopDock,
                    onToggleDesktopDock = coordinator::toggleDesktopDock,
                    onOpenSetupGuide = {
                        setupGuideStartStep = SetupGuideStep.WELCOME
                        showSetupGuide = true
                    },
                    onOpenSettings = { showSettings = true },
                )

                if (isDesktopLayout) {
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        Box(modifier = Modifier.width(276.dp).fillMaxHeight()) { missionControlContent() }
                        VerticalDivider(color = colors.border)
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            MissionWorkspacePane(
                                coordinator = coordinator,
                                isDesktopLayout = true,
                                onOpenSettings = { showSettings = true },
                                onOpenSetupGuide = { step ->
                                    setupGuideStartStep = step
                                    showSetupGuide = true
                                },
                            )
                        }
                        if (showDesktopDock) {
                            VerticalDivider(color = colors.border)
                            Box(modifier = Modifier.weight(0.92f).fillMaxHeight()) {
                                when (desktopDockPanel) {
                                    DockPanel.CODE_AND_GIT ->
                                        CodeAndGitWorkbench(coordinator = coordinator, isDesktopLayout = true)
                                    DockPanel.TERMINAL ->
                                        TerminalWorkbench(coordinator = coordinator, isDesktopLayout = true)
                                    DockPanel.BROWSER -> BrowserWorkbench(coordinator = coordinator)
                                    DockPanel.ARTIFACTS ->
                                        ArtifactsPane(
                                            artifacts = activeMission?.artifacts.orEmpty(),
                                            selectedArtifact = selectedArtifact,
                                            onSelectArtifact = { coordinator.openArtifact(it, isTablet = true) },
                                            onExecutePlan = coordinator::executeArtifactPlan,
                                            onRunCommandInTerminal = coordinator::sendCodeToTerminal,
                                        )
                                }
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (activeDestination) {
                            StudioDestination.MISSION ->
                                MissionWorkspacePane(
                                    coordinator = coordinator,
                                    isDesktopLayout = false,
                                    onOpenSettings = { showSettings = true },
                                    onOpenSetupGuide = { step ->
                                        setupGuideStartStep = step
                                        showSetupGuide = true
                                    },
                                )
                            StudioDestination.WORKBENCH ->
                                CodeAndGitWorkbench(coordinator = coordinator, isDesktopLayout = false)
                            StudioDestination.TERMINAL ->
                                TerminalWorkbench(coordinator = coordinator, isDesktopLayout = false)
                            StudioDestination.BROWSER -> BrowserWorkbench(coordinator = coordinator)
                            StudioDestination.ARTIFACTS ->
                                ArtifactsPane(
                                    artifacts = activeMission?.artifacts.orEmpty(),
                                    selectedArtifact = selectedArtifact,
                                    onSelectArtifact = { coordinator.openArtifact(it, isTablet = false) },
                                    onExecutePlan = coordinator::executeArtifactPlan,
                                    onRunCommandInTerminal = coordinator::sendCodeToTerminal,
                                )
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = !toastBanner.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 62.dp, start = 16.dp, end = 16.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.sidebarElevated,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.6f)),
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier =
                            Modifier.clickable { coordinator.clearToastBanner() }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = toastBanner.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                        )
                        IconButton(onClick = coordinator::clearToastBanner, modifier = Modifier.size(48.dp)) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Dismiss",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    if (isDesktopLayout) {
        shellScaffold()
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(drawerContainerColor = colors.sidebar, modifier = Modifier.widthIn(max = 316.dp)) {
                    missionControlContent()
                }
            },
        ) {
            shellScaffold()
        }
    }

    if (showSettings) {
        StudioSettingsSheet(
            coordinator = coordinator,
            onOpenSetupGuide = {
                setupGuideStartStep = SetupGuideStep.WELCOME
                showSetupGuide = true
            },
            onDismiss = { showSettings = false },
        )
    }

    if (showSetupGuide) {
        SetupGuideSheet(
            coordinator = coordinator,
            initialStep = setupGuideStartStep,
            onOpenSettings = { showSettings = true },
            onHideTemporarily = { showSetupGuide = false },
            onDismiss = { showSetupGuide = false },
        )
    }
}
