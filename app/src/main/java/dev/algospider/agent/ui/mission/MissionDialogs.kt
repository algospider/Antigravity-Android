@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.mission

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.MissionRecord
import dev.algospider.agent.kernel.RewindMode
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val CHECKPOINT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickModelSwitcherDialog(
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

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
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

                    val isKiloCurrentlyActive =
                        resolved?.first?.let {
                            it is ProviderSetting.OpenAI && ProviderUrlNormalizer.isKiloEndpoint(it.baseUrl)
                        } == true
                    if (!isKiloCurrentlyActive) {
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = colors.success.copy(alpha = 0.1f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                            onClick = {
                                coordinator.activateKiloKeylessDefault()
                                onDismiss()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "Kilo Gateway · Keyless Free",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.foreground,
                                    )
                                    Text(
                                        text = "Tap to use kilo-auto/free & live free models with no API key",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.secondaryForeground,
                                    )
                                }
                                Surface(shape = RoundedCornerShape(6.dp), color = colors.success) {
                                    Text(
                                        text = "Activate Free",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onAccent,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                    }

                    val sortedProviders =
                        remember(config.providers, activeProvId) {
                            config.providers.sortedByDescending { it.id.toString() == activeProvId }
                        }

                    sortedProviders.forEach { provider ->
                        val isProvActive = provider.id.toString() == activeProvId
                        val isKeylessProvider =
                            provider is ProviderSetting.OpenAI &&
                                ProviderUrlNormalizer.isKeylessEndpoint(provider.baseUrl)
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
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = provider.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = colors.foreground,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (isKeylessProvider) {
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = colors.success.copy(alpha = 0.14f),
                                                ) {
                                                    Text(
                                                        text = "KEYLESS",
                                                        fontSize = 9.sp,
                                                        color = colors.success,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                                    )
                                                }
                                            }
                                        }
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
                                            val modelFree =
                                                model.isFree || ProviderUrlNormalizer.isFreeModelId(model.modelId)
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
                                                        modifier = Modifier.weight(1f, fill = false),
                                                    )
                                                    if (
                                                        modelFree &&
                                                            !model.displayName.contains("free", ignoreCase = true)
                                                    ) {
                                                        Text(
                                                            text = "FREE",
                                                            fontSize = 9.sp,
                                                            color = if (selected) colors.onAccent else colors.success,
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
internal fun ContextAndEnvironmentDialog(
    mission: MissionRecord?,
    isModelFree: Boolean,
    workspacePath: String,
    storageTierLabel: String,
    gitBranch: String,
    gitChangesCount: Int,
    openEditorPath: String,
    memoryEntriesCount: Int,
    experienceCardsCount: Int,
    hooksCount: Int,
    preflightTools: List<String>,
    preflightSummary: String,
    onCompactNow: () -> Unit,
    onRunVerify: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val est = mission?.estimatedContextTokens ?: 0
    val limit = (mission?.contextWindowLimit ?: 128_000).coerceAtLeast(1)
    val ratio = (est.toFloat() / limit.toFloat()).coerceIn(0f, 1f)
    val promptTok = mission?.promptTokens ?: 0
    val compTok = mission?.completionTokens ?: 0
    val cachedTok = mission?.cachedTokens ?: 0
    val writeTok = mission?.cacheWriteTokens ?: 0
    val reasonTok = mission?.reasoningTokens ?: 0
    val costUsd = mission?.costUsd ?: 0.0
    val cacheHitPct =
        if (promptTok > 0) ((cachedTok.toFloat() / promptTok.toFloat()) * 100).toInt().coerceIn(0, 100) else 0

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("Context, Cache & Environment", color = colors.foreground) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Context Window: $est / $limit tokens (${(ratio * 100).toInt()}%)",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = colors.foreground,
                )
                LinearProgressIndicator(
                    progress = { ratio },
                    color = if (ratio > 0.75f) colors.warning else colors.accent,
                    trackColor = colors.border,
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                )
                Text(
                    buildString {
                        append("Prompt: $promptTok · Output: $compTok")
                        if (reasonTok > 0) append(" · Reasoning: $reasonTok")
                        append("\nCache Read: $cachedTok ($cacheHitPct%) · Cache Write: $writeTok")
                        append(
                            "\nCost: " +
                                when {
                                    costUsd > 0.0 -> String.format(Locale.US, "$%.5f USD", costUsd)
                                    isModelFree -> "FREE (Keyless / Zero Cost)"
                                    else -> "$0.0000"
                                }
                        )
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.secondaryForeground,
                )
                HorizontalDivider(color = colors.border)
                Text(
                    buildString {
                        append("Workspace: ").append(workspacePath)
                        append("\nStorage Tier: ").append(storageTierLabel)
                        if (gitBranch.isNotBlank()) {
                            append("\nGit Branch: ").append(gitBranch).append(" ($gitChangesCount changed)")
                        }
                        if (openEditorPath.isNotBlank()) {
                            append("\nActive Editor File: ").append(openEditorPath)
                        }
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = colors.secondaryForeground,
                )
                Text(
                    "Loaded Knowledge: $memoryEntriesCount memory/rule doc(s) · $experienceCardsCount REM card(s) · $hooksCount hook(s)",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.foreground,
                )
                if (preflightTools.isNotEmpty() || preflightSummary.isNotBlank()) {
                    Text(
                        "Workspace Toolchains: ${preflightTools.joinToString(", ").ifEmpty { preflightSummary }}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = colors.secondaryForeground,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onCompactNow) { Text("Compact Now") }
                Button(colors = ButtonDefaults.buttonColors(containerColor = colors.accent), onClick = onRunVerify) {
                    Text("Run /verify", color = colors.onAccent)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
internal fun CheckpointsBrowserDialog(
    checkpoints: List<CheckpointService.CheckpointEntry>,
    onRestore: (String) -> Unit,
    onAttach: (CheckpointService.CheckpointEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val zoneId = remember { ZoneId.systemDefault() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("Workspace Snapshots (${checkpoints.size})", color = colors.foreground) },
        text = {
            if (checkpoints.isEmpty()) {
                Text(
                    "Snapshots are captured automatically before every prompt turn and file edit.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryForeground,
                )
            } else {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    checkpoints.take(25).forEach { cp ->
                        val formattedTime =
                            remember(cp.timestampMs, zoneId) {
                                CHECKPOINT_TIME_FORMAT.format(Instant.ofEpochMilli(cp.timestampMs).atZone(zoneId))
                            }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.sidebarElevated,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    cp.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.foreground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "$formattedTime · ${cp.files.size} file(s)",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = colors.mutedForeground,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { onAttach(cp) }) { Text("Attach @cp") }
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                                        onClick = { onRestore(cp.id) },
                                    ) {
                                        Text("Restore Files", color = colors.onAccent)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
internal fun RewindAndForkDialog(
    entry: TimelineEntry.PromptEntry,
    onRewind: (RewindMode) -> Unit,
    onFork: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("Turn #${entry.turnIndex + 1} · Rewind or Fork", color = colors.foreground) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    entry.text.take(180),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryForeground,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                HorizontalDivider(color = colors.border)
                RewindActionOption(
                    icon = Icons.AutoMirrored.Outlined.Undo,
                    title = "Restore Files & Chat",
                    subtitle = "Roll back files to snapshot before this turn and edit prompt",
                    onClick = { onRewind(RewindMode.REWIND_FILES_AND_CONVERSATION) },
                )
                RewindActionOption(
                    icon = Icons.Outlined.Restore,
                    title = "Rewind Chat Only",
                    subtitle = "Keep current workspace edits; rewind chat and reload prompt",
                    onClick = { onRewind(RewindMode.REWIND_CONVERSATION_ONLY) },
                )
                RewindActionOption(
                    icon = Icons.Outlined.History,
                    title = "Restore Files Only",
                    subtitle = "Keep conversation history; restore files to turn snapshot",
                    onClick = { onRewind(RewindMode.RESTORE_FILES_ONLY) },
                )
                RewindActionOption(
                    icon = Icons.AutoMirrored.Outlined.CallSplit,
                    title = "Fork New Mission From Turn #${entry.turnIndex + 1}",
                    subtitle = "Branch an independent mission keeping this history prefix",
                    onClick = onFork,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RewindActionOption(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.sidebarElevated,
        border = BorderStroke(1.dp, colors.border),
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, null, tint = colors.accent, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = colors.foreground)
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = colors.secondaryForeground)
            }
        }
    }
}
