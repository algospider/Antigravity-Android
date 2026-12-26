@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.mission

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.ComposerDraft
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.ApprovalDecision
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.ContextAttachment
import dev.algospider.agent.kernel.ContextAttachmentKind
import dev.algospider.agent.kernel.DynamicContextAssembler
import dev.algospider.agent.kernel.NeedsYouGate
import dev.algospider.agent.kernel.QueuedPromptItem
import dev.algospider.agent.kernel.TaskState
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.ToolStepStatus
import dev.algospider.agent.kernel.confirmation.QuestionSpec
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.ui.setup.SetupGuideStep
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.PathSafety
import java.io.File

@Composable
fun MissionWorkspacePane(
    coordinator: StudioCoordinator,
    isDesktopLayout: Boolean,
    onOpenSettings: () -> Unit,
    onOpenSetupGuide: (SetupGuideStep) -> Unit = { _ -> onOpenSettings() },
    modifier: Modifier = Modifier,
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

    val currentMission = mission
    val resolvedMissionId = currentMission?.id ?: activeMissionId
    val currentDraft = draftsByMission[resolvedMissionId] ?: ComposerDraft()
    val queuedForMission = queuedPromptsMap[resolvedMissionId].orEmpty()
    val activeGates = remember(allGates, currentMission) { allGates.filter { it.missionId == currentMission?.id } }
    val needsCredentials = remember(config) { config.activeNeedsCredentials() }
    val modelLabel =
        remember(config) {
            config.resolveActiveProviderAndModel()?.second?.let { it.displayName.ifEmpty { it.modelId } }
                ?: "Select Model"
        }

    val listState = rememberLazyListState()
    var showModelSwitcher by remember { mutableStateOf(false) }

    LaunchedEffect(currentMission?.timeline?.size) {
        val count = currentMission?.timeline?.size ?: 0
        if (count > 0) {
            listState.animateScrollToItem(count - 1)
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        // Compact contextual strip: active progress, topic pill, approval mode & context compaction
        val activeTopic = currentMission?.activeTopicTitle.orEmpty()
        val estCtx = currentMission?.estimatedContextTokens ?: 0
        val activeApproval =
            if (currentMission?.mode == AgentMode.AUTONOMOUS && currentMission.approvalMode == ApprovalMode.AUTO_EDIT) {
                ApprovalMode.YOLO
            } else {
                currentMission?.approvalMode ?: config.approvalMode
            }
        val showContextStrip =
            currentMission?.isRunning == true ||
                activeTopic.isNotBlank() ||
                estCtx >= 10_000 ||
                needsCredentials ||
                activeApproval != ApprovalMode.AUTO_EDIT
        if (showContextStrip) {
            Column(
                modifier =
                    Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 12.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (currentMission?.isRunning == true) {
                    LinearProgressIndicator(
                        color = colors.accent,
                        trackColor = colors.border,
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                    )
                }

                if (activeTopic.isNotBlank() || estCtx >= 10_000 || activeApproval != ApprovalMode.AUTO_EDIT) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (activeTopic.isNotBlank()) {
                                Surface(shape = RoundedCornerShape(4.dp), color = colors.accentMuted) {
                                    Text(
                                        text = activeTopic,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val modeTint =
                                when (activeApproval) {
                                    ApprovalMode.PLAN -> colors.accent
                                    ApprovalMode.AUTO_EDIT -> colors.success
                                    ApprovalMode.YOLO -> colors.warning
                                    ApprovalMode.DEFAULT -> colors.secondaryForeground
                                }
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, modeTint.copy(alpha = 0.5f)),
                                onClick = { coordinator.cycleApprovalMode() },
                            ) {
                                Text(
                                    text =
                                        when (activeApproval) {
                                            ApprovalMode.DEFAULT -> "Ask"
                                            ApprovalMode.AUTO_EDIT -> "Auto-Edit"
                                            ApprovalMode.PLAN -> "Plan"
                                            ApprovalMode.YOLO -> "Autonomous · Zero Prompts"
                                        },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = modeTint,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                            if (estCtx >= 10_000) {
                                Surface(
                                    shape = RoundedCornerShape(5.dp),
                                    color = colors.card,
                                    border = BorderStroke(1.dp, colors.border),
                                    onClick = { coordinator.compressActiveMission() },
                                ) {
                                    Text(
                                        text = "${estCtx / 1000}k · Compact",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        color = colors.mutedForeground,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (needsCredentials) {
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
                                text = "Add an API key or local endpoint in Settings to run AI missions.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryForeground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text("Setup", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = colors.border)
        }

        // Desktop-style Notebook Mission Timeline (NO chat bubbles)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val timeline = currentMission?.timeline.orEmpty()
            if (timeline.isEmpty() && currentMission?.isRunning != true) {
                EmptyMissionCanvas(
                    workspaceName = activeWorkspace.name,
                    fileCount = workspaceFiles.size,
                    onOpenSetupGuide = { onOpenSetupGuide(SetupGuideStep.WELCOME) },
                    onLaunchPrompt = { coordinator.submitPrompt(it) },
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(timeline, key = { it.id }) { entry ->
                        TimelineBlockItem(
                            entry = entry,
                            onRunInTerminal = { cmd -> coordinator.sendCodeToTerminal(cmd) },
                            onOpenArtifact = { record -> coordinator.openArtifact(record, isDesktopLayout) },
                            onExecuteArtifact = { record -> coordinator.executeArtifactPlan(record) },
                        )
                    }
                }
            }
        }

        // Inline NeedsYou Action Card pinned right above Composer
        if (activeGates.isNotEmpty()) {
            InlineNeedsYouGateCard(
                gate = activeGates.first(),
                remaining = activeGates.size - 1,
                onResolve = { gateId, decision -> coordinator.resolveGate(gateId, decision) },
            )
        }

        // Queued follow-up messages when agent is busy (run sequentially on finish, or tap Steer Now)
        if (queuedForMission.isNotEmpty()) {
            QueuedMessagesStrip(
                items = queuedForMission,
                onSteerNow = { queueItemId -> coordinator.steerQueuedPromptNow(resolvedMissionId, queueItemId) },
                onCancel = { queueItemId -> coordinator.cancelQueuedPrompt(resolvedMissionId, queueItemId) },
            )
        }

        // Dynamic Antigravity Composer
        DynamicComposerBar(
            isRunning = currentMission?.isRunning == true,
            queuedCount = queuedForMission.size,
            mode = config.defaultMode,
            thinkingMode = config.thinkingMode,
            modelLabel = modelLabel,
            needsCredentials = needsCredentials,
            inputText = currentDraft.text,
            mediaParts = currentDraft.mediaParts,
            attachments = attachments,
            workspaceFiles = workspaceFiles,
            workspaceRoot = File(activeWorkspace.path),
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
            onOpenModelSelector = { showModelSwitcher = true },
            onAttachFile = { coordinator.attachFile(it) },
            onAttachSpecial = { kind ->
                when (kind) {
                    ContextAttachmentKind.TERMINAL ->
                        coordinator.addAttachment(ContextAttachment("terminal:latest", kind, "Terminal"))
                    ContextAttachmentKind.BROWSER ->
                        coordinator.addAttachment(ContextAttachment("browser:latest", kind, "Browser DOM"))
                    ContextAttachmentKind.CHANGES ->
                        coordinator.addAttachment(ContextAttachment("git:diff", kind, "Git Diff"))
                    ContextAttachmentKind.FILE -> Unit
                }
            },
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickModelSwitcherDialog(
    coordinator: StudioCoordinator,
    onDismiss: () -> Unit,
    onOpenProviderSettings: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val config by coordinator.config.collectAsState()
    val resolved = remember(config) { config.resolveActiveProviderAndModel() }
    val activeProvId = resolved?.first?.id?.toString() ?: config.activeProviderId
    val activeModelId = resolved?.second?.modelId ?: config.activeModelId

    var filterText by remember { mutableStateOf("") }
    var customModelDraft by remember(activeModelId) { mutableStateOf(activeModelId) }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier =
                Modifier.fillMaxWidth(0.94f)
                    .widthIn(max = 640.dp)
                    .heightIn(max = 680.dp)
                    .navigationBarsPadding()
                    .imePadding(),
            shape = RoundedCornerShape(14.dp),
            color = colors.canvas,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Switch Model & Agent Mode",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.foreground,
                        )
                        Text(
                            text = "Active: ${resolved?.first?.name ?: "None"} · $activeModelId",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close", tint = colors.foreground)
                    }
                }

                HorizontalDivider(color = colors.border)

                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AgentMode.entries.forEach { modeItem ->
                            val selected = config.defaultMode == modeItem
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = if (selected) colors.accentMuted else colors.card,
                                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                                onClick = { coordinator.setMode(modeItem) },
                            ) {
                                Text(
                                    text = modeItem.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) colors.accent else colors.secondaryForeground,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                        AgentThinkingMode.entries.forEach { tMode ->
                            val selected = config.thinkingMode == tMode
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = if (selected) colors.accentMuted else colors.card,
                                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                                onClick = { coordinator.setThinkingMode(tMode) },
                            ) {
                                Text(
                                    text = "Think: ${tMode.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) colors.accent else colors.secondaryForeground,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = filterText,
                        onValueChange = { filterText = it },
                        placeholder = { Text("Search models across configured providers…", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    val sortedProviders =
                        remember(config.providers, activeProvId) {
                            config.providers.sortedByDescending { it.id.toString() == activeProvId }
                        }

                    sortedProviders.forEach { provider ->
                        val isProvActive = provider.id.toString() == activeProvId
                        val matchingModels =
                            remember(provider.models, filterText) {
                                val list =
                                    if (filterText.isBlank()) provider.models
                                    else
                                        provider.models.filter {
                                            it.modelId.contains(filterText, ignoreCase = true) ||
                                                it.displayName.contains(filterText, ignoreCase = true)
                                        }
                                list.take(if (filterText.isBlank()) 24 else 48)
                            }
                        if (matchingModels.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = colors.card,
                                border =
                                    BorderStroke(
                                        1.dp,
                                        if (isProvActive) colors.accent.copy(alpha = 0.7f) else colors.border,
                                    ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(11.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = provider.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = colors.foreground,
                                        )
                                        Text(
                                            text = "${provider.models.size} models",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.mutedForeground,
                                        )
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        matchingModels.forEach { model ->
                                            val selected =
                                                isProvActive && model.modelId.equals(activeModelId, ignoreCase = true)
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = if (selected) colors.accent else colors.secondary,
                                                onClick = {
                                                    coordinator.selectModel(provider.id.toString(), model.modelId)
                                                    onDismiss()
                                                },
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    if (selected) {
                                                        Icon(
                                                            Icons.Outlined.Check,
                                                            null,
                                                            tint = colors.onAccent,
                                                            modifier = Modifier.size(12.dp),
                                                        )
                                                    }
                                                    Text(
                                                        text = model.displayName.ifEmpty { model.modelId },
                                                        fontSize = 11.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = if (selected) colors.onAccent else colors.foreground,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (resolved != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = customModelDraft,
                                onValueChange = { customModelDraft = it },
                                label = { Text("Custom model for ${resolved.first.name}", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.accent,
                                onClick = {
                                    if (customModelDraft.isNotBlank()) {
                                        coordinator.selectModel(resolved.first.id.toString(), customModelDraft.trim())
                                        onDismiss()
                                    }
                                },
                            ) {
                                Text(
                                    text = "Use",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onAccent,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = colors.border)
                Row(
                    modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.border),
                        onClick = onOpenProviderSettings,
                    ) {
                        Text(
                            text = "Add Keys / Fetch Live Models",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    Surface(shape = RoundedCornerShape(8.dp), color = colors.secondary, onClick = onDismiss) {
                        Text(
                            text = "Done",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.foreground,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineBlockItem(
    entry: TimelineEntry,
    onRunInTerminal: (String) -> Unit,
    onOpenArtifact: (ArtifactRecord) -> Unit,
    onExecuteArtifact: (ArtifactRecord) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    when (entry) {
        is TimelineEntry.PromptEntry -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.promptSurface,
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "PROMPT · ${entry.mode.label.uppercase()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                        )
                    }
                    Text(text = entry.text, style = MaterialTheme.typography.bodyMedium, color = colors.foreground)
                    if (entry.attachmentLabels.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            entry.attachmentLabels.forEach { label ->
                                Surface(shape = RoundedCornerShape(5.dp), color = colors.accentMuted) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.link,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        is TimelineEntry.ReasoningEntry -> {
            var expanded by remember(entry.id) { mutableStateOf(entry.isStreaming) }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.sidebar,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Psychology,
                                null,
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text =
                                    if (entry.isStreaming) "Thinking…"
                                    else "Thought ${(entry.elapsedMs / 1000f).format1()}s",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.secondaryForeground,
                            )
                        }
                        Icon(
                            if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = "Toggle reasoning",
                            tint = colors.mutedForeground,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AnimatedVisibility(visible = expanded) {
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        is TimelineEntry.NarrativeEntry -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    MarkdownBlockRenderer(markdown = entry.markdown, onRunInTerminal = onRunInTerminal)
                }
            }
        }

        is TimelineEntry.ToolStepEntry -> {
            var userToggled by remember(entry.id) { mutableStateOf(false) }
            var manualExpanded by remember(entry.id) { mutableStateOf(false) }
            var showFullOutput by remember(entry.id) { mutableStateOf(false) }
            val hasExpandableBody = entry.diffPreview != null || entry.outputText.isNotBlank()
            val expanded =
                if (userToggled) manualExpanded
                else
                    (entry.diffPreview != null ||
                        entry.status == ToolStepStatus.ERROR ||
                        entry.status == ToolStepStatus.DENIED ||
                        entry.outputText.isNotBlank())
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            val borderCol =
                when (entry.status) {
                    ToolStepStatus.AWAITING_APPROVAL -> colors.warning.copy(alpha = 0.6f)
                    ToolStepStatus.RUNNING -> colors.accent.copy(alpha = 0.6f)
                    ToolStepStatus.ERROR,
                    ToolStepStatus.DENIED -> colors.error.copy(alpha = 0.55f)
                    ToolStepStatus.COMPLETED -> colors.border
                }
            val badgeCol =
                when (entry.status) {
                    ToolStepStatus.AWAITING_APPROVAL -> colors.warning
                    ToolStepStatus.RUNNING -> colors.accent
                    ToolStepStatus.COMPLETED -> colors.success
                    ToolStepStatus.DENIED,
                    ToolStepStatus.ERROR -> colors.error
                }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.sidebar,
                border = BorderStroke(1.dp, borderCol),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().clickable(enabled = hasExpandableBody) {
                                userToggled = true
                                manualExpanded = !expanded
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (entry.status == ToolStepStatus.RUNNING) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = colors.accent,
                                modifier = Modifier.size(13.dp),
                            )
                        } else {
                            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(badgeCol))
                        }
                        Text(text = entry.category, style = MaterialTheme.typography.labelSmall, color = badgeCol)
                        Text(
                            text = entry.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (entry.addedLines > 0 || entry.removedLines > 0) {
                            Text(
                                text = "+${entry.addedLines} -${entry.removedLines}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.link,
                            )
                        } else if (entry.durationMs > 0) {
                            Text(
                                text = "${entry.durationMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.mutedForeground,
                            )
                        }
                        if (hasExpandableBody) {
                            Icon(
                                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = if (expanded) "Collapse output" else "Expand output",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    AnimatedVisibility(visible = expanded && hasExpandableBody) {
                        Column(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            entry.diffPreview?.let { diff ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.canvas,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        diff.lines().take(60).forEach { line ->
                                            val bg =
                                                when {
                                                    line.startsWith("+") && !line.startsWith("+++") ->
                                                        colors.diffAddedBg
                                                    line.startsWith("-") && !line.startsWith("---") ->
                                                        colors.diffRemovedBg
                                                    else -> Color.Transparent
                                                }
                                            val fg =
                                                when {
                                                    line.startsWith("+++") || line.startsWith("---") -> colors.link
                                                    line.startsWith("+") -> colors.success
                                                    line.startsWith("-") -> colors.error
                                                    else -> colors.secondaryForeground
                                                }
                                            Text(
                                                text = line,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                color = fg,
                                                modifier =
                                                    Modifier.fillMaxWidth().background(bg).padding(horizontal = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            if (entry.outputText.isNotBlank()) {
                                val allLines = entry.outputText.lines()
                                val displayLines =
                                    if (showFullOutput || allLines.size <= 14) allLines.take(120) else allLines.take(14)
                                val displayBody = displayLines.joinToString("\n").take(4500)
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.canvas,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "${allLines.size} lines",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.mutedForeground,
                                            )
                                            IconButton(
                                                onClick = {
                                                    clipboard.setText(
                                                        androidx.compose.ui.text.AnnotatedString(entry.outputText)
                                                    )
                                                },
                                                modifier = Modifier.size(20.dp),
                                            ) {
                                                Icon(
                                                    Icons.Outlined.ContentCopy,
                                                    "Copy tool output",
                                                    tint = colors.mutedForeground,
                                                    modifier = Modifier.size(12.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = displayBody,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color =
                                                if (entry.status == ToolStepStatus.ERROR) colors.error
                                                else colors.secondaryForeground,
                                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        )
                                        if (allLines.size > 14) {
                                            Text(
                                                text =
                                                    if (showFullOutput) "Show fewer lines"
                                                    else "Show all (${allLines.size} lines)…",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.accent,
                                                modifier =
                                                    Modifier.clickable { showFullOutput = !showFullOutput }
                                                        .padding(top = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        is TimelineEntry.TaskBoardEntry -> {
            val done = entry.tasks.count { it.state == TaskState.COMPLETED }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(entry.title, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                        Text(
                            "$done/${entry.tasks.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.success,
                        )
                    }
                    entry.tasks.forEach { t ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector =
                                    when (t.state) {
                                        TaskState.COMPLETED -> Icons.Outlined.CheckCircle
                                        TaskState.FAILED -> Icons.Outlined.ErrorOutline
                                        else -> Icons.Outlined.RadioButtonUnchecked
                                    },
                                contentDescription = null,
                                tint =
                                    when (t.state) {
                                        TaskState.COMPLETED -> colors.success
                                        TaskState.IN_PROGRESS -> colors.accent
                                        TaskState.FAILED -> colors.error
                                        TaskState.PENDING -> colors.mutedForeground
                                    },
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = t.title,
                                style = MaterialTheme.typography.bodySmall,
                                color =
                                    if (t.state == TaskState.COMPLETED) colors.mutedForeground else colors.foreground,
                            )
                        }
                    }
                }
            }
        }

        is TimelineEntry.ArtifactEntry -> {
            val record = ArtifactRecord(entry.artifactId, entry.kind, entry.title, entry.markdown, entry.timestamp)
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Description,
                                null,
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                entry.kind.label.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.secondary,
                                onClick = { onOpenArtifact(record) },
                            ) {
                                Text(
                                    "Open",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.foreground,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            if (entry.kind == dev.algospider.agent.kernel.ArtifactKind.IMPLEMENTATION_PLAN) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.accent,
                                    onClick = { onExecuteArtifact(record) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.PlayArrow,
                                            null,
                                            tint = colors.onAccent,
                                            modifier = Modifier.size(13.dp),
                                        )
                                        Text(
                                            "Proceed",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onAccent,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Text(entry.title, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                    Text(
                        text = entry.markdown.lines().take(5).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        is TimelineEntry.SubagentEntry -> {
            var expanded by remember(entry.id) { mutableStateOf(false) }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.sidebarElevated,
                border =
                    BorderStroke(1.dp, if (entry.status == ToolStepStatus.RUNNING) colors.accent else colors.border),
                onClick = { expanded = !expanded },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.AccountTree, null, tint = colors.link, modifier = Modifier.size(15.dp))
                        Text(
                            "Subagent · ${entry.role}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.link,
                        )
                        Text(
                            text = entry.task,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (entry.status == ToolStepStatus.RUNNING) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = colors.accent,
                                modifier = Modifier.size(12.dp),
                            )
                        } else {
                            Text(
                                "${entry.elapsedMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.mutedForeground,
                            )
                        }
                    }
                    AnimatedVisibility(visible = expanded && entry.outputSummary.isNotBlank()) {
                        MarkdownBlockRenderer(
                            markdown = entry.outputSummary,
                            onRunInTerminal = onRunInTerminal,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        }

        is TimelineEntry.QuestionGateEntry -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.sidebar,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.question, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                    if (entry.answerText != null) {
                        Text(
                            "Answered: ${entry.answerText}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.success,
                        )
                    }
                }
            }
        }

        is TimelineEntry.TopicEntry -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.accentMuted.copy(alpha = 0.65f),
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Outlined.AutoAwesome, null, tint = colors.accent, modifier = Modifier.size(14.dp))
                        Text(entry.title, style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    }
                    if (entry.strategicIntent.isNotBlank()) {
                        Text(
                            entry.strategicIntent,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                        )
                    }
                    if (entry.summary.isNotBlank()) {
                        Text(
                            entry.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                }
            }
        }

        is TimelineEntry.ContextCompressedEntry -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.sidebarElevated,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Context compacted: ${entry.beforeTokens} → ${entry.afterTokens} tok",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.secondaryForeground,
                    )
                    Text(
                        "${entry.archivedTurns} archived",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                    )
                }
            }
        }

        is TimelineEntry.SteeringEntry -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.accentMuted,
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, null, tint = colors.accent, modifier = Modifier.size(14.dp))
                    Text(
                        "Steered: ${entry.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.foreground,
                    )
                }
            }
        }

        is TimelineEntry.ErrorEntry -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.error.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.ErrorOutline, null, tint = colors.error, modifier = Modifier.size(16.dp))
                    Text(entry.message, style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
            }
        }
    }
}

@Composable
private fun InlineNeedsYouGateCard(gate: NeedsYouGate, remaining: Int, onResolve: (String, ApprovalDecision) -> Unit) {
    val colors = LocalAntigravityColors.current
    var replyDraft by remember(gate.gateId) { mutableStateOf("") }

    Surface(
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = colors.sidebarElevated,
        border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Outlined.NotificationsActive,
                        null,
                        tint = colors.warning,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text =
                            when (gate) {
                                is NeedsYouGate.ToolApproval ->
                                    listOfNotNull(
                                            "NEEDS YOU",
                                            gate.riskTierLabel,
                                            gate.mcpServerName?.let { "MCP:$it" },
                                            gate.summary,
                                        )
                                        .joinToString(" · ")
                                is NeedsYouGate.UserQuestion -> "AGENT QUESTION"
                                is NeedsYouGate.PlanApproval -> "APPROVE IMPLEMENTATION PLAN"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (remaining > 0) {
                    Text(
                        "+$remaining queued",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                    )
                }
            }

            when (gate) {
                is NeedsYouGate.ToolApproval -> {
                    if (!gate.diffPreview.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.canvas,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                gate.diffPreview!!.lines().take(10).forEach { line ->
                                    val c =
                                        when {
                                            line.startsWith("+") -> colors.success
                                            line.startsWith("-") -> colors.error
                                            else -> colors.secondaryForeground
                                        }
                                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = c)
                                }
                            }
                        }
                    } else {
                        Text(
                            gate.inputJson.take(180),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = colors.secondaryForeground,
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.success.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveOnce) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Outlined.Check, null, tint = colors.success, modifier = Modifier.size(14.dp))
                                Text("Approve", style = MaterialTheme.typography.labelSmall, color = colors.success)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.accentMuted,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveForMission) },
                        ) {
                            Text(
                                "Always in Mission",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        if (gate.mcpServerName != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveMcpServer) },
                            ) {
                                Text(
                                    "Trust Server",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        } else if (gate.canSaveAlwaysRule) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveAndSaveRule) },
                            ) {
                                Text(
                                    "Always & Save",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.error.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.Deny()) },
                        ) {
                            Text(
                                "Deny",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                is NeedsYouGate.PlanApproval -> {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                    ) {
                        Text(
                            text = gate.planMarkdown.take(1800),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                            modifier = Modifier.padding(10.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.success.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApprovePlan(ApprovalMode.AUTO_EDIT)) },
                        ) {
                            Text(
                                "Approve & Auto-Edit",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.success,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.accentMuted,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApprovePlan(ApprovalMode.DEFAULT)) },
                        ) {
                            Text(
                                "Approve (Confirm Edits)",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.error.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.Deny("Revise plan requested")) },
                        ) {
                            Text(
                                "Revise",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                is NeedsYouGate.UserQuestion -> {
                    val questions =
                        gate.questions.ifEmpty {
                            listOf(
                                QuestionSpec(
                                    question = gate.question,
                                    header = "Question",
                                    type = if (gate.options.isNotEmpty()) "choice" else "text",
                                    options =
                                        gate.options.map {
                                            dev.algospider.agent.kernel.confirmation.QuestionOption(it, "")
                                        },
                                )
                            )
                        }
                    val singleFastMode = questions.size == 1 && !questions.first().multiSelect
                    var selectedByIndex by remember(gate.gateId) { mutableStateOf<Map<Int, List<String>>>(emptyMap()) }
                    var customByIndex by remember(gate.gateId) { mutableStateOf<Map<Int, String>>(emptyMap()) }

                    if (singleFastMode) {
                        val q = questions.first()
                        if (q.header.isNotBlank() && q.header != "Question") {
                            Text(
                                q.header.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                            )
                        }
                        Text(q.question, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                        if (q.options.isNotEmpty()) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                modifier =
                                    Modifier.fillMaxWidth().heightIn(max = 190.dp).verticalScroll(rememberScrollState()),
                            ) {
                                q.options.forEach { opt ->
                                    Surface(
                                        shape = RoundedCornerShape(7.dp),
                                        color = colors.card,
                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                                        onClick = { onResolve(gate.gateId, ApprovalDecision.Answer(opt.label)) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                            Text(
                                                opt.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.foreground,
                                            )
                                            if (opt.description.isNotBlank()) {
                                                Text(
                                                    opt.description,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.secondaryForeground,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (q.type == "yesno") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("Yes", "No").forEach { choice ->
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colors.card,
                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                        onClick = { onResolve(gate.gateId, ApprovalDecision.Answer(choice)) },
                                    ) {
                                        Text(
                                            choice,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.foreground,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = replyDraft,
                                onValueChange = { replyDraft = it },
                                placeholder = {
                                    Text(q.placeholder ?: "Custom reply…", style = MaterialTheme.typography.bodySmall)
                                },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.accent,
                                onClick = {
                                    if (replyDraft.isNotBlank()) {
                                        onResolve(gate.gateId, ApprovalDecision.Answer(replyDraft))
                                        replyDraft = ""
                                    }
                                },
                            ) {
                                Text(
                                    "Reply",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onAccent,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier =
                                Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        ) {
                            questions.forEachIndexed { idx, q ->
                                val picked = selectedByIndex[idx].orEmpty()
                                val customText = customByIndex[idx].orEmpty()
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "${q.header} (${idx + 1}/${questions.size})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                        )
                                        if (q.multiSelect) {
                                            Text(
                                                "Multi-select",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.mutedForeground,
                                            )
                                        }
                                    }
                                    Text(
                                        q.question,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.foreground,
                                    )
                                    val opts =
                                        if (q.options.isEmpty() && q.type == "yesno") {
                                            listOf(
                                                dev.algospider.agent.kernel.confirmation.QuestionOption("Yes", ""),
                                                dev.algospider.agent.kernel.confirmation.QuestionOption("No", ""),
                                            )
                                        } else {
                                            q.options
                                        }
                                    opts.forEach { opt ->
                                        val isSelected = opt.label in picked
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (isSelected) colors.accentMuted else colors.card,
                                            border =
                                                BorderStroke(1.dp, if (isSelected) colors.accent else colors.border),
                                            onClick = {
                                                val next =
                                                    if (q.multiSelect) {
                                                        if (isSelected) picked - opt.label else picked + opt.label
                                                    } else {
                                                        listOf(opt.label)
                                                    }
                                                selectedByIndex = selectedByIndex + (idx to next)
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    if (isSelected) Icons.Outlined.Check
                                                    else Icons.Outlined.RadioButtonUnchecked,
                                                    null,
                                                    tint = if (isSelected) colors.accent else colors.mutedForeground,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        opt.label,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.foreground,
                                                    )
                                                    if (opt.description.isNotBlank()) {
                                                        Text(
                                                            opt.description,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = colors.secondaryForeground,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (opts.isEmpty() || q.placeholder != null) {
                                        OutlinedTextField(
                                            value = customText,
                                            onValueChange = { customByIndex = customByIndex + (idx to it) },
                                            placeholder = {
                                                Text(
                                                    q.placeholder ?: "Custom answer…",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                        val formattedLines =
                            questions.mapIndexedNotNull { idx, q ->
                                val parts = selectedByIndex[idx].orEmpty()
                                val custom = customByIndex[idx].orEmpty().trim()
                                val combined =
                                    (parts + listOfNotNull(custom.takeIf { it.isNotBlank() })).joinToString(", ")
                                combined.takeIf { it.isNotBlank() }?.let { "${q.header}: $it" }
                            }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (formattedLines.isNotEmpty()) colors.accent else colors.card,
                                onClick = {
                                    if (formattedLines.isNotEmpty()) {
                                        onResolve(
                                            gate.gateId,
                                            ApprovalDecision.Answer(formattedLines.joinToString("\n")),
                                        )
                                    }
                                },
                            ) {
                                Text(
                                    "Submit (${formattedLines.size}/${questions.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color =
                                        if (formattedLines.isNotEmpty()) colors.onAccent else colors.mutedForeground,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedMessagesStrip(
    items: List<QueuedPromptItem>,
    onSteerNow: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    Column(
        modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "QUEUED (${items.size}) · Runs automatically after current task",
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            color = colors.accent,
        )
        items.forEachIndexed { idx, item ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${idx + 1}. ${item.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = colors.accentMuted,
                        onClick = { onSteerNow(item.id) },
                    ) {
                        Text(
                            text = "Steer",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                    IconButton(onClick = { onCancel(item.id) }, modifier = Modifier.size(22.dp)) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "Cancel queued prompt",
                            tint = colors.mutedForeground,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DynamicComposerBar(
    isRunning: Boolean,
    queuedCount: Int,
    mode: AgentMode,
    thinkingMode: AgentThinkingMode,
    modelLabel: String,
    needsCredentials: Boolean,
    inputText: String,
    mediaParts: List<UIMessagePart>,
    attachments: List<ContextAttachment>,
    workspaceFiles: List<File>,
    workspaceRoot: File,
    onInputTextChange: (String) -> Unit,
    onAddMediaPart: (UIMessagePart) -> Unit,
    onRemoveMediaPart: (Int) -> Unit,
    onCycleMode: () -> Unit,
    onCycleThinking: () -> Unit,
    onOpenModelSelector: () -> Unit,
    onAttachFile: (File) -> Unit,
    onAttachSpecial: (ContextAttachmentKind) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: (String, List<UIMessagePart>) -> Unit,
    onStop: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var showMentionMenu by remember { mutableStateOf(false) }
    var showSlashMenu by remember { mutableStateOf(false) }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri ?: return@rememberLauncherForActivityResult
            val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
            onAddMediaPart(
                if (mime.startsWith("image/")) {
                    UIMessagePart.Image(url = uri.toString())
                } else {
                    UIMessagePart.Document(url = uri.toString(), fileName = uri.lastPathSegment ?: "file", mime = mime)
                }
            )
        }

    val mentionQuery =
        remember(inputText) {
            val lastAt = inputText.lastIndexOf('@')
            if (lastAt >= 0 && !inputText.substring(lastAt).contains(' ')) inputText.substring(lastAt + 1).lowercase()
            else ""
        }
    val slashQuery =
        remember(inputText) {
            if (inputText.startsWith("/") && !inputText.contains(' ')) inputText.drop(1).lowercase() else ""
        }

    Column(modifier = Modifier.fillMaxWidth().background(colors.sidebar).navigationBarsPadding().imePadding()) {
        HorizontalDivider(thickness = 1.dp, color = colors.border)

        AnimatedVisibility(visible = showMentionMenu) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).heightIn(max = 200.dp),
            ) {
                LazyColumn(modifier = Modifier.padding(6.dp)) {
                    item(key = "spec") {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            PickerRow(
                                Icons.Outlined.Terminal,
                                colors.success,
                                "@terminal",
                                "Attach latest PTY / command output",
                            ) {
                                onAttachSpecial(ContextAttachmentKind.TERMINAL)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                showMentionMenu = false
                            }
                            PickerRow(
                                Icons.Outlined.Language,
                                colors.accent,
                                "@browser",
                                "Attach current WebView DOM & console logs",
                            ) {
                                onAttachSpecial(ContextAttachmentKind.BROWSER)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                showMentionMenu = false
                            }
                            PickerRow(
                                Icons.Outlined.Difference,
                                colors.warning,
                                "@changes",
                                "Attach active workspace git diff",
                            ) {
                                onAttachSpecial(ContextAttachmentKind.CHANGES)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                showMentionMenu = false
                            }
                        }
                    }
                    val matching =
                        workspaceFiles
                            .filter { mentionQuery.isEmpty() || it.name.contains(mentionQuery, true) }
                            .take(14)
                    items(matching, key = { it.absolutePath }) { f ->
                        val rel = PathSafety.relativePath(workspaceRoot, f)
                        PickerRow(Icons.Outlined.Code, colors.link, f.name, rel) {
                            onAttachFile(f)
                            stripTrigger(inputText, '@') { onInputTextChange(it) }
                            showMentionMenu = false
                        }
                    }
                }
            }
        }

        AnimatedVisibility(visible = showSlashMenu) {
            val filtered =
                DynamicContextAssembler.builtInSlashActions.filter {
                    slashQuery.isEmpty() || it.command.contains(slashQuery, true)
                }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).heightIn(max = 200.dp),
            ) {
                LazyColumn(modifier = Modifier.padding(6.dp)) {
                    items(filtered, key = { it.command }) { cmd ->
                        PickerRow(
                            Icons.Outlined.Bolt,
                            colors.accent,
                            "/${cmd.command} — ${cmd.title}",
                            cmd.description,
                        ) {
                            onInputTextChange("/${cmd.command} ")
                            showSlashMenu = false
                        }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                if (attachments.isNotEmpty() || mediaParts.isNotEmpty()) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        attachments.forEach { att ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.accentMuted,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                                onClick = { onRemoveAttachment(att.id) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        "@${att.label}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.foreground,
                                    )
                                    Icon(
                                        Icons.Outlined.Close,
                                        "Remove",
                                        tint = colors.mutedForeground,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                        mediaParts.forEachIndexed { idx, p ->
                            val lbl = if (p is UIMessagePart.Document) p.fileName else "Image ${idx + 1}"
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.secondary,
                                onClick = { onRemoveMediaPart(idx) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(lbl, style = MaterialTheme.typography.labelSmall, color = colors.foreground)
                                    Icon(
                                        Icons.Outlined.Close,
                                        "Remove",
                                        tint = colors.mutedForeground,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp, max = 140.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (inputText.isEmpty()) {
                        Text(
                            if (isRunning)
                                "Type to queue next message${if (queuedCount > 0) " ($queuedCount queued)" else ""}…"
                            else "Ask or build… (@ context, / commands)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.placeholder,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = inputText,
                        onValueChange = { v ->
                            onInputTextChange(v)
                            showSlashMenu = v.startsWith("/") && !v.contains(' ')
                            val lastAt = v.lastIndexOf('@')
                            showMentionMenu = lastAt >= 0 && !v.substring(lastAt).contains(' ')
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.foreground),
                        cursorBrush = SolidColor(colors.accent),
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier =
                            Modifier.weight(1f)
                                .padding(end = 2.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .horizontalScroll(rememberScrollState()),
                    ) {
                        IconButton(onClick = { picker.launch("*/*") }, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Outlined.Add,
                                "Attach",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                showMentionMenu = !showMentionMenu
                                showSlashMenu = false
                            },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Outlined.AlternateEmail,
                                "Mention context",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.secondary,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = onCycleMode,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector =
                                        when (mode) {
                                            AgentMode.PLANNING -> Icons.Outlined.Psychology
                                            AgentMode.FAST -> Icons.Outlined.Bolt
                                            AgentMode.AUTONOMOUS -> Icons.Outlined.RocketLaunch
                                        },
                                    contentDescription = null,
                                    tint =
                                        when (mode) {
                                            AgentMode.PLANNING -> colors.accent
                                            AgentMode.FAST -> colors.success
                                            AgentMode.AUTONOMOUS -> colors.warning
                                        },
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(mode.label, style = MaterialTheme.typography.labelSmall, color = colors.foreground)
                            }
                        }

                        val thinkingEnabled = thinkingMode != AgentThinkingMode.OFF
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = if (thinkingEnabled) colors.accentMuted else colors.sidebarElevated,
                            border =
                                BorderStroke(
                                    1.dp,
                                    if (thinkingEnabled) colors.accent.copy(alpha = 0.55f) else colors.border,
                                ),
                            onClick = onCycleThinking,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Psychology,
                                    contentDescription = "Thinking mode",
                                    tint = if (thinkingEnabled) colors.accent else colors.mutedForeground,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = if (thinkingEnabled) "Think · ${thinkingMode.label}" else "Think · Off",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (thinkingEnabled) colors.accent else colors.secondaryForeground,
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.sidebarElevated,
                            border =
                                BorderStroke(
                                    1.dp,
                                    if (needsCredentials) colors.warning.copy(alpha = 0.6f) else colors.border,
                                ),
                            onClick = onOpenModelSelector,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (needsCredentials)
                                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(colors.warning))
                                Text(
                                    text = modelLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.secondaryForeground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(min = 64.dp, max = 188.dp),
                                )
                                Icon(
                                    Icons.Outlined.KeyboardArrowDown,
                                    null,
                                    tint = colors.mutedForeground,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }

                    if (isRunning) {
                        val hasQueueDraft =
                            inputText.isNotBlank() || attachments.isNotEmpty() || mediaParts.isNotEmpty()
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (hasQueueDraft) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.accent,
                                    onClick = {
                                        val t = inputText
                                        val mp = mediaParts
                                        onInputTextChange("")
                                        showMentionMenu = false
                                        showSlashMenu = false
                                        onSend(t, mp)
                                    },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.Send,
                                            "Queue message",
                                            tint = colors.onAccent,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Text(
                                            "Queue",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onAccent,
                                        )
                                    }
                                }
                            }
                            Surface(
                                shape = CircleShape,
                                color = colors.error,
                                onClick = onStop,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Outlined.Stop,
                                        "Stop mission",
                                        tint = colors.onAccent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        val ready = inputText.isNotBlank() || attachments.isNotEmpty() || mediaParts.isNotEmpty()
                        Surface(
                            shape = CircleShape,
                            color = if (ready) colors.accent else colors.secondary,
                            onClick = {
                                if (!ready) return@Surface
                                val t = inputText
                                val mp = mediaParts
                                onInputTextChange("")
                                showMentionMenu = false
                                showSlashMenu = false
                                onSend(t, mp)
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.Send,
                                    "Run prompt",
                                    tint = if (ready) colors.onAccent else colors.mutedForeground,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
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

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                onClick = onOpenSetupGuide,
            ) {
                Text(
                    text = "Setup & Guide",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.accent,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }

        Spacer(Modifier.height(4.dp))

        Text("Try a starting prompt", style = MaterialTheme.typography.labelMedium, color = colors.secondaryForeground)

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(starters) { prompt ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                    onClick = { onLaunchPrompt(prompt) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = prompt,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.foreground,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    label: String,
    detail: String,
    onClick: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                color = colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun stripTrigger(text: String, trigger: Char, apply: (String) -> Unit) {
    val idx = text.lastIndexOf(trigger)
    if (idx >= 0 && !text.substring(idx).contains(' ')) {
        apply(text.substring(0, idx).trimEnd())
    }
}

private fun Float.format1(): String = String.format(java.util.Locale.US, "%.1f", this)
