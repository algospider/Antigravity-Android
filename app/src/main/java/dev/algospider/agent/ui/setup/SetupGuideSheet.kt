@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.setup

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.config.AndroidOemFamily
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.config.DeviceReadinessProfile
import dev.algospider.agent.config.DeviceSetupCatalog
import dev.algospider.agent.config.GuidePermissionId
import dev.algospider.agent.config.PermissionGuideItem
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.terminal.runtime.LinuxToolchainPreset
import dev.algospider.agent.terminal.runtime.SandboxStatus
import dev.algospider.agent.ui.theme.LocalAntigravityColors

enum class SetupGuideStep(val index: Int, val chipLabel: String, val heading: String) {
    WELCOME(0, "1. Device", "Device Readiness & Overview"),
    PERMISSIONS(1, "2. Permissions", "Permissions & Background Power"),
    AI_MODEL(2, "3. AI Key", "Connect Your AI Provider"),
    LINUX_TERMINAL(3, "4. Linux", "Ubuntu Linux & High-Speed Terminal"),
    HOW_TO_USE(4, "5. How to Use", "Beginner User Guide & Prompts"),
}

@Composable
fun SetupGuideSheet(
    coordinator: StudioCoordinator,
    initialStep: SetupGuideStep = SetupGuideStep.WELCOME,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    onHideTemporarily: () -> Unit = onDismiss,
) {
    val colors = LocalAntigravityColors.current
    val context = LocalContext.current
    val isDesktopLayout = LocalConfiguration.current.screenWidthDp >= 720

    val config by coordinator.config.collectAsState()
    val permissions by coordinator.permissions.collectAsState()
    val modelFetchStatus by coordinator.modelFetchStatus.collectAsState()
    val sandboxStatus by coordinator.terminalRuntime.sandboxStatus.collectAsState()
    val sandboxMsg by coordinator.terminalRuntime.sandboxStatusMessage.collectAsState()
    val backendSummary by coordinator.terminalRuntime.backendSummary.collectAsState()
    val installedToolchains by coordinator.terminalRuntime.installedToolchains.collectAsState()

    var currentStep by remember(initialStep) { mutableStateOf(initialStep) }
    var permissionPromptNote by remember { mutableStateOf<String?>(null) }

    val profile =
        remember(backendSummary, isDesktopLayout) {
            AndroidPermissionsManager.inspectDeviceReadiness(
                context = context,
                adrenoChipHex = coordinator.terminalRuntime.adrenoChipHex(),
                isLargeScreen = isDesktopLayout,
            )
        }
    val permissionItems =
        remember(profile, permissions) { DeviceSetupCatalog.buildPermissionItems(profile, permissions) }

    val multiPermLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            coordinator.refreshPermissions(context)
            val grantedCount = results.values.count { it }
            permissionPromptNote =
                if (results.isEmpty()) {
                    null
                } else if (grantedCount == results.size) {
                    "Granted $grantedCount runtime permission(s)."
                } else {
                    "Granted $grantedCount of ${results.size}. Use the buttons below to finish optional/special toggles."
                }
        }

    LaunchedEffect(Unit) { coordinator.refreshPermissions(context) }

    fun launchSafe(intent: Intent) {
        runCatching { context.startActivity(intent) }
            .onFailure {
                runCatching { context.startActivity(AndroidPermissionsManager.createAppDetailsIntent(context)) }
            }
    }

    fun requestSingleRuntimePermission(item: PermissionGuideItem) {
        when (item.id) {
            GuidePermissionId.STORAGE ->
                if (profile.usesAllFilesStoragePermission) {
                    launchSafe(AndroidPermissionsManager.createAllFilesAccessIntent(context))
                } else {
                    multiPermLauncher.launch(
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    )
                }
            GuidePermissionId.NOTIFICATIONS ->
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && permissions?.notificationsGranted != true
                ) {
                    multiPermLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                } else {
                    launchSafe(AndroidPermissionsManager.createNotificationSettingsIntent(context))
                }
            GuidePermissionId.BATTERY -> launchSafe(AndroidPermissionsManager.createBatteryOptimizationIntent(context))
            GuidePermissionId.MEDIA ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val mediaPerms =
                        buildList {
                                add(Manifest.permission.READ_MEDIA_IMAGES)
                                add(Manifest.permission.READ_MEDIA_VIDEO)
                                add(Manifest.permission.READ_MEDIA_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                    add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                                }
                            }
                            .toTypedArray()
                    multiPermLauncher.launch(mediaPerms)
                } else {
                    launchSafe(AndroidPermissionsManager.createMediaPermissionsSettingsIntent(context))
                }
            GuidePermissionId.LOCAL_NETWORK ->
                if (Build.VERSION.SDK_INT >= 36 && permissions?.localNetworkGranted != true) {
                    multiPermLauncher.launch(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"))
                } else {
                    launchSafe(AndroidPermissionsManager.createAppDetailsIntent(context))
                }
        }
    }

    val scrollState = rememberScrollState()
    val stepTabScrollState = rememberScrollState()
    LaunchedEffect(currentStep) {
        scrollState.scrollTo(0)
        if (currentStep.index >= 3) {
            stepTabScrollState.animateScrollTo(stepTabScrollState.maxValue)
        } else if (currentStep.index <= 1) {
            stepTabScrollState.animateScrollTo(0)
        }
    }

    val finishAndClose: () -> Unit = {
        coordinator.completeSetupGuide()
        onDismiss()
    }

    Dialog(onDismissRequest = finishAndClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier.fillMaxWidth(0.95f)
                    .widthIn(max = 820.dp)
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding(),
            shape = RoundedCornerShape(14.dp),
            color = colors.canvas,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(colors.accentMuted),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Setup & Beginner Guide",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.foreground,
                        )
                        Text(
                            text = currentStep.heading,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.border),
                        onClick = finishAndClose,
                    ) {
                        Text(
                            text = "Skip",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.secondaryForeground,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    IconButton(onClick = finishAndClose, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close Guide", tint = colors.foreground)
                    }
                }

                // Step Tabs
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .horizontalScroll(stepTabScrollState)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupGuideStep.entries.forEach { step ->
                        val selected = step == currentStep
                        val stepReady =
                            when (step) {
                                SetupGuideStep.WELCOME -> true
                                SetupGuideStep.PERMISSIONS ->
                                    permissions?.storageGranted == true && permissions?.batteryUnrestricted == true
                                SetupGuideStep.AI_MODEL -> !config.activeNeedsCredentials()
                                SetupGuideStep.LINUX_TERMINAL -> sandboxStatus == SandboxStatus.READY
                                SetupGuideStep.HOW_TO_USE -> true
                            }
                        Surface(
                            modifier = Modifier.clickable { currentStep = step },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) colors.secondary else colors.card,
                            border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier =
                                        Modifier.size(6.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (
                                                    stepReady &&
                                                        step != SetupGuideStep.WELCOME &&
                                                        step != SetupGuideStep.HOW_TO_USE
                                                ) {
                                                    colors.success
                                                } else if (selected) {
                                                    colors.accent
                                                } else {
                                                    colors.mutedForeground
                                                }
                                            )
                                )
                                Text(
                                    text = step.chipLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) colors.foreground else colors.secondaryForeground,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = colors.border)

                // Body
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(scrollState).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    when (currentStep) {
                        SetupGuideStep.WELCOME ->
                            WelcomeStepContent(
                                profile = profile,
                                permissionsReady =
                                    permissions?.storageGranted == true && permissions?.notificationsGranted == true,
                                batteryReady = permissions?.batteryUnrestricted == true,
                                aiReady = !config.activeNeedsCredentials(),
                                linuxReady = sandboxStatus == SandboxStatus.READY,
                                backendSummary = backendSummary,
                                onJumpStep = { currentStep = it },
                            )

                        SetupGuideStep.PERMISSIONS ->
                            PermissionsStepContent(
                                profile = profile,
                                items = permissionItems,
                                promptNote = permissionPromptNote,
                                onGrantAllRuntime = {
                                    val missing =
                                        AndroidPermissionsManager.missingAllRuntimePermissionsForGuide(context)
                                    if (missing.isEmpty()) {
                                        coordinator.refreshPermissions(context)
                                        permissionPromptNote =
                                            "All standard runtime popups are already approved. Check Battery & All-Files toggles below."
                                    } else {
                                        multiPermLauncher.launch(missing)
                                    }
                                },
                                onPermissionAction = ::requestSingleRuntimePermission,
                                onOpenAllFiles = {
                                    launchSafe(AndroidPermissionsManager.createAllFilesAccessIntent(context))
                                },
                                onOpenBattery = {
                                    launchSafe(AndroidPermissionsManager.createBatteryOptimizationIntent(context))
                                },
                                onOpenAppInfo = {
                                    launchSafe(AndroidPermissionsManager.createAppDetailsIntent(context))
                                },
                                onOpenDevOptions = {
                                    launchSafe(AndroidPermissionsManager.createDeveloperOptionsIntent(context))
                                },
                                onRefresh = { coordinator.refreshPermissions(context) },
                            )

                        SetupGuideStep.AI_MODEL ->
                            AiProviderStepContent(
                                coordinator = coordinator,
                                providers = config.providers,
                                activeProviderId = config.activeProviderId,
                                activeModelId = config.activeModelId,
                                needsCredentials = config.activeNeedsCredentials(),
                                modelFetchStatus = modelFetchStatus,
                                onOpenUrl = { url ->
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                },
                                onOpenFullSettings = {
                                    finishAndClose()
                                    onOpenSettings()
                                },
                            )

                        SetupGuideStep.LINUX_TERMINAL ->
                            LinuxTerminalStepContent(
                                profile = profile,
                                sandboxStatus = sandboxStatus,
                                sandboxMsg = sandboxMsg,
                                backendSummary = backendSummary,
                                installedToolchains = installedToolchains,
                                onInstallUbuntu = {
                                    coordinator.startSetupUbuntuInstall(
                                        watchInTerminal = true,
                                        isDesktopLayout = isDesktopLayout,
                                    )
                                    onHideTemporarily()
                                },
                                onRepairUbuntu = {
                                    coordinator.terminalRuntime.resetAndReinstallSandbox()
                                    coordinator.selectDestination(StudioDestination.TERMINAL)
                                    onHideTemporarily()
                                },
                                onInstallPreset = { preset ->
                                    coordinator.startSetupToolchainInstall(preset, isDesktopLayout = isDesktopLayout)
                                    onHideTemporarily()
                                },
                                onOpenTerminal = {
                                    finishAndClose()
                                    coordinator.selectDestination(StudioDestination.TERMINAL)
                                },
                            )

                        SetupGuideStep.HOW_TO_USE ->
                            HowToUseStepContent(
                                onLaunchStarterPrompt = { prompt ->
                                    finishAndClose()
                                    coordinator.selectDestination(StudioDestination.MISSION)
                                    coordinator.submitPrompt(prompt)
                                }
                            )
                    }
                }

                // Persistent Footer
                HorizontalDivider(color = colors.border)
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (currentStep.index > 0) {
                        OutlinedButton(
                            onClick = { currentStep = SetupGuideStep.entries[currentStep.index - 1] },
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, colors.border),
                        ) {
                            Text("Back", color = colors.foreground)
                        }
                    } else {
                        Spacer(modifier = Modifier.width(64.dp))
                    }

                    Text(
                        text = "Step ${currentStep.index + 1} of ${SetupGuideStep.entries.size}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.mutedForeground,
                    )

                    if (currentStep.index < SetupGuideStep.entries.lastIndex) {
                        Button(
                            onClick = { currentStep = SetupGuideStep.entries[currentStep.index + 1] },
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                        ) {
                            Text("Next", color = colors.onAccent)
                        }
                    } else {
                        Button(
                            onClick = finishAndClose,
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.success),
                        ) {
                            Text("Finish & Start", color = colors.onAccent)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WelcomeStepContent(
    profile: DeviceReadinessProfile,
    permissionsReady: Boolean,
    batteryReady: Boolean,
    aiReady: Boolean,
    linuxReady: Boolean,
    backendSummary: String,
    onJumpStep: (SetupGuideStep) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val ramGb =
        if (profile.ramTotalMb > 0L) String.format(java.util.Locale.US, "%.1f GB", profile.ramTotalMb / 1024.0)
        else "Unknown"
    val storageGb =
        if (profile.freeStorageMb > 0L) String.format(java.util.Locale.US, "%.1f GB", profile.freeStorageMb / 1024.0)
        else "Unknown"

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Everything you need runs right on your Android device",
                style = MaterialTheme.typography.titleSmall,
                color = colors.foreground,
            )
            Text(
                text =
                    "Antigravity Studio combines an AI coding partner, a real Git code editor, a built-in web browser, and a full Ubuntu 24.04 Linux terminal (no root required). Follow these quick steps once so every feature works smoothly on ${profile.manufacturer} ${profile.model}.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
        }
    }

    Text("Quick Setup Checklist", style = MaterialTheme.typography.titleSmall, color = colors.foreground)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SetupChecklistCard(
            icon = Icons.Outlined.Security,
            title = "Permissions & Battery Exemption",
            subtitle = "File storage, notifications & ${profile.oemFamily.displayName} background rules",
            ready = permissionsReady && batteryReady,
            actionText = if (permissionsReady && batteryReady) "Review" else "Set Up",
            onClick = { onJumpStep(SetupGuideStep.PERMISSIONS) },
        )
        SetupChecklistCard(
            icon = Icons.Outlined.Key,
            title = "AI Provider & Model Key",
            subtitle = "Connect Gemini, NVIDIA NIM, Groq, OpenRouter, Claude, OpenAI, or local Ollama",
            ready = aiReady,
            actionText = if (aiReady) "Configured" else "Add Key",
            onClick = { onJumpStep(SetupGuideStep.AI_MODEL) },
        )
        SetupChecklistCard(
            icon = Icons.Outlined.Terminal,
            title = "Ubuntu 24.04 Linux & High-Power Terminal",
            subtitle = backendSummary,
            ready = linuxReady,
            actionText = if (linuxReady) "Ready" else "Install",
            onClick = { onJumpStep(SetupGuideStep.LINUX_TERMINAL) },
        )
    }

    Text(
        "Detected Device Hardware & Capabilities",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DeviceSpecRow(
                icon = Icons.Outlined.PhoneAndroid,
                label = "Device & Android",
                value =
                    "${profile.manufacturer} ${profile.model} · Android ${profile.androidVersionName} (API ${profile.sdkInt})",
                note = "Brand guide: ${profile.oemFamily.displayName}",
            )
            HorizontalDivider(color = colors.border)
            DeviceSpecRow(
                icon = Icons.Outlined.Memory,
                label = "CPU & Linux Engine",
                value = "${profile.cpuCores} cores (${profile.primaryAbi}) · $ramGb RAM · $storageGb free",
                note =
                    if (profile.supportsNativeProotRs) {
                        "64-bit ARM detected: uses native Rust proot-rs + seccomp acceleration."
                    } else {
                        "Compatibility ABI (${profile.primaryAbi}): uses fallback PRoot Linux runner."
                    },
            )
            HorizontalDivider(color = colors.border)
            DeviceSpecRow(
                icon = Icons.Outlined.RocketLaunch,
                label = "GPU & Vulkan Status",
                value =
                    profile.adrenoChipHex?.let { "Adreno KGSL ($it) detected" }
                        ?: "Standard CPU Vulkan (llvmpipe) / OpenCL",
                note =
                    if (profile.adrenoChipHex != null) {
                        "Hardware KGSL->DRM passthrough (/dev/dri/renderD128) is ready inside Ubuntu PRoot."
                    } else {
                        "Portable multi-core CPU OpenCL & software Vulkan work cleanly on any Android GPU."
                    },
            )
        }
    }
}

