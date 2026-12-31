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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.ContextAttachment
import dev.algospider.agent.kernel.ContextAttachmentKind
import dev.algospider.agent.kernel.QueuedPromptItem
import dev.algospider.agent.kernel.SlashAction
import dev.algospider.agent.kernel.SlashCommandSource
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.mcp.McpDiscoveredResource
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun QueuedMessagesStrip(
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
internal fun ComposerAutocompletePopovers(
    showMentionMenu: Boolean,
    showSlashMenu: Boolean,
    inputText: String,
    workspaceFiles: List<File>,
    workspaceRoot: File,
    slashActions: List<SlashAction>,
    mcpResources: List<McpDiscoveredResource>,
    checkpoints: List<CheckpointService.CheckpointEntry>,
    onInputTextChange: (String) -> Unit,
    onAttachFile: (File) -> Unit,
    onAttachSpecial: (ContextAttachmentKind) -> Unit,
    onAttachMcpResource: (McpDiscoveredResource) -> Unit,
    onAttachCheckpoint: (CheckpointService.CheckpointEntry) -> Unit,
    onDismissMenus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalAntigravityColors.current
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
    val fuzzyMatches by
        produceState(initialValue = emptyList<File>(), showMentionMenu, mentionQuery, workspaceRoot) {
            value =
                if (showMentionMenu && mentionQuery.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        WorkspaceDiscovery.fuzzySearchFiles(workspaceRoot, mentionQuery, maxResults = 14)
                    }
                } else {
                    emptyList()
                }
        }

    Column(modifier = modifier.fillMaxWidth()) {
        AnimatedVisibility(visible = showMentionMenu) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).heightIn(max = 180.dp),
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
                                onDismissMenus()
                            }
                            PickerRow(
                                Icons.Outlined.Language,
                                colors.accent,
                                "@browser",
                                "Attach current WebView DOM & console logs",
                            ) {
                                onAttachSpecial(ContextAttachmentKind.BROWSER)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                onDismissMenus()
                            }
                            PickerRow(
                                Icons.Outlined.Difference,
                                colors.warning,
                                "@changes",
                                "Attach active workspace git diff",
                            ) {
                                onAttachSpecial(ContextAttachmentKind.CHANGES)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                onDismissMenus()
                            }
                        }
                    }
                    val matching =
                        if (mentionQuery.isBlank()) {
                            workspaceFiles.take(14)
                        } else if (fuzzyMatches.isNotEmpty()) {
                            fuzzyMatches
                        } else {
                            workspaceFiles
                                .filter { it.name.contains(mentionQuery, true) }
                                .sortedBy { file ->
                                    if (file.name.startsWith(mentionQuery, ignoreCase = true)) 0 else 1
                                }
                                .take(14)
                        }
                    items(matching, key = { it.absolutePath }) { f ->
                        val rel = PathSafety.relativePath(workspaceRoot, f)
                        PickerRow(Icons.Outlined.Code, colors.link, f.name, rel) {
                            onAttachFile(f)
                            stripTrigger(inputText, '@') { onInputTextChange(it) }
                            onDismissMenus()
                        }
                    }
                    if (mcpResources.isNotEmpty()) {
                        val matchingMcp =
                            mcpResources
                                .filter {
                                    mentionQuery.isEmpty() ||
                                        it.name.contains(mentionQuery, true) ||
                                        it.uri.contains(mentionQuery, true)
                                }
                                .take(8)
                        items(matchingMcp, key = { "${it.serverId}:${it.uri}" }) { res ->
                            PickerRow(
                                Icons.Outlined.DataObject,
                                colors.accent,
                                "@mcp:${res.name}",
                                "${res.serverName} · ${res.uri}",
                            ) {
                                onAttachMcpResource(res)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                onDismissMenus()
                            }
                        }
                    }
                    if (
                        checkpoints.isNotEmpty() &&
                            (mentionQuery.isEmpty() || "checkpoint".contains(mentionQuery, true))
                    ) {
                        items(checkpoints.take(4), key = { it.id }) { cp ->
                            PickerRow(
                                Icons.Outlined.History,
                                colors.link,
                                "@checkpoint: ${cp.label}",
                                "${cp.files.size} tracked file(s)",
                            ) {
                                onAttachCheckpoint(cp)
                                stripTrigger(inputText, '@') { onInputTextChange(it) }
                                onDismissMenus()
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(visible = showSlashMenu) {
            val filtered =
                remember(slashActions, slashQuery) {
                    slashActions
                        .filter {
                            slashQuery.isEmpty() ||
                                it.command.contains(slashQuery, true) ||
                                it.title.contains(slashQuery, true)
                        }
                        .sortedBy { cmd ->
                            val bare = cmd.command.removePrefix("/")
                            when {
                                slashQuery.isEmpty() -> 0
                                bare.equals(slashQuery, ignoreCase = true) -> 0
                                bare.startsWith(slashQuery, ignoreCase = true) -> 1
                                cmd.command.contains(slashQuery, ignoreCase = true) -> 2
                                else -> 3
                            }
                        }
                }
            val slashListState = rememberLazyListState()
            LaunchedEffect(slashQuery) { if (filtered.isNotEmpty()) slashListState.scrollToItem(0) }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).heightIn(max = 180.dp),
            ) {
                LazyColumn(state = slashListState, modifier = Modifier.padding(6.dp)) {
                    items(filtered, key = { "${it.source}:${it.command}" }) { cmd ->
                        val sourceLabel =
                            when (cmd.source) {
                                SlashCommandSource.BUILTIN -> ""
                                SlashCommandSource.WORKSPACE_WORKFLOW -> " [Workflow]"
                                SlashCommandSource.GLOBAL_COMMAND -> " [Global]"
                                SlashCommandSource.MCP_PROMPT -> " [MCP]"
                            }
                        PickerRow(
                            Icons.Outlined.Bolt,
                            colors.accent,
                            "${cmd.command}: ${cmd.title}$sourceLabel",
                            cmd.description,
                        ) {
                            onInputTextChange("${cmd.command} ")
                            onDismissMenus()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DynamicComposerBar(
    isRunning: Boolean,
    queuedCount: Int,
    mode: AgentMode,
    thinkingMode: AgentThinkingMode,
    approvalMode: ApprovalMode,
    modelLabel: String,
    isModelFree: Boolean,
    needsCredentials: Boolean,
    inputText: String,
    mediaParts: List<UIMessagePart>,
    attachments: List<ContextAttachment>,
    showMentionMenu: Boolean,
    onShowMentionMenuChange: (Boolean) -> Unit,
    onShowSlashMenuChange: (Boolean) -> Unit,
    onInputTextChange: (String) -> Unit,
    onAddMediaPart: (UIMessagePart) -> Unit,
    onRemoveMediaPart: (Int) -> Unit,
    onCycleMode: () -> Unit,
    onCycleThinking: () -> Unit,
    onCycleApproval: () -> Unit,
    onOpenModelSelector: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: (String, List<UIMessagePart>) -> Unit,
    onStop: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val ctx = LocalContext.current
    val focusManager = LocalFocusManager.current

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

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .background(colors.sidebar, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .navigationBarsPadding()
                .imePadding()
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = colors.sidebarElevated,
            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.75f)),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        modifier = Modifier.weight(1f, fill = false),
                        shape = RoundedCornerShape(999.dp),
                        color = colors.card,
                        border = if (needsCredentials) BorderStroke(1.dp, colors.warning.copy(alpha = 0.65f)) else null,
                        onClick = onOpenModelSelector,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (needsCredentials) {
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(colors.warning))
                            } else if (isModelFree) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.success.copy(alpha = 0.16f),
                                ) {
                                    Text(
                                        text = "FREE",
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.success,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            Text(
                                text = modelLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Icon(
                                Icons.Outlined.KeyboardArrowDown,
                                contentDescription = "Switch model",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    val approvalTint =
                        when (approvalMode) {
                            ApprovalMode.PLAN -> colors.accent
                            ApprovalMode.AUTO_EDIT -> colors.success
                            ApprovalMode.YOLO -> colors.warning
                            ApprovalMode.DEFAULT -> colors.secondaryForeground
                        }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = approvalTint.copy(alpha = 0.14f),
                        onClick = onCycleApproval,
                    ) {
                        Text(
                            text =
                                when (approvalMode) {
                                    ApprovalMode.DEFAULT -> "Ask"
                                    ApprovalMode.AUTO_EDIT -> "Auto-Edit"
                                    ApprovalMode.PLAN -> "Plan"
                                    ApprovalMode.YOLO -> "Auto"
                                },
                            style = MaterialTheme.typography.labelSmall,
                            color = approvalTint,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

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
                            onShowSlashMenuChange(v.startsWith("/") && !v.contains(' '))
                            val lastAt = v.lastIndexOf('@')
                            onShowMentionMenuChange(lastAt >= 0 && !v.substring(lastAt).contains(' '))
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    ) {
                        IconButton(onClick = { picker.launch("*/*") }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.Outlined.Add,
                                "Attach",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                onShowMentionMenuChange(!showMentionMenu)
                                onShowSlashMenuChange(false)
                            },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                Icons.Outlined.AlternateEmail,
                                "Mention context",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(17.dp),
                            )
                        }

                        Surface(shape = RoundedCornerShape(999.dp), color = colors.secondary, onClick = onCycleMode) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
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
                                Text(
                                    mode.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.foreground,
                                )
                            }
                        }

                        val thinkingEnabled = thinkingMode != AgentThinkingMode.OFF
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (thinkingEnabled) colors.accentMuted else colors.card,
                            border =
                                if (thinkingEnabled) BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)) else null,
                            onClick = onCycleThinking,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Psychology,
                                    contentDescription = "Thinking mode",
                                    tint = if (thinkingEnabled) colors.accent else colors.mutedForeground,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = if (thinkingEnabled) thinkingMode.label else "Off",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (thinkingEnabled) colors.accent else colors.secondaryForeground,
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
                                        onShowMentionMenuChange(false)
                                        onShowSlashMenuChange(false)
                                        focusManager.clearFocus()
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
                                modifier = Modifier.size(48.dp).semantics { contentDescription = "Stop mission" },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Outlined.Stop,
                                        null,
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
                                onShowMentionMenuChange(false)
                                onShowSlashMenuChange(false)
                                focusManager.clearFocus()
                                onSend(t, mp)
                            },
                            modifier = Modifier.size(48.dp).semantics { contentDescription = "Run prompt" },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.Send,
                                    null,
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
private fun PickerRow(icon: ImageVector, tint: Color, label: String, detail: String, onClick: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 8.dp),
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
