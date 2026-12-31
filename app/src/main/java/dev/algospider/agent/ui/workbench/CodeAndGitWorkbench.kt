package dev.algospider.agent.ui.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.ui.components.RunModuleTargetDialog
import dev.algospider.agent.ui.theme.LocalAntigravityColors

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
    val requestedSubMode by coordinator.requestedWorkbenchSubMode.collectAsState()

    var subMode by remember { mutableStateOf(WorkbenchSubMode.FILES) }
    LaunchedEffect(requestedSubMode) {
        when (requestedSubMode) {
            "GIT" -> subMode = WorkbenchSubMode.GIT
            "FILES" -> subMode = WorkbenchSubMode.FILES
            "EDITOR" -> subMode = WorkbenchSubMode.EDITOR
        }
        if (requestedSubMode != null) coordinator.consumeRequestedWorkbenchSubMode()
    }

    var showNewFileDialog by remember { mutableStateOf(false) }
    var showCommitDialog by remember { mutableStateOf(false) }
    var showBranchDialog by remember { mutableStateOf(false) }
    var showRunModuleDialog by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.canvas,
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WorkbenchSubMode.entries.forEach { mode ->
                        val selected = subMode == mode
                        val suffix =
                            when (mode) {
                                WorkbenchSubMode.EDITOR -> if (editorBuffer?.isDirty == true) " *" else ""
                                WorkbenchSubMode.FILES -> " (${workspaceFiles.size})"
                                WorkbenchSubMode.GIT ->
                                    gitSummary?.changes?.size?.takeIf { it > 0 }?.let { " ($it)" } ?: ""
                            }
                        Box(
                            modifier =
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                                    subMode = mode
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) colors.accent else androidx.compose.ui.graphics.Color.Transparent,
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${mode.label}$suffix",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) colors.onAccent else colors.secondaryForeground,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier =
                        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                            showRunModuleDialog = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(shape = RoundedCornerShape(999.dp), color = colors.success.copy(alpha = 0.16f)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                        ) {
                            Icon(
                                Icons.Outlined.RocketLaunch,
                                null,
                                tint = colors.success,
                                modifier = Modifier.size(14.dp),
                            )
                            Text("Run", style = MaterialTheme.typography.labelMedium, color = colors.success)
                        }
                    }
                }
                IconButton(onClick = { coordinator.refreshWorkspaceData() }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        Icons.Outlined.Refresh,
                        "Refresh",
                        tint = colors.secondaryForeground,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.border)

        when (subMode) {
            WorkbenchSubMode.EDITOR ->
                WorkbenchCodeEditorPane(
                    editorBuffer = editorBuffer,
                    coordinator = coordinator,
                    isDesktopLayout = isDesktopLayout,
                )

            WorkbenchSubMode.FILES ->
                WorkbenchFilesSearchPane(
                    workspacePath = activeWorkspace.path,
                    workspaceFiles = workspaceFiles,
                    coordinator = coordinator,
                    isDesktopLayout = isDesktopLayout,
                    onOpenEditor = { subMode = WorkbenchSubMode.EDITOR },
                    onRequestNewFile = { showNewFileDialog = true },
                )

            WorkbenchSubMode.GIT ->
                WorkbenchGitPane(
                    gitSummary = gitSummary,
                    coordinator = coordinator,
                    onRequestBranchDialog = { showBranchDialog = true },
                    onRequestCommitDialog = { showCommitDialog = true },
                )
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
                    placeholder = { Text("src/app.kt or Cargo.toml") },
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
        var commitMsg by remember { mutableStateOf("Update workspace via Botix") }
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
        RunModuleTargetDialog(
            title = "Build & Run Module",
            targets = targets,
            emptyMessage = "No runnable Gradle, Node, Python, Rust, Go, or script target found in this workspace.",
            showCommandLine = false,
            onSelectTarget = { tgt ->
                coordinator.runModuleTarget(tgt, isDesktopLayout)
                showRunModuleDialog = false
            },
            onDismiss = { showRunModuleDialog = false },
        )
    }
}
