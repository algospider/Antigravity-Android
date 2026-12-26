package dev.antigravity.mobile.ui.workbench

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CallSplit
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antigravity.mobile.StudioCoordinator
import dev.antigravity.mobile.StudioDestination
import dev.antigravity.mobile.ui.theme.LocalAntigravityColors
import dev.antigravity.mobile.workspace.PathSafety
import java.io.File

private enum class WorkbenchSubMode(val label: String) {
    EDITOR("Editor"),
    FILES("Files"),
    GIT("Git & Diff"),
}

@Composable
fun CodeAndGitWorkbench(coordinator: StudioCoordinator, isDesktopLayout: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalAntigravityColors.current
    val activeWorkspace by coordinator.workspaceStore.activeWorkspace.collectAsState()
    val workspaceFiles by coordinator.workspaceFiles.collectAsState()
    val gitSummary by coordinator.gitSummary.collectAsState()
    val editorBuffer by coordinator.editorBuffer.collectAsState()

    var subMode by remember { mutableStateOf(WorkbenchSubMode.FILES) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showCommitDialog by remember { mutableStateOf(false) }
    var showBranchDialog by remember { mutableStateOf(false) }
    var showRunModuleDialog by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WorkbenchSubMode.entries.forEach { mode ->
                    val selected = subMode == mode
                    val suffix =
                        when (mode) {
                            WorkbenchSubMode.EDITOR -> if (editorBuffer?.isDirty == true) " *" else ""
                            WorkbenchSubMode.FILES -> " (${workspaceFiles.size})"
                            WorkbenchSubMode.GIT -> gitSummary?.changes?.size?.takeIf { it > 0 }?.let { " ($it)" } ?: ""
                        }
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = if (selected) colors.card else colors.sidebarElevated,
                        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                        onClick = { subMode = mode },
                    ) {
                        Text(
                            text = "${mode.label}$suffix",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) colors.foreground else colors.secondaryForeground,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = colors.success.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                    onClick = { showRunModuleDialog = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(Icons.Outlined.RocketLaunch, null, tint = colors.success, modifier = Modifier.size(13.dp))
                        Text("Run", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
                IconButton(onClick = { coordinator.refreshWorkspaceData() }, modifier = Modifier.size(30.dp)) {
                    Icon(
                        Icons.Outlined.Refresh,
                        "Refresh",
                        tint = colors.secondaryForeground,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.border)

        when (subMode) {
            WorkbenchSubMode.EDITOR -> {
                val buf = editorBuffer
                if (buf == null) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            "Select a file from Files to view or edit",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                        )
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .background(colors.sidebarElevated)
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = buf.relativePath + if (buf.isDirty) " (modified)" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (buf.isDirty) colors.warning else colors.foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (buf.isDirty) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colors.secondary,
                                        onClick = { coordinator.discardEditorChanges() },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                Icons.Outlined.Undo,
                                                null,
                                                tint = colors.secondaryForeground,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(
                                                "Revert",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.secondaryForeground,
                                            )
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colors.success.copy(alpha = 0.2f),
                                        border = BorderStroke(1.dp, colors.success.copy(alpha = 0.55f)),
                                        onClick = { coordinator.saveEditorBuffer() },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                Icons.Outlined.Save,
                                                null,
                                                tint = colors.success,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(
                                                "Save",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.success,
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.success.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                                    onClick = { coordinator.runActiveEditorFile(isDesktopLayout) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            Icons.Outlined.PlayArrow,
                                            "Run file",
                                            tint = colors.success,
                                            modifier = Modifier.size(13.dp),
                                        )
                                        Text("Run", style = MaterialTheme.typography.labelSmall, color = colors.success)
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.accentMuted,
                                    onClick = {
                                        coordinator.attachFile(File(buf.absolutePath))
                                        if (!isDesktopLayout) coordinator.selectDestination(StudioDestination.MISSION)
                                    },
                                ) {
                                    Text(
                                        "Ask @file",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.accent,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                        HorizontalDivider(thickness = 1.dp, color = colors.border)
                        val vScroll = rememberScrollState()
                        val hScroll = rememberScrollState()
                        val lineCount = remember(buf.draftText) { buf.draftText.lines().size.coerceAtLeast(1) }
                        Row(modifier = Modifier.fillMaxSize().verticalScroll(vScroll).padding(vertical = 8.dp)) {
                            Column(
                                modifier = Modifier.background(colors.sidebar).padding(horizontal = 8.dp),
                                horizontalAlignment = Alignment.End,
                            ) {
                                for (n in 1..lineCount) {
                                    Text(
                                        text = n.toString(),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 18.sp,
                                        color = colors.placeholder,
                                    )
                                }
                            }
                            Box(modifier = Modifier.weight(1f).horizontalScroll(hScroll).padding(horizontal = 10.dp)) {
                                BasicTextField(
                                    value = buf.draftText,
                                    onValueChange = { coordinator.updateEditorText(it) },
                                    textStyle =
                                        MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 18.sp,
                                            color = colors.foreground,
                                        ),
                                    cursorBrush = SolidColor(colors.accent),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            WorkbenchSubMode.FILES -> {
                val root = File(activeWorkspace.path)
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item(key = "files_header") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "${workspaceFiles.size} workspace files",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = colors.mutedForeground,
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.border),
                                onClick = { showNewFileDialog = true },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.Add,
                                        null,
                                        tint = colors.foreground,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        "New File",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.foreground,
                                    )
                                }
                            }
                        }
                    }
                    items(workspaceFiles, key = { it.absolutePath }) { file ->
                        val rel = PathSafety.relativePath(root, file)
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.card,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = {
                                coordinator.openFileInEditor(file, switchView = false)
                                subMode = WorkbenchSubMode.EDITOR
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Description,
                                    null,
                                    tint = colors.link,
                                    modifier = Modifier.size(16.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        rel,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.foreground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${file.length()} bytes",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        color = colors.mutedForeground,
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.accentMuted,
                                    onClick = {
                                        coordinator.attachFile(file)
                                        if (!isDesktopLayout) coordinator.selectDestination(StudioDestination.MISSION)
                                    },
                                ) {
                                    Text(
                                        "@file",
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

            WorkbenchSubMode.GIT -> {
                val git = gitSummary
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "git_card") {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = colors.card,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.Difference,
                                            null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text =
                                                if (git?.isGitRepo == true)
                                                    "${git.branch} (${git.changes.size} changes)"
                                                else "Git not initialized",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = colors.foreground,
                                        )
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (git?.isGitRepo != true) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = colors.accent,
                                                onClick = { coordinator.initGit() },
                                            ) {
                                                Text(
                                                    "Init Git",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onAccent,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                )
                                            }
                                        } else {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = colors.accentMuted,
                                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                                                onClick = { coordinator.attachGitDiff() },
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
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
                                                shape = RoundedCornerShape(6.dp),
                                                color = colors.secondary,
                                                border = BorderStroke(1.dp, colors.border),
                                                onClick = { showBranchDialog = true },
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Icon(
                                                        Icons.Outlined.CallSplit,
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
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = colors.accent,
                                                    onClick = { showCommitDialog = true },
                                                ) {
                                                    Text(
                                                        "Commit All",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onAccent,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                if (git?.isGitRepo == true && git.changes.isNotEmpty()) {
                                    git.changes.forEach { ch ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            val tagColor =
                                                when {
                                                    ch.type.contains("added") || ch.type.contains("untracked") ->
                                                        colors.success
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
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (git?.diffText?.isNotBlank() == true) {
                        item(key = "git_diff_block") {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    git.diffText.lines().take(240).forEach { line ->
                                        val bg =
                                            when {
                                                line.startsWith("+") && !line.startsWith("+++") -> colors.diffAddedBg
                                                line.startsWith("-") && !line.startsWith("---") -> colors.diffRemovedBg
                                                else -> Color.Transparent
                                            }
                                        val fg =
                                            when {
                                                line.startsWith("+++") ||
                                                    line.startsWith("---") ||
                                                    line.startsWith("@@") -> colors.link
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
                                                Modifier.fillMaxWidth()
                                                    .background(bg)
                                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (git?.recentCommits?.isNotEmpty() == true) {
                        item(key = "git_log_hdr") {
                            Text(
                                "RECENT COMMITS",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.mutedForeground,
                            )
                        }
                        items(git.recentCommits) { c ->
                            Text(
                                c,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colors.secondaryForeground,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showNewFileDialog) {
        var newPath by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFileDialog = false },
            containerColor = colors.card,
            title = { Text("Create Workspace File", color = colors.foreground) },
            text = {
                OutlinedTextField(
                    value = newPath,
                    onValueChange = { newPath = it },
                    placeholder = { Text("src/app.js or style.css") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        if (newPath.isNotBlank()) {
                            coordinator.createNewFile(newPath)
                            subMode = WorkbenchSubMode.EDITOR
                        }
                        showNewFileDialog = false
                    },
                ) {
                    Text("Create", color = colors.onAccent)
                }
            },
            dismissButton = { TextButton(onClick = { showNewFileDialog = false }) { Text("Cancel") } },
        )
    }

    if (showCommitDialog) {
        var commitMsg by remember { mutableStateOf("Update workspace via Antigravity") }
        AlertDialog(
            onDismissRequest = { showCommitDialog = false },
            containerColor = colors.card,
            title = { Text("Commit Changes", color = colors.foreground) },
            text = {
                OutlinedTextField(
                    value = commitMsg,
                    onValueChange = { commitMsg = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        coordinator.commitAll(commitMsg)
                        showCommitDialog = false
                    },
                ) {
                    Text("Commit", color = colors.onAccent)
                }
            },
            dismissButton = { TextButton(onClick = { showCommitDialog = false }) { Text("Cancel") } },
        )
    }

    if (showBranchDialog) {
        var branchName by remember { mutableStateOf("") }
        val existingBranches = gitSummary?.branches.orEmpty()
        AlertDialog(
            onDismissRequest = { showBranchDialog = false },
            containerColor = colors.card,
            title = { Text("Switch or Create Branch", color = colors.foreground) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    existingBranches.forEach { br ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.sidebarElevated,
                            modifier =
                                Modifier.fillMaxWidth().clickable {
                                    coordinator.checkoutBranch(br, createIfMissing = false)
                                    showBranchDialog = false
                                },
                        ) {
                            Text(
                                br,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.foreground,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = branchName,
                        onValueChange = { branchName = it },
                        placeholder = { Text("new-feature-branch") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        if (branchName.isNotBlank())
                            coordinator.checkoutBranch(branchName.trim(), createIfMissing = true)
                        showBranchDialog = false
                    },
                ) {
                    Text("Checkout / Create", color = colors.onAccent)
                }
            },
            dismissButton = { TextButton(onClick = { showBranchDialog = false }) { Text("Close") } },
        )
    }

    if (showRunModuleDialog) {
        val targets =
            remember(activeWorkspace.path, editorBuffer?.absolutePath) { coordinator.discoverRunnableModules() }
        AlertDialog(
            onDismissRequest = { showRunModuleDialog = false },
            containerColor = colors.card,
            title = { Text("Build & Run Module", color = colors.foreground) },
            text = {
                if (targets.isEmpty()) {
                    Text(
                        "No runnable Gradle, Node, Python, Rust, Go, or script target found in this workspace.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                } else {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    ) {
                        targets.forEach { tgt ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.sidebarElevated,
                                border = BorderStroke(1.dp, colors.border),
                                onClick = {
                                    coordinator.runModuleTarget(tgt, isDesktopLayout)
                                    showRunModuleDialog = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.PlayArrow,
                                        null,
                                        tint = colors.success,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "${tgt.ecosystem.label} · ${tgt.title}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.foreground,
                                        )
                                        Text(
                                            tgt.subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = colors.secondaryForeground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showRunModuleDialog = false }) { Text("Close") } },
        )
    }
}
