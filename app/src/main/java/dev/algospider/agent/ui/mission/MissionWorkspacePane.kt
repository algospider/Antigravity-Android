@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.mission

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.algospider.agent.ComposerDraft
import dev.algospider.agent.DockPanel
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.ContextAttachment
import dev.algospider.agent.kernel.ContextAttachmentKind
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.ui.setup.SetupGuideStep
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.LocalStoragePaths
import dev.algospider.agent.workspace.StorageTier
import java.io.File
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun MissionWorkspacePane(
    coordinator: StudioCoordinator,
    isDesktopLayout: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSetupGuide: (SetupGuideStep) -> Unit = { _ -> onOpenSettings() },
) {
    val colors = LocalAntigravityColors.current
    val mission by coordinator.activeMission.collectAsState()
    val activeMissionId by coordinator.activeMissionId.collectAsState()
    val config by coordinator.config.collectAsState()
    val attachments by coordinator.attachments.collectAsState()
    val draftsByMission by coordinator.draftsByMission.collectAsState()
    val queuedPromptsMap by coordinator.queuedPrompts.collectAsState()
    val workspaceFiles by coordinator.workspaceFiles.collectAsState()
    val activeWorkspace by coordinator.workspaceStore.activeWorkspace.collectAsState()
    val allGates by coordinator.needsYouGates.collectAsState()
    val slashActions by coordinator.slashActions.collectAsState()
    val checkpoints by coordinator.activeCheckpoints.collectAsState()
    val mcpResources by coordinator.mcpResources.collectAsState()
    val discoveredHooks by coordinator.discoveredHooks.collectAsState()
    val loadedMemory by coordinator.loadedMemory.collectAsState()
    val experienceCards by coordinator.experienceCards.collectAsState()
    val preflightProbe by coordinator.preflightProbe.collectAsState()
    val gitSummary by coordinator.gitSummary.collectAsState()
    val editorBuffer by coordinator.editorBuffer.collectAsState()

    val currentMission = mission
    val resolvedMissionId = currentMission?.id ?: activeMissionId
    val currentDraft = draftsByMission[resolvedMissionId] ?: ComposerDraft()
    val queuedForMission = queuedPromptsMap[resolvedMissionId].orEmpty()
    val activeGates = remember(allGates, currentMission) { allGates.filter { it.missionId == currentMission?.id } }
    val needsCredentials = remember(config) { config.activeNeedsCredentials() }
    val resolvedActive = remember(config) { config.resolveActiveProviderAndModel() }
    val modelLabel =
        remember(resolvedActive) {
            resolvedActive?.second?.let { it.displayName.ifEmpty { it.modelId } } ?: "Select Model"
        }
    val isModelFree =
        remember(resolvedActive) {
            resolvedActive?.let { (prov, model) ->
                model.isFree ||
                    ProviderUrlNormalizer.isFreeModelId(model.modelId) ||
                    (prov is ProviderSetting.OpenAI && ProviderUrlNormalizer.isKeylessEndpoint(prov.baseUrl))
            } == true
        }

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    var showModelSwitcher by remember { mutableStateOf(false) }
    var showContextInspector by remember { mutableStateOf(false) }
    var showCheckpointsDialog by remember { mutableStateOf(false) }
    var rewindTargetPrompt by remember { mutableStateOf<TimelineEntry.PromptEntry?>(null) }
    var showMentionMenu by remember { mutableStateOf(false) }
    var showSlashMenu by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val rawTimeline = currentMission?.timeline.orEmpty()
    val renderItems = remember(rawTimeline) { groupTimelineEntries(rawTimeline) }
    val trailingStreamPulse =
        remember(rawTimeline) {
            when (val last = rawTimeline.lastOrNull()) {
                is TimelineEntry.NarrativeEntry -> last.markdown.length
                is TimelineEntry.ReasoningEntry -> last.text.length
                is TimelineEntry.ToolStepEntry -> last.outputText.length + last.summary.length
                else -> 0
            }
        }
    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true else (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= total - 2
        }
    }
    var initialScrolledMissionId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(resolvedMissionId, renderItems.size, trailingStreamPulse) {
        val count = renderItems.size
        if (count > 0 && (initialScrolledMissionId != resolvedMissionId || isNearBottom)) {
            listState.scrollToItem(count - 1)
            initialScrolledMissionId = resolvedMissionId
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        val activeTopic = currentMission?.activeTopicTitle.orEmpty()
        val estCtx = currentMission?.estimatedContextTokens ?: 0
        val ctxLimit = (currentMission?.contextWindowLimit ?: 128_000).coerceAtLeast(1)
        val cachedTokens = currentMission?.cachedTokens ?: 0
        val promptTokens = currentMission?.promptTokens ?: 0
        val costUsd = currentMission?.costUsd ?: 0.0
        val worktreeCount = currentMission?.activeWorktrees?.count { !it.merged } ?: 0
        val activeApproval =
            if (currentMission?.mode == AgentMode.AUTONOMOUS && currentMission.approvalMode == ApprovalMode.AUTO_EDIT) {
                ApprovalMode.YOLO
            } else {
                currentMission?.approvalMode ?: config.approvalMode
            }

        val hudChipModifier =
            Modifier.defaultMinSize(minWidth = 50.dp, minHeight = 52.dp).clip(RoundedCornerShape(6.dp))

        Column(
            modifier = Modifier.fillMaxWidth().zIndex(1f).background(colors.sidebar).padding(horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (currentMission?.isRunning == true) {
                LinearProgressIndicator(
                    color = colors.accent,
                    trackColor = colors.border,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(2.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (activeTopic.isNotBlank()) {
                        Surface(shape = RoundedCornerShape(999.dp), color = colors.accentMuted) {
                            Text(
                                text = activeTopic,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Box(
                        modifier = hudChipModifier.clickable { showContextInspector = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        val ctxUsageRatio = (estCtx.toFloat() / ctxLimit.toFloat()).coerceIn(0f, 1f)
                        val ctxBorderColor =
                            when {
                                ctxUsageRatio >= 0.72f -> colors.error.copy(alpha = 0.6f)
                                ctxUsageRatio >= 0.45f -> colors.warning.copy(alpha = 0.6f)
                                else -> colors.border
                            }
                        val ctxText = buildString {
                            append("Ctx ")
                            append(if (estCtx >= 1000) "${estCtx / 1000}k" else "$estCtx")
                            append("/")
                            append(if (ctxLimit >= 1_000_000) "${ctxLimit / 1_000_000}M" else "${ctxLimit / 1000}k")
                            if (cachedTokens > 0 && promptTokens > 0) {
                                val pct =
                                    ((cachedTokens.toFloat() / promptTokens.toFloat()) * 100).toInt().coerceIn(0, 100)
                                append(" · ${pct}% cache")
                            }
                            if (costUsd > 0.0) {
                                append(String.format(Locale.US, " · $%.3f", costUsd))
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = colors.card,
                            border = if (ctxUsageRatio >= 0.45f) BorderStroke(1.dp, ctxBorderColor) else null,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(Icons.Outlined.Memory, null, tint = colors.accent, modifier = Modifier.size(13.dp))
                                Text(
                                    text = ctxText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    fontSize = 11.sp,
                                    color = colors.secondaryForeground,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Box(
                        modifier = hudChipModifier.clickable { showCheckpointsDialog = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(shape = RoundedCornerShape(999.dp), color = colors.card) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(Icons.Outlined.History, null, tint = colors.link, modifier = Modifier.size(13.dp))
                                Text(
                                    text = "Snapshots (${checkpoints.size})",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    fontSize = 11.sp,
                                    color = colors.secondaryForeground,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    val gitBranch = gitSummary?.branch.orEmpty()
                    if (gitBranch.isNotBlank()) {
                        val dirtyCount = gitSummary?.changes?.size ?: 0
                        Box(
                            modifier =
                                hudChipModifier.clickable {
                                    if (isDesktopLayout) coordinator.selectDesktopDock(DockPanel.CODE_AND_GIT)
                                    else coordinator.selectDestination(StudioDestination.WORKBENCH)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.card,
                                border =
                                    if (dirtyCount > 0) BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)) else null,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.AccountTree,
                                        null,
                                        tint = if (dirtyCount > 0) colors.accent else colors.mutedForeground,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = if (dirtyCount > 0) "$gitBranch ($dirtyCount)" else gitBranch,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        color = if (dirtyCount > 0) colors.foreground else colors.secondaryForeground,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    if (worktreeCount > 0) {
                        Box(
                            modifier =
                                hudChipModifier.clickable {
                                    if (isDesktopLayout) coordinator.selectDesktopDock(DockPanel.CODE_AND_GIT)
                                    else coordinator.selectDestination(StudioDestination.WORKBENCH)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = colors.accentMuted,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                            ) {
                                Text(
                                    text = "$worktreeCount worktree",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = colors.accent,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
                if (estCtx >= 10_000) {
                    Box(
                        modifier = hudChipModifier.clickable { coordinator.compressActiveMission() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(shape = RoundedCornerShape(999.dp), color = colors.accentMuted) {
                            Text(
                                text = "Compact",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            if (needsCredentials && !imeVisible) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.45f)),
                    onClick = { onOpenSetupGuide(SetupGuideStep.AI_MODEL) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.Key, null, tint = colors.warning, modifier = Modifier.size(15.dp))
                        Text(
                            text = "Need an AI key? Try Free Kilo (no key) or open Setup.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.success.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                            onClick = { coordinator.activateKiloKeylessDefault() },
                        ) {
                            Text(
                                text = "Free Kilo",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.success,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                        Text("Setup", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                    }
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.border)

        Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            if (renderItems.isEmpty() && currentMission?.isRunning != true) {
                EmptyMissionCanvas(
                    workspaceName = activeWorkspace.name,
                    fileCount = workspaceFiles.size,
                    onOpenSetupGuide = { onOpenSetupGuide(SetupGuideStep.WELCOME) },
                    onLaunchPrompt = { coordinator.submitPrompt(it) },
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(renderItems, key = { it.key }) { item ->
                        when (item) {
                            is TimelineDisplayItem.Single ->
                                TimelineBlockItem(
                                    entry = item.entry,
                                    workspaceRootPath = activeWorkspace.path,
                                    onRunInTerminal = { cmd -> coordinator.sendCodeToTerminal(cmd) },
                                    onOpenFileInEditor = { file ->
                                        coordinator.openFileInEditor(file, switchView = !isDesktopLayout)
                                        if (isDesktopLayout) coordinator.selectDesktopDock(DockPanel.CODE_AND_GIT)
                                    },
                                    onOpenArtifact = { record -> coordinator.openArtifact(record, isDesktopLayout) },
                                    onExecuteArtifact = { record -> coordinator.executeArtifactPlan(record) },
                                    onOpenRewindFork = { prompt -> rewindTargetPrompt = prompt },
                                    onOpenGitWorkbench = { coordinator.openGitWorkbench(isDesktopLayout) },
                                )
                            is TimelineDisplayItem.ActivityGroup ->
                                ActivityRunGroupCard(
                                    group = item,
                                    workspaceRootPath = activeWorkspace.path,
                                    onRunInTerminal = { cmd -> coordinator.sendCodeToTerminal(cmd) },
                                    onOpenFileInEditor = { file ->
                                        coordinator.openFileInEditor(file, switchView = !isDesktopLayout)
                                        if (isDesktopLayout) coordinator.selectDesktopDock(DockPanel.CODE_AND_GIT)
                                    },
                                    onOpenArtifact = { record -> coordinator.openArtifact(record, isDesktopLayout) },
                                    onExecuteArtifact = { record -> coordinator.executeArtifactPlan(record) },
                                    onOpenRewindFork = { prompt -> rewindTargetPrompt = prompt },
                                    onOpenGitWorkbench = { coordinator.openGitWorkbench(isDesktopLayout) },
                                )
                        }
                    }
                }
            }

            ComposerAutocompletePopovers(
                showMentionMenu = showMentionMenu,
                showSlashMenu = showSlashMenu,
                inputText = currentDraft.text,
                workspaceFiles = workspaceFiles,
                workspaceRoot = File(activeWorkspace.path),
                slashActions = slashActions,
                mcpResources = mcpResources,
                checkpoints = checkpoints,
                onInputTextChange = { text -> coordinator.updateDraftText(resolvedMissionId, text) },
                onAttachFile = { coordinator.attachFile(it) },
                onAttachSpecial = { kind ->
                    when (kind) {
                        ContextAttachmentKind.TERMINAL ->
                            coordinator.addAttachment(ContextAttachment("terminal:latest", kind, "Terminal"))
                        ContextAttachmentKind.BROWSER ->
                            coordinator.addAttachment(ContextAttachment("browser:latest", kind, "Browser DOM"))
                        ContextAttachmentKind.CHANGES ->
                            coordinator.addAttachment(ContextAttachment("git:diff", kind, "Git Diff"))
                        ContextAttachmentKind.FILE,
                        ContextAttachmentKind.MCP_RESOURCE,
                        ContextAttachmentKind.CHECKPOINT -> Unit
                    }
                },
                onAttachMcpResource = { coordinator.attachMcpResource(it) },
                onAttachCheckpoint = { coordinator.attachCheckpoint(it) },
                onDismissMenus = {
                    showMentionMenu = false
                    showSlashMenu = false
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        AnimatedVisibility(visible = !isNearBottom && renderItems.isNotEmpty()) {
            Box(
                modifier =
                    Modifier.fillMaxWidth().background(colors.canvas).padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                    onClick = {
                        coroutineScope.launch {
                            if (renderItems.isNotEmpty()) {
                                listState.animateScrollToItem(renderItems.lastIndex)
                            }
                        }
                    },
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.KeyboardArrowDown,
                            contentDescription = "Jump to latest",
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Text("Latest", style = MaterialTheme.typography.labelMedium, color = colors.foreground)
                    }
                }
            }
        }

        if (activeGates.isNotEmpty()) {
            InlineNeedsYouGateCard(
                gate = activeGates.first(),
                remaining = activeGates.size - 1,
                onResolve = { gateId, decision -> coordinator.resolveGate(gateId, decision) },
            )
        }

        if (queuedForMission.isNotEmpty()) {
            QueuedMessagesStrip(
                items = queuedForMission,
                onSteerNow = { queueItemId -> coordinator.steerQueuedPromptNow(resolvedMissionId, queueItemId) },
                onCancel = { queueItemId -> coordinator.cancelQueuedPrompt(resolvedMissionId, queueItemId) },
            )
        }

        DynamicComposerBar(
            isRunning = currentMission?.isRunning == true,
            queuedCount = queuedForMission.size,
            mode = config.defaultMode,
            thinkingMode = config.thinkingMode,
            approvalMode = activeApproval,
            modelLabel = modelLabel,
            isModelFree = isModelFree,
            needsCredentials = needsCredentials,
            inputText = currentDraft.text,
            mediaParts = currentDraft.mediaParts,
            attachments = attachments,
            showMentionMenu = showMentionMenu,
            onShowMentionMenuChange = { showMentionMenu = it },
            onShowSlashMenuChange = { showSlashMenu = it },
            onInputTextChange = { text -> coordinator.updateDraftText(resolvedMissionId, text) },
            onAddMediaPart = { part -> coordinator.addDraftMedia(resolvedMissionId, part) },
            onRemoveMediaPart = { idx -> coordinator.removeDraftMediaAt(resolvedMissionId, idx) },
            onCycleMode = {
                val modes = AgentMode.entries
                val next = modes[(modes.indexOf(config.defaultMode) + 1) % modes.size]
                coordinator.setMode(next)
            },
            onCycleThinking = {
                val modes = AgentThinkingMode.entries
                val next = modes[(modes.indexOf(config.thinkingMode) + 1) % modes.size]
                coordinator.setThinkingMode(next)
            },
            onCycleApproval = { coordinator.cycleApprovalMode() },
            onOpenModelSelector = { showModelSwitcher = true },
            onRemoveAttachment = { coordinator.removeAttachment(it) },
            onSend = { text, parts -> coordinator.submitPrompt(text, parts) },
            onStop = { coordinator.stopActiveMission() },
        )
    }

    if (showModelSwitcher) {
        QuickModelSwitcherDialog(
            coordinator = coordinator,
            onDismiss = { showModelSwitcher = false },
            onOpenProviderSettings = {
                showModelSwitcher = false
                onOpenSettings()
            },
        )
    }

    if (showContextInspector) {
        val tierLabel =
            when (
                LocalStoragePaths.classifyStorageTier(
                    activeWorkspace.path,
                    coordinator.workspaceStore.workspacesRoot.parentFile?.absolutePath,
                )
            ) {
                StorageTier.APP_PRIVATE_POSIX -> "POSIX app-private ext4 (symlinks & exec supported)"
                StorageTier.FUSE_SHARED_STORAGE -> "Android shared FUSE /sdcard (use --no-bin-links)"
                StorageTier.RESTRICTED_ANDROID_DATA -> "Restricted Android scoped directory"
                StorageTier.REMOVABLE_VOLUME -> "Removable storage volume (FUSE)"
            }
        ContextAndEnvironmentDialog(
            mission = currentMission,
            isModelFree = isModelFree,
            workspacePath = activeWorkspace.path,
            storageTierLabel = tierLabel,
            gitBranch = gitSummary?.branch.orEmpty(),
            gitChangesCount = gitSummary?.changes?.size ?: 0,
            openEditorPath = editorBuffer?.relativePath.orEmpty(),
            memoryEntriesCount = loadedMemory.size,
            experienceCardsCount = experienceCards.size,
            hooksCount = discoveredHooks.size,
            preflightTools = preflightProbe?.availableBinaries.orEmpty(),
            preflightSummary = preflightProbe?.formatConciseSummary().orEmpty(),
            onCompactNow = {
                coordinator.compressActiveMission()
                showContextInspector = false
            },
            onRunVerify = {
                coordinator.submitPrompt("/verify")
                showContextInspector = false
            },
            onDismiss = { showContextInspector = false },
        )
    }

    if (showCheckpointsDialog) {
        CheckpointsBrowserDialog(
            checkpoints = checkpoints,
            onRestore = { cpId ->
                coordinator.restoreCheckpoint(cpId)
                showCheckpointsDialog = false
            },
            onAttach = { cp ->
                coordinator.attachCheckpoint(cp)
                showCheckpointsDialog = false
            },
            onDismiss = { showCheckpointsDialog = false },
        )
    }

    rewindTargetPrompt?.let { targetPrompt ->
        RewindAndForkDialog(
            entry = targetPrompt,
            onRewind = { mode ->
                coordinator.rewindMission(targetPrompt.id, mode)
                rewindTargetPrompt = null
            },
            onFork = {
                coordinator.forkMission(targetPrompt.id)
                rewindTargetPrompt = null
            },
            onDismiss = { rewindTargetPrompt = null },
        )
    }
}

@Composable
private fun EmptyMissionCanvas(
    workspaceName: String,
    fileCount: Int,
    onOpenSetupGuide: () -> Unit,
    onLaunchPrompt: (String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val starters =
        listOf(
            "Inspect $workspaceName and summarize its structure and key files",
            "Create a responsive dark-mode web page in index.html and preview it in the browser",
            "Run Python and environment checks in the Ubuntu Linux terminal",
        )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "empty_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val hudChipModifier =
                    Modifier.defaultMinSize(minWidth = 50.dp, minHeight = 50.dp).clip(RoundedCornerShape(6.dp))

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Ready in $workspaceName",
                        style = MaterialTheme.typography.headlineSmall,
                        color = colors.foreground,
                    )
                    Text(
                        text = "$fileCount workspace files ready",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.mutedForeground,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.accentMuted,
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                    onClick = onOpenSetupGuide,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "Setup & Guide",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }

        item(key = "starter_heading") {
            Text(
                "Try a starting prompt",
                style = MaterialTheme.typography.labelMedium,
                color = colors.secondaryForeground,
            )
        }

        items(starters, key = { it }) { prompt ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.card,
                onClick = { onLaunchPrompt(prompt) },
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
            ) {
                Text(
                    text = prompt,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.foreground,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
        }
    }
}
