package dev.algospider.agent.ui.mission

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.kernel.ArtifactKind
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.TaskState
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.ToolStepStatus
import dev.algospider.agent.kernel.policy.ShellCommandAnalyzer
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.ui.theme.rememberCopyToClipboard
import dev.algospider.agent.workspace.PathSafety
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TimelineBlockItem(
    entry: TimelineEntry,
    workspaceRootPath: String,
    onRunInTerminal: (String) -> Unit,
    onOpenFileInEditor: (File) -> Unit,
    onOpenArtifact: (ArtifactRecord) -> Unit,
    onExecuteArtifact: (ArtifactRecord) -> Unit,
    onOpenRewindFork: (TimelineEntry.PromptEntry) -> Unit = {},
    onOpenGitWorkbench: () -> Unit = {},
    compactNested: Boolean = false,
) {
    val colors = LocalAntigravityColors.current
    val copyToClipboard = rememberCopyToClipboard()
    when (entry) {
        is TimelineEntry.PromptEntry -> {
            Box(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 6.dp),
                    color = colors.promptSurface,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.35f)),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.90f),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "You · #${entry.turnIndex + 1} · ${entry.mode.label}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = colors.link,
                            )
                            IconButton(onClick = { onOpenRewindFork(entry) }, modifier = Modifier.size(48.dp)) {
                                Icon(
                                    Icons.Outlined.Restore,
                                    contentDescription = "Rewind or fork turn",
                                    tint = colors.secondaryForeground,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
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
        }

        is TimelineEntry.ReasoningEntry -> {
            // Collapsed by default both while streaming and after completion unless explicitly toggled.
            var expanded by remember(entry.id) { mutableStateOf(false) }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (compactNested) colors.canvas else colors.sidebar,
                border = BorderStroke(1.dp, colors.border.copy(alpha = if (compactNested) 0.55f else 1f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable {
                                expanded = !expanded
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (entry.isStreaming) {
                            CircularProgressIndicator(
                                strokeWidth = 1.6.dp,
                                color = colors.accent,
                                modifier = Modifier.size(13.dp),
                            )
                        } else {
                            Icon(
                                Icons.Outlined.Psychology,
                                null,
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Text(
                            text =
                                if (entry.isStreaming) "Thinking…" else "Thought ${formatDurationMs(entry.elapsedMs)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.secondaryForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = "Toggle reasoning",
                            tint = colors.secondaryForeground,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AnimatedVisibility(visible = expanded && entry.text.isNotBlank()) {
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                        )
                    }
                }
            }
        }

        is TimelineEntry.NarrativeEntry -> {
            Surface(shape = RoundedCornerShape(16.dp), color = colors.card, modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier =
                            Modifier.fillMaxWidth().padding(start = 15.dp, top = 14.dp, bottom = 14.dp, end = 48.dp)
                    ) {
                        MarkdownBlockRenderer(markdown = entry.markdown, onRunInTerminal = onRunInTerminal)
                    }
                    if (!entry.isStreaming && entry.markdown.isNotBlank()) {
                        IconButton(
                            onClick = { copyToClipboard(entry.markdown) },
                            modifier = Modifier.align(Alignment.TopEnd).size(48.dp),
                        ) {
                            Icon(
                                Icons.Outlined.ContentCopy,
                                contentDescription = "Copy response",
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }
        }

        is TimelineEntry.ToolStepEntry -> {
            val cleanedOutput = remember(entry.outputText) { cleanToolOutputDisplay(entry.outputText) }
            val shortSummary =
                remember(entry.summary, workspaceRootPath) { shortenWorkspaceSummary(entry.summary, workspaceRootPath) }
            var userToggled by remember(entry.id) { mutableStateOf(false) }
            var manualExpanded by remember(entry.id) { mutableStateOf(false) }
            var showFullOutput by remember(entry.id) { mutableStateOf(false) }
            val linkedFile by
                produceState<File?>(initialValue = null, entry.toolName, entry.inputJson, workspaceRootPath) {
                    value =
                        withContext(Dispatchers.IO) {
                            resolveToolLinkedFile(entry.toolName, entry.inputJson, workspaceRootPath)
                        }
                }
            val hasExpandableBody = entry.diffPreview != null || cleanedOutput.isNotBlank()
            // Keep tool outputs collapsed by default on COMPLETED and RUNNING; auto-expand only failures.
            val expanded =
                if (userToggled) manualExpanded
                else (entry.status == ToolStepStatus.ERROR || entry.status == ToolStepStatus.DENIED)
            val borderCol =
                when (entry.status) {
                    ToolStepStatus.AWAITING_APPROVAL -> colors.warning.copy(alpha = 0.6f)
                    ToolStepStatus.RUNNING -> colors.accent.copy(alpha = 0.6f)
                    ToolStepStatus.ERROR,
                    ToolStepStatus.DENIED -> colors.error.copy(alpha = 0.55f)
                    ToolStepStatus.COMPLETED -> colors.border.copy(alpha = if (compactNested) 0.55f else 1f)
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
                color = if (compactNested) colors.canvas else colors.sidebar,
                border = BorderStroke(1.dp, borderCol),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable(
                                enabled = hasExpandableBody
                            ) {
                                userToggled = true
                                manualExpanded = !expanded
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (entry.status == ToolStepStatus.RUNNING) {
                            Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    strokeWidth = 1.8.dp,
                                    color = colors.accent,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        } else {
                            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(badgeCol))
                        }
                        Text(text = entry.category, style = MaterialTheme.typography.labelSmall, color = badgeCol)
                        Text(
                            text = shortSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (entry.addedLines > 0 || entry.removedLines > 0) {
                            Text(
                                text = "+${entry.addedLines} -${entry.removedLines}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = colors.link,
                            )
                        } else if (entry.durationMs > 0) {
                            Text(
                                text = formatDurationMs(entry.durationMs),
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = colors.secondaryForeground,
                            )
                        }
                        if (hasExpandableBody) {
                            Icon(
                                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = if (expanded) "Collapse output" else "Expand output",
                                tint = colors.secondaryForeground,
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
                            if (cleanedOutput.isNotBlank()) {
                                val allLines = cleanedOutput.lines()
                                val lineCountLabel = if (allLines.size == 1) "1 line" else "${allLines.size} lines"
                                val displayLines =
                                    if (showFullOutput || allLines.size <= 14) allLines.take(120) else allLines.take(14)
                                val displayBody = displayLines.joinToString("\n").take(4500)
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.canvas,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(modifier = Modifier.fillMaxWidth()) {
                                        Column(
                                            modifier =
                                                Modifier.fillMaxWidth()
                                                    .padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 48.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    text = lineCountLabel,
                                                    style =
                                                        MaterialTheme.typography.labelSmall.copy(
                                                            fontFeatureSettings = "tnum"
                                                        ),
                                                    color = colors.mutedForeground,
                                                )
                                                if (linkedFile != null) {
                                                    val openTarget = linkedFile!!
                                                    Text(
                                                        text = "Open in Editor",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.accent,
                                                        modifier = Modifier.clickable { onOpenFileInEditor(openTarget) },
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
                                                modifier =
                                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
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
                                                            .padding(top = 2.dp),
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { copyToClipboard(entry.outputText) },
                                            modifier = Modifier.align(Alignment.TopEnd).size(48.dp),
                                        ) {
                                            Icon(
                                                Icons.Outlined.ContentCopy,
                                                "Copy tool output",
                                                tint = colors.mutedForeground,
                                                modifier = Modifier.size(14.dp),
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
                            if (entry.kind == ArtifactKind.IMPLEMENTATION_PLAN) {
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

        is TimelineEntry.TurnDiffEntry -> {
            var expanded by remember(entry.id) { mutableStateOf(false) }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.sidebarElevated,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable {
                                expanded = !expanded
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Difference,
                            contentDescription = "Net turn changes",
                            tint = colors.accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val fileLabel =
                                if (entry.files.size == 1) "1 file changed" else "${entry.files.size} files changed"
                            Text(
                                "Files Changed · $fileLabel",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            Text(
                                "Tap to inspect diffs or open in Git",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryForeground,
                            )
                        }
                        Text(
                            "+${entry.totalAdded} -${entry.totalRemoved}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.link,
                        )
                        Icon(
                            imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            contentDescription = if (expanded) "Collapse turn diff" else "Expand turn diff",
                            tint = colors.mutedForeground,
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    AnimatedVisibility(visible = expanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            entry.files.take(20).forEach { fileEntry ->
                                val statusUpper = fileEntry.status.uppercase(Locale.US)
                                val isAdded = statusUpper.startsWith("ADD")
                                val isDeleted = statusUpper.startsWith("DEL")
                                val isRenamed = statusUpper.startsWith("REN")
                                val (statusBg, statusFg) =
                                    when {
                                        isAdded -> colors.success.copy(alpha = 0.14f) to colors.success
                                        isDeleted -> colors.error.copy(alpha = 0.14f) to colors.error
                                        isRenamed -> colors.link.copy(alpha = 0.14f) to colors.link
                                        else -> colors.accentMuted to colors.accent
                                    }
                                val displayPath =
                                    if (!fileEntry.renamedFrom.isNullOrBlank()) {
                                        "${fileEntry.renamedFrom} → ${fileEntry.relativePath}"
                                    } else {
                                        fileEntry.relativePath
                                    }
                                val openTarget =
                                    remember(workspaceRootPath, fileEntry.relativePath, isDeleted) {
                                        if (isDeleted || workspaceRootPath.isBlank()) {
                                            null
                                        } else {
                                            PathSafety.resolveSafePath(File(workspaceRootPath), fileEntry.relativePath)
                                                ?.takeIf { it.exists() && it.isFile }
                                        }
                                    }
                                Surface(
                                    shape = RoundedCornerShape(7.dp),
                                    color = colors.sidebar,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier =
                                        Modifier.fillMaxWidth().let { base ->
                                            if (openTarget != null) {
                                                base.clickable { onOpenFileInEditor(openTarget) }
                                            } else {
                                                base
                                            }
                                        },
                                ) {
                                    Row(
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .defaultMinSize(minHeight = 48.dp)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Surface(shape = RoundedCornerShape(4.dp), color = statusBg) {
                                            Text(
                                                statusUpper.take(3),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = statusFg,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                        Text(
                                            displayPath,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = colors.foreground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            "+${fileEntry.addedLines} -${fileEntry.removedLines}",
                                            style =
                                                MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                            color = colors.secondaryForeground,
                                        )
                                        if (openTarget != null) {
                                            Icon(
                                                Icons.Outlined.Description,
                                                contentDescription = "Open ${fileEntry.relativePath}",
                                                tint = colors.link,
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            if (entry.unifiedDiff.isNotBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.canvas,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        entry.unifiedDiff.lines().take(50).forEach { line ->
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
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = colors.accentMuted,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                onClick = onOpenGitWorkbench,
                            ) {
                                Row(
                                    modifier =
                                        Modifier.defaultMinSize(minHeight = 48.dp)
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.Difference,
                                        null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        "Review in Git & Diff",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.accent,
                                    )
                                }
                            }
                        }
                    }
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

private fun Float.format1(): String = String.format(Locale.US, "%.1f", this)

private fun formatDurationMs(durationMs: Long): String {
    if (durationMs < 1000L) return "${durationMs}ms"
    val secs = durationMs / 1000f
    if (secs < 60f) return "${secs.format1()}s"
    val totalSec = durationMs / 1000L
    val mins = totalSec / 60L
    val remSec = totalSec % 60L
    return if (remSec == 0L) "${mins}m" else "${mins}m ${remSec}s"
}

private fun cleanToolOutputDisplay(raw: String): String {
    val stripped = raw.trim().removePrefix("Output:\n\n").removePrefix("Output:\n").trim()
    return if (stripped == "(empty)") "" else stripped
}

private fun shortenWorkspaceSummary(rawSummary: String, workspaceRootPath: String): String {
    var s = rawSummary.trim()
    val normRoot = workspaceRootPath.trim().trimEnd('/')
    if (normRoot.isNotBlank()) {
        s = s.replace("$normRoot/", "").replace(normRoot, "")
    }
    return s.replace("/data/data/dev.algospider.agent.debug/files/workspaces/", "")
        .replace("/data/user/0/dev.algospider.agent.debug/files/workspaces/", "")
}

internal sealed interface TimelineDisplayItem {
    val key: String

    data class Single(val entry: TimelineEntry) : TimelineDisplayItem {
        override val key: String = entry.id
    }

    data class ActivityGroup(val id: String, val entries: List<TimelineEntry>) : TimelineDisplayItem {
        override val key: String = id
    }
}

private fun isTraceGroupableEntry(entry: TimelineEntry): Boolean =
    entry is TimelineEntry.ReasoningEntry ||
        entry is TimelineEntry.ToolStepEntry ||
        entry is TimelineEntry.ContextCompressedEntry

internal fun groupTimelineEntries(timeline: List<TimelineEntry>): List<TimelineDisplayItem> {
    if (timeline.isEmpty()) return emptyList()
    val out = mutableListOf<TimelineDisplayItem>()
    val run = mutableListOf<TimelineEntry>()
    fun flushRun() {
        if (run.isEmpty()) return
        if (run.size == 1) {
            out.add(TimelineDisplayItem.Single(run.first()))
        } else {
            out.add(TimelineDisplayItem.ActivityGroup(id = "grp_${run.first().id}", entries = run.toList()))
        }
        run.clear()
    }
    for (entry in timeline) {
        if (isTraceGroupableEntry(entry)) {
            run.add(entry)
        } else {
            flushRun()
            out.add(TimelineDisplayItem.Single(entry))
        }
    }
    flushRun()
    return out
}

@Composable
internal fun ActivityRunGroupCard(
    group: TimelineDisplayItem.ActivityGroup,
    workspaceRootPath: String,
    onRunInTerminal: (String) -> Unit,
    onOpenFileInEditor: (File) -> Unit,
    onOpenArtifact: (ArtifactRecord) -> Unit,
    onExecuteArtifact: (ArtifactRecord) -> Unit,
    onOpenRewindFork: (TimelineEntry.PromptEntry) -> Unit,
    onOpenGitWorkbench: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val entries = group.entries
    val tools = entries.filterIsInstance<TimelineEntry.ToolStepEntry>()
    val thoughts = entries.filterIsInstance<TimelineEntry.ReasoningEntry>()
    val compactions = entries.filterIsInstance<TimelineEntry.ContextCompressedEntry>()
    val isLive =
        thoughts.any { it.isStreaming } ||
            tools.any { it.status == ToolStepStatus.RUNNING || it.status == ToolStepStatus.AWAITING_APPROVAL }
    val errorCount = tools.count { it.status == ToolStepStatus.ERROR || it.status == ToolStepStatus.DENIED }
    val computeDurationMs = thoughts.sumOf { it.elapsedMs } + tools.sumOf { it.durationMs }
    val wallSpanMs =
        if (entries.size >= 2) (entries.maxOf { it.timestamp } - entries.minOf { it.timestamp }).coerceAtLeast(0L)
        else 0L
    val totalDurationMs = maxOf(computeDurationMs, wallSpanMs)

    var userToggled by remember(group.id) { mutableStateOf(false) }
    var manualExpanded by remember(group.id) { mutableStateOf(false) }
    val expanded = if (userToggled) manualExpanded else false

    val activeTool =
        tools.lastOrNull { it.status == ToolStepStatus.RUNNING || it.status == ToolStepStatus.AWAITING_APPROVAL }
    val activeThought = thoughts.lastOrNull { it.isStreaming }

    val summaryParts = buildList {
        if (tools.isNotEmpty()) add(if (tools.size == 1) "1 tool" else "${tools.size} tools")
        if (thoughts.isNotEmpty()) add(if (thoughts.size == 1) "1 thought" else "${thoughts.size} thoughts")
        if (compactions.isNotEmpty()) add("compacted")
        if (totalDurationMs > 0L) add(formatDurationMs(totalDurationMs))
    }
    val headline =
        (if (isLive) "Working" else "Activity") +
            if (summaryParts.isNotEmpty()) " · ${summaryParts.joinToString(" · ")}" else ""

    val liveSubtitle =
        when {
            activeTool != null -> shortenWorkspaceSummary(activeTool.summary, workspaceRootPath)
            activeThought != null -> "Thinking… (tap to inspect)"
            tools.isNotEmpty() -> shortenWorkspaceSummary(tools.last().summary, workspaceRootPath)
            else -> ""
        }

    val borderColor =
        when {
            errorCount > 0 -> colors.error.copy(alpha = 0.45f)
            isLive -> colors.accent.copy(alpha = 0.55f)
            else -> colors.border
        }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.card,
        border = if (isLive || errorCount > 0) BorderStroke(1.dp, borderColor) else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
            Row(
                modifier =
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable {
                        userToggled = true
                        manualExpanded = !expanded
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isLive) {
                    CircularProgressIndicator(
                        strokeWidth = 1.8.dp,
                        color = colors.accent,
                        modifier = Modifier.size(14.dp),
                    )
                } else {
                    val dotColor = if (errorCount > 0) colors.error else colors.success
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (liveSubtitle.isNotBlank()) {
                        Text(
                            text = liveSubtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.secondaryForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (errorCount > 0) {
                    Surface(shape = RoundedCornerShape(5.dp), color = colors.error.copy(alpha = 0.14f)) {
                        Text(
                            text = if (errorCount == 1) "1 issue" else "$errorCount issues",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.error,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse activity group" else "Expand activity group",
                    tint = colors.secondaryForeground,
                    modifier = Modifier.size(18.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    entries.forEach { step ->
                        TimelineBlockItem(
                            entry = step,
                            workspaceRootPath = workspaceRootPath,
                            onRunInTerminal = onRunInTerminal,
                            onOpenFileInEditor = onOpenFileInEditor,
                            onOpenArtifact = onOpenArtifact,
                            onExecuteArtifact = onExecuteArtifact,
                            onOpenRewindFork = onOpenRewindFork,
                            onOpenGitWorkbench = onOpenGitWorkbench,
                            compactNested = true,
                        )
                    }
                }
            }
        }
    }
}

private fun resolveToolLinkedFile(toolName: String, inputJson: String, workspaceRootPath: String): File? {
    if (inputJson.isBlank() || workspaceRootPath.isBlank()) return null
    val parsed = ToolRegistry.parseArgsObject(inputJson)
    val relOrAbs =
        if (toolName == "run_shell_command") {
            val command = parsed.str("command")?.trim().orEmpty()
            if (command.isBlank()) return null
            ShellCommandAnalyzer.analyze(command).primaryReadPathOrNull() ?: return null
        } else {
            parsed.str("file_path") ?: parsed.str("path") ?: return null
        }
    val root = File(workspaceRootPath)
    val resolved = PathSafety.resolveSafePath(root, relOrAbs) ?: return null
    return resolved.takeIf { it.exists() && it.isFile }
}
