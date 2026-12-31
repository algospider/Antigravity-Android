package dev.algospider.agent.ui.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.kernel.MissionWorktreeRecord
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.syntax.highlightCodeToAnnotatedString
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.GitSummary
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkbenchGitPane(
    gitSummary: GitSummary?,
    coordinator: StudioCoordinator,
    onRequestBranchDialog: () -> Unit,
    onRequestCommitDialog: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val activeMission by coordinator.activeMission.collectAsState()
    val worktrees = activeMission?.activeWorktrees.orEmpty()
    val scope = rememberCoroutineScope()

    var inspectingWorktree by remember { mutableStateOf<MissionWorktreeRecord?>(null) }
    var inspectingDiff by remember { mutableStateOf<GitSummary?>(null) }
    var selectedDiffFile by remember { mutableStateOf<String?>(null) }

    val diffLang = remember { SyntaxLanguageRegistry.findById("diff") ?: SyntaxLanguageRegistry.PlainText }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (worktrees.isNotEmpty()) {
            item(key = "agent_worktrees_card") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.CallSplit,
                                null,
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                "Isolated Agent Worktrees (${worktrees.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.foreground,
                            )
                        }
                        worktrees.forEach { wt ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = colors.sidebarElevated,
                                border = BorderStroke(0.5.dp, colors.border.copy(alpha = 0.55f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                "${wt.agentRole} · ${wt.branchName}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.foreground,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                "${wt.changedFiles.size} file(s) · ${if (wt.isShadowCopy) "Shadow copy" else "Git worktree"}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.secondaryForeground,
                                            )
                                        }
                                        if (wt.merged) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = colors.success.copy(alpha = 0.16f),
                                            ) {
                                                Text(
                                                    "Merged",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.success,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                )
                                            }
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.card,
                                            border = BorderStroke(0.5.dp, colors.border.copy(alpha = 0.6f)),
                                            onClick = {
                                                inspectingWorktree = wt
                                                inspectingDiff = null
                                                scope.launch { inspectingDiff = coordinator.inspectWorktreeDiff(wt.id) }
                                            },
                                        ) {
                                            Text(
                                                "Inspect Diff",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.foreground,
                                                modifier =
                                                    Modifier.defaultMinSize(minHeight = 36.dp)
                                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                            )
                                        }
                                        if (!wt.merged) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = colors.accent,
                                                onClick = { coordinator.mergeWorktree(wt.id) },
                                            ) {
                                                Text(
                                                    "Merge into Main",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onAccent,
                                                    modifier =
                                                        Modifier.defaultMinSize(minHeight = 36.dp)
                                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.card,
                                            border = BorderStroke(0.75.dp, colors.error.copy(alpha = 0.45f)),
                                            onClick = { coordinator.discardWorktree(wt.id) },
                                        ) {
                                            Text(
                                                if (wt.merged) "Clear" else "Discard",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.error,
                                                modifier =
                                                    Modifier.defaultMinSize(minHeight = 36.dp)
                                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (inspectingWorktree != null) {
                item(key = "worktree_diff_preview_dialog") {
                    val targetWt = inspectingWorktree!!
                    AlertDialog(
                        onDismissRequest = { inspectingWorktree = null },
                        containerColor = colors.card,
                        title = { Text("Worktree Diff · ${targetWt.branchName}", color = colors.foreground) },
                        text = {
                            val diffBody =
                                inspectingDiff?.diffText?.takeIf { it.isNotBlank() }
                                    ?: targetWt.changedFiles.joinToString("\n").ifBlank { "Loading diff…" }
                            val highlighted =
                                remember(diffBody, colors.isDark) {
                                    highlightCodeToAnnotatedString(diffBody.take(4000), diffLang, colors.isDark)
                                }
                            Text(
                                text = highlighted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            if (!targetWt.merged) {
                                Button(
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                                    onClick = {
                                        coordinator.mergeWorktree(targetWt.id)
                                        inspectingWorktree = null
                                    },
                                ) {
                                    Text("Merge", color = colors.onAccent)
                                }
                            }
                        },
                        dismissButton = { TextButton(onClick = { inspectingWorktree = null }) { Text("Close") } },
                    )
                }
            }
        }

        item(key = "git_card") {
            val git = gitSummary
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.card,
                border = BorderStroke(0.5.dp, colors.border.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Outlined.Difference, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                            Text(
                                text =
                                    if (git?.isGitRepo == true) "${git.branch} (${git.changes.size} changes)"
                                    else "Git not initialized",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.foreground,
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (git?.isGitRepo != true) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.accent,
                                    onClick = { coordinator.initGit() },
                                ) {
                                    Text(
                                        "Init Git",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onAccent,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.accentMuted,
                                    border = BorderStroke(0.75.dp, colors.accent.copy(alpha = 0.45f)),
                                    onClick = { coordinator.attachGitDiff() },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.Send,
                                            null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text(
                                            "@diff",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                        )
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.secondary,
                                    border = BorderStroke(0.5.dp, colors.border.copy(alpha = 0.6f)),
                                    onClick = onRequestBranchDialog,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.CallSplit,
                                            null,
                                            tint = colors.link,
                                            modifier = Modifier.size(13.dp),
                                        )
                                        Text(
                                            "Branch",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.foreground,
                                        )
                                    }
                                }
                                if (git.changes.isNotEmpty()) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = colors.accent,
                                        onClick = onRequestCommitDialog,
                                    ) {
                                        Text(
                                            "Commit All",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onAccent,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (git?.isGitRepo == true && git.changes.isNotEmpty()) {
                        git.changes.forEach { ch ->
                            val isFocusedFile = selectedDiffFile == ch.file
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .defaultMinSize(minHeight = 40.dp)
                                        .background(
                                            if (isFocusedFile) colors.accentMuted else Color.Transparent,
                                            RoundedCornerShape(6.dp),
                                        )
                                        .clickable { selectedDiffFile = if (isFocusedFile) null else ch.file }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val tagColor =
                                    when {
                                        ch.type.contains("added") || ch.type.contains("untracked") -> colors.success
                                        ch.type.contains("deleted") -> colors.error
                                        else -> colors.warning
                                    }
                                Text(
                                    ch.type.take(3).uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tagColor,
                                )
                                Text(
                                    ch.file,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.foreground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Surface(
                                    shape = RoundedCornerShape(5.dp),
                                    color = colors.sidebarElevated,
                                    border = BorderStroke(1.dp, colors.border),
                                    onClick = {
                                        val snippet =
                                            git.diffText
                                                .split("\ndiff --git ")
                                                .firstOrNull { it.contains(ch.file) }
                                                .orEmpty()
                                        coordinator.commentDiffToPrompt(ch.file, snippet)
                                    },
                                ) {
                                    Text(
                                        "Ask Agent",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.accent,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val git = gitSummary
        if (git?.diffText?.isNotBlank() == true) {
            item(key = "git_diff_block") {
                val focusedSection =
                    remember(git.diffText, selectedDiffFile) {
                        selectedDiffFile?.let { f ->
                            git.diffText.split(Regex("(?=^diff --git )", RegexOption.MULTILINE)).firstOrNull {
                                it.contains(f)
                            }
                        } ?: git.diffText
                    }
                val focusedLang =
                    remember(selectedDiffFile) { selectedDiffFile?.let { SyntaxLanguageRegistry.detectLanguage(it) } }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp).horizontalScroll(rememberScrollState())) {
                        if (selectedDiffFile != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Showing diff for $selectedDiffFile" +
                                        (focusedLang?.let { " (${it.displayName})" } ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                )
                                Text(
                                    "Show All",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.link,
                                    modifier = Modifier.clickable { selectedDiffFile = null },
                                )
                            }
                        }
                        focusedSection.lines().take(240).forEach { line ->
                            val isHeader =
                                line.startsWith("+++") ||
                                    line.startsWith("---") ||
                                    line.startsWith("@@") ||
                                    line.startsWith("diff ")
                            val isAdd = line.startsWith("+") && !line.startsWith("+++")
                            val isDel = line.startsWith("-") && !line.startsWith("---")
                            val bg =
                                when {
                                    isAdd -> colors.diffAddedBg
                                    isDel -> colors.diffRemovedBg
                                    else -> Color.Transparent
                                }
                            val highlightedLine =
                                remember(line, focusedLang?.id, colors.isDark) {
                                    when {
                                        isHeader -> highlightCodeToAnnotatedString(line, diffLang, colors.isDark)
                                        focusedLang != null && (isAdd || isDel || line.startsWith(" ")) ->
                                            highlightCodeToAnnotatedString(line, focusedLang, colors.isDark)
                                        else -> highlightCodeToAnnotatedString(line, diffLang, colors.isDark)
                                    }
                                }
                            Text(
                                text = highlightedLine,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colors.secondaryForeground,
                                modifier =
                                    Modifier.fillMaxWidth().background(bg).padding(horizontal = 4.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }

        if (git?.recentCommits?.isNotEmpty() == true) {
            item(key = "git_log_hdr") {
                Text("RECENT COMMITS", style = MaterialTheme.typography.labelSmall, color = colors.mutedForeground)
            }
            items(git.recentCommits) { c ->
                Text(c, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.secondaryForeground)
            }
        }
    }
}