@Composable
private fun PermissionsStepContent(
    profile: DeviceReadinessProfile,
    items: List<PermissionGuideItem>,
    promptNote: String?,
    onGrantAllRuntime: () -> Unit,
    onPermissionAction: (PermissionGuideItem) -> Unit,
    onOpenAllFiles: () -> Unit,
    onOpenBattery: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenDevOptions: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    var selectedOem by remember(profile.oemFamily) { mutableStateOf(profile.oemFamily) }
    val oemGuide = remember(selectedOem) { DeviceSetupCatalog.getOemBackgroundGuide(selectedOem) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "One-Tap Permission Setup (Android ${profile.androidVersionName})",
                style = MaterialTheme.typography.titleSmall,
                color = colors.foreground,
            )
            Text(
                text =
                    "Android splits permissions into standard popups and two special Settings toggles (All-Files Storage & Unrestricted Battery). Tap the buttons below so everything works reliably.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onGrantAllRuntime,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                ) {
                    Text("Grant Standard Permissions", color = colors.onAccent, fontSize = 12.sp)
                }
                OutlinedButton(onClick = onOpenAllFiles, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        if (profile.usesAllFilesStoragePermission) "All-Files Toggle" else "Storage Settings",
                        fontSize = 12.sp,
                    )
                }
                OutlinedButton(onClick = onOpenBattery, shape = RoundedCornerShape(8.dp)) {
                    Text("Battery Unrestricted", fontSize = 12.sp)
                }
                OutlinedButton(onClick = onRefresh, shape = RoundedCornerShape(8.dp)) {
                    Text("Refresh", fontSize = 12.sp)
                }
            }
            if (!promptNote.isNullOrBlank()) {
                Text(text = promptNote, style = MaterialTheme.typography.bodySmall, color = colors.accent)
            }
        }
    }

    items.forEach { item ->
        val badgeColor = if (item.granted) colors.success else colors.warning
        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector =
                            when (item.id) {
                                GuidePermissionId.STORAGE -> Icons.Outlined.FolderOpen
                                GuidePermissionId.NOTIFICATIONS -> Icons.Outlined.NotificationsActive
                                GuidePermissionId.BATTERY -> Icons.Outlined.BatteryChargingFull
                                GuidePermissionId.MEDIA -> Icons.Outlined.PhoneAndroid
                                GuidePermissionId.LOCAL_NETWORK -> Icons.Outlined.Language
                            },
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                        Text(
                            item.importanceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = colors.mutedForeground,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = badgeColor.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.7f)),
                        onClick = { onPermissionAction(item) },
                    ) {
                        Text(
                            text = item.actionLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                }
                Text(text = item.beginnerWhy, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                Text(
                    text = item.androidVersionNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.secondaryForeground,
                )
            }
        }
    }

    HorizontalDivider(color = colors.border)

    Text(
        text = "Phone Brand Background Guide (Select Your Device)",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AndroidOemFamily.entries.forEach { oem ->
            val selected = oem == selectedOem
            val isDetected = oem == profile.oemFamily
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                onClick = { selectedOem = oem },
            ) {
                Text(
                    text =
                        if (isDetected) "${oem.displayName.substringBefore(" (")} (Yours)"
                        else oem.displayName.substringBefore(" ("),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) colors.accent else colors.secondaryForeground,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(oemGuide.oem.displayName, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                Surface(shape = RoundedCornerShape(5.dp), color = colors.accentMuted) {
                    Text(
                        oemGuide.badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        color = colors.accent,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
            Text(oemGuide.summary, style = MaterialTheme.typography.bodySmall, color = colors.secondaryForeground)
            oemGuide.exactSteps.forEach { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                OutlinedButton(onClick = onOpenAppInfo, shape = RoundedCornerShape(8.dp)) {
                    Text("Open App Info", fontSize = 12.sp)
                }
                if (profile.needsPhantomProcessGuidance) {
                    OutlinedButton(onClick = onOpenDevOptions, shape = RoundedCornerShape(8.dp)) {
                        Text("Developer Options", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (profile.needsPhantomProcessGuidance) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.warning.copy(alpha = 0.08f),
            border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.45f)),
        ) {
            Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.WarningAmber, null, tint = colors.warning, modifier = Modifier.size(18.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "Android 12-16 Tip: Prevent Heavy Compile 'Signal 9' Kills",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.foreground,
                    )
                    Text(
                        text =
                            "Android limits background child processes to 32 by default. If pip/cargo/npm builds ever stop with Signal 9, enable Developer Options -> turn ON 'Disable child process restrictions'. Normal commands already use our fast warm worker so they rarely hit this limit.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiProviderStepContent(
    coordinator: StudioCoordinator,
    providers: List<ProviderSetting>,
    activeProviderId: String,
    activeModelId: String,
    needsCredentials: Boolean,
    modelFetchStatus: String?,
    onOpenUrl: (String) -> Unit,
    onOpenFullSettings: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val guides = remember { DeviceSetupCatalog.providerGuides() }
    var selectedGuide by remember {
        val activeProv = providers.firstOrNull { it.id.toString() == activeProviderId }
        val matched =
            activeProv?.let { p -> guides.firstOrNull { g -> g.preset.displayName.equals(p.name, ignoreCase = true) } }
        mutableStateOf(matched ?: guides.first())
    }
    val preset = selectedGuide.preset

    var apiKey by
        remember(preset) {
            val existing = providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
            val key =
                when (existing) {
                    is ProviderSetting.Google -> existing.apiKey
                    is ProviderSetting.Claude -> existing.apiKey
                    is ProviderSetting.OpenAI -> existing.apiKey
                    else -> ""
                }
            mutableStateOf(key)
        }
    var baseUrl by
        remember(preset) {
            val existing = providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
            val url =
                when (existing) {
                    is ProviderSetting.Google -> existing.baseUrl
                    is ProviderSetting.Claude -> existing.baseUrl
                    is ProviderSetting.OpenAI -> existing.baseUrl
                    else -> preset.defaultBaseUrl
                }
            mutableStateOf(url)
        }
    var modelId by
        remember(preset, activeProviderId, activeModelId) {
            val existing = providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
            val chosen =
                if (existing != null && existing.id.toString() == activeProviderId && activeModelId.isNotBlank()) {
                    activeModelId
                } else {
                    existing?.models?.firstOrNull()?.modelId ?: preset.sampleModels.first()
                }
            mutableStateOf(chosen)
        }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border =
            BorderStroke(
                1.dp,
                if (needsCredentials) colors.warning.copy(alpha = 0.55f) else colors.success.copy(alpha = 0.55f),
            ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (needsCredentials) Icons.Outlined.Key else Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = if (needsCredentials) colors.warning else colors.success,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text =
                    if (needsCredentials) {
                        "Pick any beginner provider below (Gemini AI Studio & NVIDIA NIM both offer free access) and paste an API key."
                    } else {
                        "Active model ready: $activeModelId. You can test or add extra fallback models anytime."
                    },
                style = MaterialTheme.typography.bodySmall,
                color = colors.foreground,
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        guides.forEach { guide ->
            val selected = guide.preset == preset
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                onClick = { selectedGuide = guide },
            ) {
                Text(
                    text = guide.preset.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) colors.accent else colors.foreground,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(preset.displayName, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                Surface(shape = RoundedCornerShape(5.dp), color = colors.success.copy(alpha = 0.14f)) {
                    Text(
                        selectedGuide.costBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        color = colors.success,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
            Text(selectedGuide.tagline, style = MaterialTheme.typography.bodySmall, color = colors.secondaryForeground)
            selectedGuide.howToGetKey.forEach { step ->
                Text(step, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
            }
            if (selectedGuide.signupUrl.startsWith("https://")) {
                OutlinedButton(onClick = { onOpenUrl(selectedGuide.signupUrl) }, shape = RoundedCornerShape(8.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Get Key at ${selectedGuide.signupUrl.removePrefix("https://")}", fontSize = 12.sp)
                }
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = {
                    Text(if (preset == ProviderPreset.OLLAMA) "API Key (leave blank for Ollama)" else "Paste API Key")
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = modelId,
                onValueChange = { modelId = it },
                label = { Text("Starter Model ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val existingForPreset = providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) }
            val quickChoices =
                remember(preset, existingForPreset?.models) {
                    (preset.sampleModels + existingForPreset?.models.orEmpty().map { it.modelId }).distinct().take(12)
                }
            if (quickChoices.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    quickChoices.forEach { mId ->
                        val picked = modelId.trim().equals(mId, ignoreCase = true)
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (picked) colors.accentMuted else colors.secondary,
                            border = BorderStroke(1.dp, if (picked) colors.accent else colors.border),
                            onClick = {
                                modelId = mId
                                if (existingForPreset != null && apiKey.isNotBlank()) {
                                    coordinator.selectModel(existingForPreset.id.toString(), mId)
                                }
                            },
                        ) {
                            Text(
                                text = mId,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (picked) colors.accent else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("Endpoint URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { coordinator.fetchLiveModelsForPreset(preset, apiKey, baseUrl, modelId) },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                ) {
                    Text("Save & Test Models", color = colors.onAccent, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { coordinator.upsertProvider(preset, apiKey, baseUrl, modelId) },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("Save Only", fontSize = 12.sp)
                }
                OutlinedButton(onClick = onOpenFullSettings, shape = RoundedCornerShape(8.dp)) {
                    Icon(Icons.Outlined.Tune, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("All 18 Providers", fontSize = 12.sp)
                }
            }
            if (!modelFetchStatus.isNullOrBlank()) {
                Text(modelFetchStatus, style = MaterialTheme.typography.bodySmall, color = colors.accent)
            }
        }
    }
}

@Composable
private fun LinuxTerminalStepContent(
    profile: DeviceReadinessProfile,
    sandboxStatus: SandboxStatus,
    sandboxMsg: String?,
    backendSummary: String,
    installedToolchains: Set<LinuxToolchainPreset>,
    onInstallUbuntu: () -> Unit,
    onRepairUbuntu: () -> Unit,
    onInstallPreset: (LinuxToolchainPreset) -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val statusColor =
        when (sandboxStatus) {
            SandboxStatus.READY -> colors.success
            SandboxStatus.DOWNLOADING_HELPERS,
            SandboxStatus.EXTRACTING_ROOTFS -> colors.accent
            SandboxStatus.FAILED -> colors.error
            SandboxStatus.NOT_INSTALLED -> colors.warning
        }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Ubuntu 24.04 Linux Sandbox",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.foreground,
                )
                Surface(shape = RoundedCornerShape(5.dp), color = statusColor.copy(alpha = 0.14f)) {
                    Text(
                        text = sandboxStatus.name.replace('_', ' '),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
            Text(
                text =
                    "Installs an official Canonical Ubuntu 24.04 rootfs (~38 MB download) inside private app storage without rooting your phone. Runs Python, Node.js, C/C++, Rust, Go, and Git at desktop speed using ${if (profile.supportsNativeProotRs) "native Rust proot-rs (seccomp)" else "compatibility PRoot"}.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
            Text(
                text = "Engine: $backendSummary",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = colors.accent,
            )
            if (
                sandboxStatus == SandboxStatus.DOWNLOADING_HELPERS || sandboxStatus == SandboxStatus.EXTRACTING_ROOTFS
            ) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
            }
            if (!sandboxMsg.isNullOrBlank()) {
                Text(sandboxMsg, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (sandboxStatus != SandboxStatus.READY) {
                    Button(
                        onClick = onInstallUbuntu,
                        enabled = sandboxStatus == SandboxStatus.NOT_INSTALLED || sandboxStatus == SandboxStatus.FAILED,
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    ) {
                        Icon(Icons.Outlined.CloudDownload, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (sandboxStatus == SandboxStatus.FAILED) "Retry Ubuntu Install"
                            else "Install Ubuntu Linux",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else {
                    Button(
                        onClick = onOpenTerminal,
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.success),
                    ) {
                        Icon(Icons.Outlined.Terminal, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Open Live Terminal", color = colors.onAccent, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(onClick = onRepairUbuntu, shape = RoundedCornerShape(8.dp)) {
                        Text("Reinstall Clean", fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    Text(
        text =
            if (sandboxStatus == SandboxStatus.READY) "Optional 1-Tap Toolkits (Auto-Returns After Install)"
            else "Included Toolkits (Available Once Installed)",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )

    LinuxToolchainPreset.entries.forEach { preset ->
        val isInstalled = preset in installedToolchains
        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(preset.label, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                        if (isInstalled) {
                            Surface(shape = RoundedCornerShape(4.dp), color = colors.success.copy(alpha = 0.14f)) {
                                Text(
                                    text = "Installed",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.sp,
                                    color = colors.success,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        preset.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
                OutlinedButton(
                    onClick = { onInstallPreset(preset) },
                    enabled = sandboxStatus == SandboxStatus.READY,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(if (isInstalled) "Reinstall" else "Install", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun HowToUseStepContent(onLaunchStarterPrompt: (String) -> Unit) {
    val colors = LocalAntigravityColors.current
    val guides = remember { DeviceSetupCatalog.workspaceGuides() }
    val starters = remember { DeviceSetupCatalog.starterPrompts() }
    val fixes = remember { DeviceSetupCatalog.quickTroubleshootingTips() }

    Text("App Layout & Workflow Tour", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    guides.forEach { guide ->
        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(guide.title, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                Text(guide.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.secondaryForeground)
                guide.beginnerTips.forEach { tip ->
                    Text("• $tip", style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                }
            }
        }
    }

    Text("Try Your First Prompt (1-Tap Launch)", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    starters.forEach { prompt ->
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
            onClick = { onLaunchStarterPrompt(prompt) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                Text(
                    text = prompt,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.foreground,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    Text("Common Beginner Questions & Fixes", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    fixes.forEach { fix ->
        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(fix.symptom, style = MaterialTheme.typography.labelMedium, color = colors.warning)
                Text(fix.solution, style = MaterialTheme.typography.bodySmall, color = colors.secondaryForeground)
            }
        }
    }
}

@Composable
private fun SetupChecklistCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    actionText: String,
    onClick: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.border),
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (ready) colors.success else colors.accent,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryForeground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (ready) colors.success.copy(alpha = 0.14f) else colors.accentMuted,
                border = BorderStroke(1.dp, if (ready) colors.success.copy(alpha = 0.6f) else colors.accent),
            ) {
                Text(
                    text = actionText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (ready) colors.success else colors.accent,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun DeviceSpecRow(icon: ImageVector, label: String, value: String, note: String) {
    val colors = LocalAntigravityColors.current
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, tint = colors.accent, modifier = Modifier.size(18.dp).padding(top = 2.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.mutedForeground)
            Text(
                value,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = colors.foreground,
            )
            Text(note, style = MaterialTheme.typography.bodySmall, color = colors.secondaryForeground)
        }
    }
}
