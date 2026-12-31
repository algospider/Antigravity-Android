package dev.algospider.agent.ui.workbench

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.terminal.pty.TerminalSession
import dev.algospider.agent.terminal.runtime.LinuxToolchainPreset
import dev.algospider.agent.terminal.runtime.SandboxStatus
import dev.algospider.agent.terminal.runtime.ShellMode
import dev.algospider.agent.terminal.runtime.TerminalDiagnosticKind
import dev.algospider.agent.terminal.runtime.TerminalRuntime
import dev.algospider.agent.terminal.runtime.TranscriptSearchMatch
import dev.algospider.agent.terminal.view.TerminalView
import dev.algospider.agent.terminal.view.TerminalViewClient
import dev.algospider.agent.ui.components.RunModuleTargetDialog
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.ui.theme.rememberWindowWidthDp
import dev.algospider.agent.workspace.LocalStoragePaths
import dev.algospider.agent.workspace.StorageTier
import kotlin.math.roundToInt

@Composable
fun TerminalWorkbench(coordinator: StudioCoordinator, isDesktopLayout: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalAntigravityColors.current
    val context = LocalContext.current
    val runtime = coordinator.terminalRuntime

    val tabs by runtime.tabs.collectAsState()
    val activeTabId by runtime.activeTabId.collectAsState()
    val preferredMode by runtime.preferredMode.collectAsState()
    val sandboxStatus by runtime.sandboxStatus.collectAsState()
    val sandboxMsg by runtime.sandboxStatusMessage.collectAsState()
    val backendSummary by runtime.backendSummary.collectAsState()
    val detectedUrls by runtime.detectedUrls.collectAsState()
    val backgroundServers by runtime.backgroundServers.collectAsState()
    val activeWorkspace by coordinator.workspaceStore.activeWorkspace.collectAsState()
    val permissionSnap by coordinator.permissions.collectAsState()
    val pendingSetupTask by coordinator.pendingSetupTask.collectAsState()
    val installedToolchains by runtime.installedToolchains.collectAsState()
    val shellDiagnostics by runtime.shellDiagnostics.collectAsState()
    val failureDiagnosis by runtime.lastFailureDiagnosis.collectAsState()
    val storageAccessGranted by runtime.storageAccessGranted.collectAsState()
    val failedShellCount = remember(shellDiagnostics) { shellDiagnostics.count { it.failed } }

    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var diagnosticsOnlyFailures by remember { mutableStateOf(true) }

    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    var shiftSticky by remember { mutableStateOf(false) }
    var showExtraSymbolRow by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var searchMatches by remember { mutableStateOf<List<TranscriptSearchMatch>>(emptyList()) }
    var matchCursor by remember { mutableIntStateOf(0) }
    var showRunModuleDialog by remember { mutableStateOf(false) }
    var showNewTabMenu by remember { mutableStateOf(false) }
    var showToolchainMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var renameTargetId by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var expandedServerId by remember { mutableStateOf<String?>(null) }

    val windowWidthDp = rememberWindowWidthDp()
    var fontScale by remember { mutableFloatStateOf(if (windowWidthDp >= 600.dp) 12.5f else 9.5f) }
    var appliedFontPx by remember { mutableIntStateOf(0) }
    var appliedDarkTheme by remember { mutableStateOf<Boolean?>(null) }
    var lastAttachedTabId by remember { mutableStateOf<String?>(null) }

    val client =
        remember(runtime) {
            object : TerminalViewClient {
                override fun onScale(scale: Float): Float {
                    val clamped = scale.coerceIn(0.6f, 2.2f)
                    return clamped
                }

                override fun onSingleTapUp(e: MotionEvent) {
                    runtime.focusAndShowKeyboard(restartInput = false)
                }

                override fun shouldBackButtonBeMappedToEscape(): Boolean = true

                override fun shouldEnforceCharBasedInput(): Boolean = true

                override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

                override fun isTerminalViewSelected(): Boolean = true

                override fun copyModeChanged(copyMode: Boolean) {}

                override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false

                override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false

                override fun onLongPress(event: MotionEvent): Boolean = false

                override fun readControlKey(): Boolean = ctrlSticky

                override fun readAltKey(): Boolean = altSticky

                override fun readShiftKey(): Boolean = shiftSticky

                override fun readFnKey(): Boolean = false

                override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
                    if (ctrlSticky && codePoint in 'a'.code..'z'.code) {
                        session.write(byteArrayOf((codePoint - 'a'.code + 1).toByte()), 0, 1)
                        ctrlSticky = false
                        return true
                    }
                    if (ctrlSticky && codePoint in 'A'.code..'Z'.code) {
                        session.write(byteArrayOf((codePoint - 'A'.code + 1).toByte()), 0, 1)
                        ctrlSticky = false
                        return true
                    }
                    return false
                }

                override fun onEmulatorSet() {}

                override fun logError(tag: String, message: String) {}

                override fun logWarn(tag: String, message: String) {}

                override fun logInfo(tag: String, message: String) {}

                override fun logDebug(tag: String, message: String) {}

                override fun logVerbose(tag: String, message: String) {}

                override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}

                override fun logStackTrace(tag: String, e: Exception) {}
            }
        }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas).navigationBarsPadding().imePadding()) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
            val activeTab = tabs.firstOrNull { it.id == activeTabId }
            val activeBackendLabel =
                when (activeTab?.mode) {
                    ShellMode.HOST_SH -> "${backendSummary.substringBefore(" · ")} · host sh"
                    else -> backendSummary
                }

            // Row 1: Session Tabs + New Tab (+) | Linux Tools / Setup + Run + Overflow (⋮)
            Row(
                modifier =
                    Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { tab ->
                        val active = tab.id == activeTabId
                        val dotColor =
                            when {
                                tab.isRunning -> colors.success
                                tab.exitCode == 0 -> colors.mutedForeground
                                else -> colors.error
                            }
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = if (active) colors.card else colors.sidebarElevated,
                            border = BorderStroke(1.dp, if (active) colors.accent else colors.border),
                            onClick = { runtime.selectTab(tab.id) },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                                Text(
                                    text =
                                        if (!tab.isRunning && tab.exitCode != null) "${tab.title} (${tab.exitCode})"
                                        else tab.title,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (active) colors.foreground else colors.mutedForeground,
                                )
                                if (active) {
                                    IconButton(
                                        onClick = {
                                            renameTargetId = tab.id
                                            renameDraft = tab.title
                                        },
                                        modifier = Modifier.size(18.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.Edit,
                                            "Rename tab",
                                            tint = colors.mutedForeground,
                                            modifier = Modifier.size(11.dp),
                                        )
                                    }
                                }
                                if (tabs.size > 1) {
                                    IconButton(
                                        onClick = { runtime.closeTab(tab.id) },
                                        modifier = Modifier.size(18.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.Close,
                                            "Close tab",
                                            tint = colors.mutedForeground,
                                            modifier = Modifier.size(12.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Box {
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.sidebarElevated,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = { showNewTabMenu = true },
                        ) {
                            Box(modifier = Modifier.padding(5.dp), contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Outlined.Add,
                                    "New shell tab",
                                    tint = colors.foreground,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                        DropdownMenu(expanded = showNewTabMenu, onDismissRequest = { showNewTabMenu = false }) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (sandboxStatus == SandboxStatus.READY) "New Ubuntu Linux Tab (proot-rs)"
                                        else "Install & Start Ubuntu Linux"
                                    )
                                },
                                onClick = {
                                    if (sandboxStatus == SandboxStatus.READY)
                                        runtime.createTab(mode = ShellMode.UBUNTU_PROOT)
                                    else runtime.installUbuntuSandbox()
                                    showNewTabMenu = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("New Host Shell (sh)") },
                                onClick = {
                                    runtime.createTab(mode = ShellMode.HOST_SH)
                                    showNewTabMenu = false
                                },
                            )
                            if (sandboxStatus == SandboxStatus.READY || sandboxStatus == SandboxStatus.FAILED) {
                                DropdownMenuItem(
                                    text = { Text("Repair / Reinstall Ubuntu Sandbox") },
                                    onClick = {
                                        runtime.resetAndReinstallSandbox()
                                        showNewTabMenu = false
                                    },
                                )
                            }
                        }
                    }
                }

                if (sandboxStatus == SandboxStatus.READY) {
                    Box {
                        ShellModeChip("Tools ▾", false) { showToolchainMenu = true }
                        DropdownMenu(expanded = showToolchainMenu, onDismissRequest = { showToolchainMenu = false }) {
                            LinuxToolchainPreset.entries.forEach { preset ->
                                val isInstalled = preset in installedToolchains
                                DropdownMenuItem(
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    preset.label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = colors.foreground,
                                                )
                                                if (isInstalled) {
                                                    Text(
                                                        "✓ Installed",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp,
                                                        color = colors.success,
                                                    )
                                                }
                                            }
                                            Text(
                                                preset.subtitle,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.secondaryForeground,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    },
                                    onClick = {
                                        runtime.installLinuxDevTools(preset)
                                        showToolchainMenu = false
                                    },
                                )
                            }
                        }
                    }
                } else {
                    ShellModeChip("Setup Linux", false) { runtime.setPreferredMode(ShellMode.UBUNTU_PROOT) }
                }

                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = colors.success.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                    onClick = { showRunModuleDialog = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            Icons.Outlined.RocketLaunch,
                            "Run module",
                            tint = colors.success,
                            modifier = Modifier.size(12.dp),
                        )
                        Text("Run", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }

                Box {
                    IconButton(onClick = { showOverflowMenu = true }, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Icons.Outlined.MoreVert,
                            "Terminal options",
                            tint = colors.secondaryForeground,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    DropdownMenu(expanded = showOverflowMenu, onDismissRequest = { showOverflowMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Copy Visible") },
                            onClick = {
                                runtime.copyActiveSelectionOrVisible()
                                showOverflowMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Show Keyboard") },
                            onClick = {
                                runtime.focusAndShowKeyboard(restartInput = true)
                                showOverflowMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Clear Screen") },
                            onClick = {
                                runtime.clearActiveSessionScreen()
                                showOverflowMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Scroll to Bottom") },
                            onClick = {
                                runtime.scrollActiveToBottom()
                                showOverflowMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Zoom In Text") },
                            onClick = {
                                fontScale = (fontScale + 1f).coerceAtMost(18f)
                                showOverflowMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (failedShellCount > 0) "Shell Logs ($failedShellCount errors)" else "Shell Logs"
                                )
                            },
                            onClick = {
                                showOverflowMenu = false
                                showDiagnosticsDialog = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Zoom Out Text") },
                            onClick = {
                                fontScale = (fontScale - 1f).coerceAtLeast(7f)
                                showOverflowMenu = false
                            },
                        )
                        if (sandboxStatus == SandboxStatus.READY) {
                            DropdownMenuItem(
                                text = { Text("GPU & CPU Hardware Probe") },
                                onClick = {
                                    showOverflowMenu = false
                                    val cmd =
                                        "echo \"CPU cores: \$(nproc)\"; " +
                                            "lscpu 2>/dev/null | head -n 12 || cat /proc/cpuinfo | head -n 20; " +
                                            "echo '--- DRI & DMA Heap ---'; " +
                                            "ls -la /dev/dri /dev/dma_heap 2>/dev/null || true; " +
                                            "echo '--- Vulkan / OpenCL ---'; " +
                                            "(command -v vulkaninfo >/dev/null && vulkaninfo --summary) 2>/dev/null || " +
                                            "echo 'Tip: open Tools -> GPU & Vulkan Compute to install vulkaninfo & Turnip/Zink drivers'"
                                    runtime.runInInteractiveTab(cmd, title = "hw-probe", preferUbuntu = true)
                                },
                            )
                        }
                        if (permissionSnap?.storageGranted == false || !storageAccessGranted) {
                            DropdownMenuItem(
                                text = { Text("Grant /sdcard Storage Access") },
                                onClick = {
                                    showOverflowMenu = false
                                    AndroidPermissionsManager.openAllFilesAccessSettings(context)
                                },
                            )
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.border)

            if (pendingSetupTask != null) {
                val task = pendingSetupTask!!
                val bannerTint = if (task.isRunning) colors.accent else colors.warning
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(bannerTint.copy(alpha = 0.12f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text =
                            if (task.isRunning) {
                                "Setup running: ${task.label} · Auto-returning when complete"
                            } else {
                                "${task.label} finished (exit ${task.exitCode ?: -1}) · Inspect output above"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.foreground,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = bannerTint,
                        onClick = { coordinator.returnToSetupGuideFromTerminal(isDesktopLayout) },
                    ) {
                        Text(
                            text = "Back to Setup",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onAccent,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                    if (!task.isRunning) {
                        IconButton(
                            onClick = { coordinator.dismissPendingSetupTask() },
                            modifier = Modifier.size(22.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = "Dismiss",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            val privateRoot = remember(context) { context.filesDir?.parentFile?.absolutePath }
            val activeWorkspaceTier =
                remember(activeWorkspace.path, privateRoot) {
                    LocalStoragePaths.classifyStorageTier(activeWorkspace.path, privateRoot)
                }
            val activeDiag = failureDiagnosis
            if (activeDiag != null) {
                val diagTint =
                    when (activeDiag.kind) {
                        TerminalDiagnosticKind.PHANTOM_PROCESS_KILLED,
                        TerminalDiagnosticKind.CACHE_EVICTION_OR_SIGBUS,
                        TerminalDiagnosticKind.RESTRICTED_ANDROID_DATA -> colors.error
                        else -> colors.warning
                    }
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(diagTint.copy(alpha = 0.12f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = activeDiag.title,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = activeDiag.detail,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.sp,
                            color = colors.secondaryForeground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    when (activeDiag.kind) {
                        TerminalDiagnosticKind.PHANTOM_PROCESS_KILLED -> {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = diagTint,
                                onClick = {
                                    AndroidPermissionsManager.launchIntentSafely(
                                        context,
                                        AndroidPermissionsManager.createDeveloperOptionsIntent(context),
                                        AndroidPermissionsManager.createAppDetailsIntent(context),
                                    )
                                },
                            ) {
                                Text(
                                    text = "Dev Options",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onAccent,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                        TerminalDiagnosticKind.STORAGE_PERMISSION_DENIED -> {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = diagTint,
                                onClick = { AndroidPermissionsManager.openAllFilesAccessSettings(context) },
                            ) {
                                Text(
                                    text = "Grant Access",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.canvas,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                            if (activeWorkspaceTier != StorageTier.APP_PRIVATE_POSIX) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.card,
                                    border = BorderStroke(1.dp, colors.border),
                                    onClick = { coordinator.copySharedWorkspaceToNative(activeWorkspace) },
                                ) {
                                    Text(
                                        text = "Copy POSIX",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.foreground,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                        TerminalDiagnosticKind.FUSE_NOEXEC,
                        TerminalDiagnosticKind.FUSE_POSIX_UNSUPPORTED,
                        TerminalDiagnosticKind.RESTRICTED_ANDROID_DATA -> {
                            if (activeWorkspaceTier != StorageTier.APP_PRIVATE_POSIX) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = diagTint,
                                    onClick = { coordinator.copySharedWorkspaceToNative(activeWorkspace) },
                                ) {
                                    Text(
                                        text = "Copy to POSIX",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.canvas,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                        TerminalDiagnosticKind.CACHE_EVICTION_OR_SIGBUS -> {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = diagTint,
                                onClick = { runtime.createTab() },
                            ) {
                                Text(
                                    text = "New Shell",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onAccent,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                    IconButton(onClick = { runtime.clearFailureDiagnosis() }, modifier = Modifier.size(24.dp)) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "Dismiss diagnostic",
                            tint = colors.mutedForeground,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            } else if (!storageAccessGranted && activeWorkspaceTier != StorageTier.APP_PRIVATE_POSIX) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.warning.copy(alpha = 0.10f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text =
                            "Shared storage '${activeWorkspace.name}' requires All Files Access or copying to POSIX.",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.foreground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.warning,
                        onClick = { AndroidPermissionsManager.openAllFilesAccessSettings(context) },
                    ) {
                        Text(
                            text = "Grant Access",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.canvas,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.border),
                        onClick = { coordinator.copySharedWorkspaceToNative(activeWorkspace) },
                    ) {
                        Text(
                            text = "Copy POSIX",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.foreground,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            // Row 2: High-Frequency Utilities (Mode Switch, Logs, Find, Paste, @terminal) + Active Telemetry
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.sidebarElevated)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ShellModeChip(
                    if (preferredMode == ShellMode.UBUNTU_PROOT) "Ubuntu" else "Host sh",
                    selected = preferredMode == ShellMode.UBUNTU_PROOT,
                ) {
                    val next =
                        if (preferredMode == ShellMode.UBUNTU_PROOT) ShellMode.HOST_SH else ShellMode.UBUNTU_PROOT
                    runtime.setPreferredMode(next)
                }
                UtilityChip(
                    label = if (failedShellCount > 0) "Logs ($failedShellCount err)" else "Logs",
                    icon = null,
                    active = showDiagnosticsDialog,
                ) {
                    showDiagnosticsDialog = true
                }
                UtilityChip("Find", Icons.Outlined.Search, active = showFindBar) {
                    showFindBar = !showFindBar
                    if (!showFindBar) {
                        findQuery = ""
                        searchMatches = emptyList()
                        runtime.focusAndShowKeyboard(restartInput = true)
                    }
                }
                UtilityChip("Paste", Icons.Outlined.ContentPaste) { runtime.pasteFromClipboard() }
                UtilityChip("@terminal", Icons.AutoMirrored.Outlined.Send, active = false) {
                    coordinator.attachTerminalOutput()
                }
                if (activeTab != null && !activeTab.isRunning) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentMuted,
                        onClick = { runtime.restartTab(activeTab.id) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Outlined.Refresh, null, tint = colors.accent, modifier = Modifier.size(12.dp))
                            Text("Restart", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                        }
                    }
                }
                val compactBackend = activeBackendLabel.substringBefore(" (").ifBlank { activeBackendLabel }.take(24)
                Surface(shape = RoundedCornerShape(999.dp), color = colors.card) {
                    Text(
                        text = listOfNotNull(compactBackend, activeTab?.ptsDevice).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = colors.secondaryForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Toggleable Find-in-Transcript bar
        AnimatedVisibility(visible = showFindBar) {
            Row(
                modifier =
                    Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = findQuery,
                    onValueChange = { q ->
                        findQuery = q
                        searchMatches = runtime.searchTranscript(q)
                        matchCursor = 0
                        searchMatches.lastOrNull()?.let { runtime.jumpToTranscriptRow(it.externalRow) }
                    },
                    placeholder = { Text("Search terminal buffer…", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (searchMatches.isEmpty()) "0/0" else "${matchCursor + 1}/${searchMatches.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.secondaryForeground,
                )
                if (searchMatches.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            matchCursor = (matchCursor + 1) % searchMatches.size
                            runtime.jumpToTranscriptRow(searchMatches[matchCursor].externalRow)
                        }
                    ) {
                        Text("Next")
                    }
                }
            }
        }

        // Background Servers Strip
        val aliveServers = backgroundServers.filter { it.isAlive }
        if (aliveServers.isNotEmpty()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.sidebarElevated)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SERVERS:", style = MaterialTheme.typography.labelSmall, color = colors.mutedForeground)
                aliveServers.forEach { srv ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.success.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 9.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = srv.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.success,
                                modifier =
                                    Modifier.clickable {
                                        expandedServerId = if (expandedServerId == srv.id) null else srv.id
                                    },
                            )
                            srv.detectedUrls.firstOrNull()?.let { url ->
                                IconButton(
                                    onClick = { coordinator.openUrlInBrowser(url, isDesktopLayout) },
                                    modifier = Modifier.size(18.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.OpenInBrowser,
                                        "Open in browser",
                                        tint = colors.accent,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                            IconButton(
                                onClick = { runtime.stopBackgroundServer(srv.id) },
                                modifier = Modifier.size(18.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Stop,
                                    "Stop server",
                                    tint = colors.error,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        val expandedServer = aliveServers.firstOrNull { it.id == expandedServerId }
        if (expandedServer != null && expandedServer.logTail.isNotBlank()) {
            Surface(
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = expandedServer.logTail.lines().takeLast(8).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = colors.secondaryForeground,
                    modifier = Modifier.padding(8.dp),
                )
            }
        }

        // Detected URLs bar
        if (detectedUrls.isNotEmpty()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.sidebarElevated)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("PORTS:", style = MaterialTheme.typography.labelSmall, color = colors.mutedForeground)
                detectedUrls.forEach { url ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentMuted,
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                        onClick = { coordinator.openUrlInBrowser(url, isDesktopLayout) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Outlined.OpenInBrowser,
                                null,
                                tint = colors.accent,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(url, style = MaterialTheme.typography.labelSmall, color = colors.accent)
                        }
                    }
                }
            }
        }

        if (
            sandboxStatus == SandboxStatus.DOWNLOADING_HELPERS ||
                sandboxStatus == SandboxStatus.EXTRACTING_ROOTFS ||
                sandboxStatus == SandboxStatus.FAILED
        ) {
            Surface(
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.Download, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                    Text(
                        text = sandboxMsg ?: "Preparing Ubuntu PRoot...",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sandboxStatus == SandboxStatus.FAILED) colors.error else colors.foreground,
                        modifier = Modifier.weight(1f),
                    )
                    if (sandboxStatus == SandboxStatus.FAILED) {
                        Text(
                            text = "Retry",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                            modifier = Modifier.clickable { runtime.installUbuntuSandbox() }.padding(6.dp),
                        )
                        Text(
                            text = "Reset",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error,
                            modifier = Modifier.clickable { runtime.resetAndReinstallSandbox() }.padding(6.dp),
                        )
                    }
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.border)

        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(colors.canvas).padding(horizontal = 8.dp)) {
            AndroidView(
                factory = { ctx ->
                    TerminalView(ctx, null).apply {
                        val density = ctx.resources.displayMetrics.density
                        val px = (fontScale * density).roundToInt().coerceAtLeast(18)
                        appliedFontPx = px
                        setTextSize(px)
                        val jbm =
                            runCatching { Typeface.createFromAsset(ctx.assets, "fonts/JetBrainsMono-Regular.ttf") }
                                .getOrDefault(Typeface.MONOSPACE)
                        setTypeface(jbm)
                        setTerminalViewClient(client)
                        keepScreenOn = true
                        isFocusable = true
                        isFocusableInTouchMode = true
                        runtime.attachTerminalView(this)
                        runtime.applyThemeToView(this, colors.isDark)
                        appliedDarkTheme = colors.isDark
                        lastAttachedTabId = activeTabId
                        post {
                            requestFocusFromTouch()
                            requestFocus()
                        }
                    }
                },
                update = { view ->
                    val density = view.context.resources.displayMetrics.density
                    val targetPx = (fontScale * density).roundToInt().coerceAtLeast(18)
                    if (appliedFontPx != targetPx) {
                        appliedFontPx = targetPx
                        view.setTextSize(targetPx)
                    }
                    if (appliedDarkTheme != colors.isDark) {
                        appliedDarkTheme = colors.isDark
                        runtime.applyThemeToView(view, colors.isDark)
                    }
                    if (lastAttachedTabId != activeTabId || view.currentSession == null) {
                        lastAttachedTabId = activeTabId
                        runtime.attachTerminalView(view)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        VirtualKeysStrip(
            runtime = runtime,
            ctrlSticky = ctrlSticky,
            altSticky = altSticky,
            shiftSticky = shiftSticky,
            showExtraRow = showExtraSymbolRow,
            onToggleCtrl = { ctrlSticky = !ctrlSticky },
            onToggleAlt = { altSticky = !altSticky },
            onToggleShift = { shiftSticky = !shiftSticky },
            onToggleExtraRow = { showExtraSymbolRow = !showExtraSymbolRow },
        )
    }

    if (showRunModuleDialog) {
        val targets = remember(activeWorkspace.path) { coordinator.discoverRunnableModules() }
        RunModuleTargetDialog(
            title = "Run Project / Module",
            targets = targets,
            emptyMessage =
                "No runnable module found in ${activeWorkspace.name}. Open a workspace with package.json, build.gradle.kts, Cargo.toml, go.mod, or scripts.",
            showCommandLine = true,
            onSelectTarget = { tgt ->
                coordinator.runModuleTarget(tgt, isDesktopLayout)
                showRunModuleDialog = false
            },
            onDismiss = { showRunModuleDialog = false },
        )
    }

    renameTargetId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { renameTargetId = null },
            containerColor = colors.card,
            title = { Text("Rename Terminal Tab", color = colors.foreground) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        runtime.renameTab(targetId, renameDraft)
                        renameTargetId = null
                    },
                ) {
                    Text("Save", color = colors.onAccent)
                }
            },
            dismissButton = { TextButton(onClick = { renameTargetId = null }) { Text("Cancel") } },
        )
    }

    if (showDiagnosticsDialog) {
        val reportText =
            remember(shellDiagnostics, diagnosticsOnlyFailures) {
                runtime.formatShellDiagnosticsReport(onlyFailures = diagnosticsOnlyFailures, limit = 30)
            }
        AlertDialog(
            onDismissRequest = { showDiagnosticsDialog = false },
            containerColor = colors.card,
            title = {
                Text(
                    "Shell Command Diagnostics",
                    color = colors.foreground,
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ShellModeChip("Failures ($failedShellCount)", diagnosticsOnlyFailures) {
                            diagnosticsOnlyFailures = true
                        }
                        ShellModeChip("All (${shellDiagnostics.size})", !diagnosticsOnlyFailures) {
                            diagnosticsOnlyFailures = false
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 340.dp),
                    ) {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(10.dp)) {
                            Text(
                                text = reportText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colors.foreground,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        runtime.copyText(reportText)
                        showDiagnosticsDialog = false
                    }
                ) {
                    Text("Copy Log")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { runtime.clearShellDiagnostics() }) { Text("Clear") }
                    TextButton(onClick = { showDiagnosticsDialog = false }) { Text("Close") }
                }
            },
        )
    }
}

@Composable
private fun UtilityChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (active) colors.accentMuted else colors.card,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) {
                Icon(
                    icon,
                    label,
                    tint = if (active) colors.accent else colors.secondaryForeground,
                    modifier = Modifier.size(12.dp),
                )
            }
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (active) colors.accent else colors.secondaryForeground,
            )
        }
    }
}

@Composable
private fun ShellModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) colors.accent else colors.card,
        onClick = onClick,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) colors.onAccent else colors.secondaryForeground,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun VirtualKeysStrip(
    runtime: TerminalRuntime,
    ctrlSticky: Boolean,
    altSticky: Boolean,
    shiftSticky: Boolean,
    showExtraRow: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onToggleShift: () -> Unit,
    onToggleExtraRow: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val haptic = LocalHapticFeedback.current
    val primaryKeys =
        listOf(
            "ESC" to { runtime.writeToActiveSession("\u001B") },
            "TAB" to { runtime.writeToActiveSession(if (shiftSticky) "\u001B[Z" else "\t") },
            "^C" to { runtime.sendInterruptToActiveTab() },
            "^D" to { runtime.writeCtrlChar('d') },
            "^L" to { runtime.clearActiveSessionScreen() },
            "↑" to { runtime.writeToActiveSession("\u001B[A") },
            "↓" to { runtime.writeToActiveSession("\u001B[B") },
            "←" to { runtime.writeToActiveSession("\u001B[D") },
            "→" to { runtime.writeToActiveSession("\u001B[C") },
        )
    val extraKeys =
        listOf(
            "HOME" to { runtime.writeToActiveSession("\u001B[H") },
            "END" to { runtime.writeToActiveSession("\u001B[F") },
            "PGUP" to { runtime.writeToActiveSession("\u001B[5~") },
            "PGDN" to { runtime.writeToActiveSession("\u001B[6~") },
            "^Z" to { runtime.writeCtrlChar('z') },
            "/" to { runtime.writeToActiveSession("/") },
            "-" to { runtime.writeToActiveSession("-") },
            "|" to { runtime.writeToActiveSession("|") },
            "~" to { runtime.writeToActiveSession("~") },
            "_" to { runtime.writeToActiveSession("_") },
            "=" to { runtime.writeToActiveSession("=") },
            "$" to { runtime.writeToActiveSession("$") },
            "&" to { runtime.writeToActiveSession("&") },
            "\"" to { runtime.writeToActiveSession("\"") },
            "'" to { runtime.writeToActiveSession("'") },
            "F1" to { runtime.writeToActiveSession("\u001BOP") },
            "F2" to { runtime.writeToActiveSession("\u001BOQ") },
            "F3" to { runtime.writeToActiveSession("\u001BOR") },
            "F4" to { runtime.writeToActiveSession("\u001BOS") },
            "F5" to { runtime.writeToActiveSession("\u001B[15~") },
            "F10" to { runtime.writeToActiveSession("\u001B[21~") },
        )

    Column(modifier = Modifier.fillMaxWidth().background(colors.sidebar)) {
        HorizontalDivider(thickness = 1.dp, color = colors.border)
        if (showExtraRow) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                extraKeys.forEach { (label, action) ->
                    KeyCap(label) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        action()
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.border)
        }
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModifierChip("CTRL", ctrlSticky) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleCtrl()
            }
            ModifierChip("ALT", altSticky) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleAlt()
            }
            ModifierChip("SHIFT", shiftSticky) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleShift()
            }
            primaryKeys.forEach { (label, action) ->
                KeyCap(label) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    action()
                }
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (showExtraRow) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (showExtraRow) colors.accent else colors.border),
                onClick = onToggleExtraRow,
            ) {
                Icon(
                    if (showExtraRow) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                    "Toggle symbol & navigation keys",
                    tint = if (showExtraRow) colors.accent else colors.foreground,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp).size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun KeyCap(label: String, onClick: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = colors.sidebarElevated,
        onClick = onClick,
        modifier = Modifier.widthIn(min = 38.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.foreground,
            )
        }
    }
}

@Composable
private fun ModifierChip(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Surface(shape = RoundedCornerShape(9.dp), color = if (active) colors.accent else colors.card, onClick = onClick) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = if (active) colors.onAccent else colors.secondaryForeground,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
        )
    }
}
