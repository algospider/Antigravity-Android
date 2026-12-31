package dev.algospider.agent.ui.missioncontrol

import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.kernel.ApprovalDecision
import dev.algospider.agent.kernel.MissionRecord
import dev.algospider.agent.kernel.NeedsYouGate
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.LocalStoragePaths
import dev.algospider.agent.workspace.StorageTier
import dev.algospider.agent.workspace.WorkspaceInfo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class MissionFilter(val label: String) {
    ALL("All"),
    NEEDS_YOU("Needs You"),
    PINNED("Pinned"),
    RUNNING("Running"),
}

@Composable
fun MissionControlPane(
    workspaces: List<WorkspaceInfo>,
    activeWorkspace: WorkspaceInfo,
    missions: List<MissionRecord>,
    activeMissionId: String,
    needsYouGates: List<NeedsYouGate>,
    onSelectWorkspace: (WorkspaceInfo) -> Unit,
    onCreateWorkspace: (String, Boolean) -> Unit,
    onCloneRepo: (String) -> Unit,
    onOpenLocalFolder: (String) -> Unit,
    onCreateMission: () -> Unit,
    onSelectMission: (MissionRecord) -> Unit,
    onPinMission: (MissionRecord) -> Unit,
    onDeleteMission: (String) -> Unit,
    onResolveGate: (String, ApprovalDecision) -> Unit,
    onJumpToMission: (String) -> Unit,
    modifier: Modifier = Modifier,
    onImportSafTree: ((Uri) -> Unit)? = null,
    onCopyWorkspaceToNative: ((WorkspaceInfo) -> Unit)? = null,
) {
    val colors = LocalAntigravityColors.current
    val context = LocalContext.current
    val privateRoot = remember(context) { context.filesDir?.parentFile?.absolutePath }
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(MissionFilter.ALL) }
    var workspaceDialogMode by remember { mutableStateOf<Int?>(null) }

    val filteredMissions =
        remember(missions, search, filter) {
            missions
                .filter { m ->
                    when (filter) {
                        MissionFilter.ALL -> true
                        MissionFilter.NEEDS_YOU -> false
                        MissionFilter.PINNED -> m.isPinned
                        MissionFilter.RUNNING -> m.isRunning
                    }
                }
                .filter { m -> search.isBlank() || m.title.contains(search, ignoreCase = true) }
        }

    Column(
        modifier = modifier.fillMaxHeight().background(colors.sidebar).padding(horizontal = 12.dp, vertical = 14.dp)
    ) {
        // Header + New Mission CTA
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "MISSION CONTROL",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.mutedForeground,
                    letterSpacing = 1.2.sp,
                )
                Text(
                    text = "Botix",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.foreground,
                )
            }
            Surface(shape = RoundedCornerShape(999.dp), color = colors.accent, onClick = onCreateMission) {
                Row(
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Outlined.Add, null, tint = colors.onAccent, modifier = Modifier.size(16.dp))
                    Text(
                        "New",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onAccent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Workspaces Switcher + Local Storage + Clone / New
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("WORKSPACES", style = MaterialTheme.typography.labelSmall, color = colors.mutedForeground)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.accentMuted,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                    onClick = { workspaceDialogMode = 0 },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Outlined.PhoneAndroid, null, tint = colors.accent, modifier = Modifier.size(12.dp))
                        Text("Local Storage", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier =
                        Modifier.clip(RoundedCornerShape(4.dp))
                            .clickable { workspaceDialogMode = 1 }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Outlined.CloudDownload, null, tint = colors.link, modifier = Modifier.size(13.dp))
                    Text("Clone / New", style = MaterialTheme.typography.labelSmall, color = colors.link)
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            workspaces.forEach { ws ->
                val selected = ws.id == activeWorkspace.id
                val wsTier =
                    remember(ws.path, privateRoot) { LocalStoragePaths.classifyStorageTier(ws.path, privateRoot) }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) colors.card else colors.sidebarElevated,
                    border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                    onClick = { onSelectWorkspace(ws) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            Icons.Outlined.FolderOpen,
                            null,
                            tint = if (selected) colors.accent else colors.mutedForeground,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = ws.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) colors.foreground else colors.secondaryForeground,
                            maxLines = 1,
                        )
                        if (wsTier != StorageTier.APP_PRIVATE_POSIX) {
                            Text(
                                text = if (wsTier == StorageTier.RESTRICTED_ANDROID_DATA) "Restricted" else "FUSE",
                                fontSize = 9.sp,
                                color = colors.warning,
                            )
                        }
                    }
                }
            }
        }

        val activeTier =
            remember(activeWorkspace.path, privateRoot) {
                LocalStoragePaths.classifyStorageTier(activeWorkspace.path, privateRoot)
            }
        if (activeTier != StorageTier.APP_PRIVATE_POSIX && onCopyWorkspaceToNative != null) {
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = colors.warning.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.4f)),
                onClick = { onCopyWorkspaceToNative(activeWorkspace) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text =
                            if (activeTier == StorageTier.RESTRICTED_ANDROID_DATA) {
                                "Android/data blocked by Scoped Storage"
                            } else {
                                "Shared /sdcard (FUSE noexec · no symlinks)"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Copy to Fast POSIX",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.warning,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = {
                Text("Filter missions…", style = MaterialTheme.typography.bodySmall, color = colors.placeholder)
            },
            leadingIcon = {
                Icon(Icons.Outlined.Search, null, tint = colors.mutedForeground, modifier = Modifier.size(16.dp))
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.foreground),
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = colors.card,
                    unfocusedContainerColor = colors.card,
                    focusedBorderColor = colors.accent.copy(alpha = 0.6f),
                    unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val runningTotal = remember(missions) { missions.count { it.isRunning } }
            MissionFilter.entries.forEach { f ->
                val selected = filter == f
                val countLabel =
                    when {
                        f == MissionFilter.NEEDS_YOU && needsYouGates.isNotEmpty() -> " ${needsYouGates.size}"
                        f == MissionFilter.RUNNING && runningTotal > 0 -> " $runningTotal"
                        else -> ""
                    }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) colors.accentMuted else colors.sidebarElevated,
                    border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                    onClick = { filter = f },
                ) {
                    Text(
                        text = "${f.label}$countLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) colors.accent else colors.secondaryForeground,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(thickness = 1.dp, color = colors.border)
        Spacer(Modifier.height(10.dp))

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (needsYouGates.isNotEmpty() && (filter == MissionFilter.ALL || filter == MissionFilter.NEEDS_YOU)) {
                item(key = "needs_you_hdr") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(bottom = 2.dp),
                    ) {
                        Icon(
                            Icons.Outlined.NotificationsActive,
                            null,
                            tint = colors.warning,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            "NEEDS YOU (${needsYouGates.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.warning,
                        )
                    }
                }
                items(needsYouGates, key = { "ny_${it.gateId}" }) { gate ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.card,
                        border = BorderStroke(0.75.dp, colors.warning.copy(alpha = 0.45f)),
                        onClick = { onJumpToMission(gate.missionId) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (gate) {
                                is NeedsYouGate.ToolApproval -> {
                                    Text(
                                        gate.summary,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.foreground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        gate.toolName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.mutedForeground,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.success.copy(alpha = 0.16f),
                                            border = BorderStroke(0.75.dp, colors.success.copy(alpha = 0.45f)),
                                            onClick = { onResolveGate(gate.gateId, ApprovalDecision.ApproveOnce) },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Icon(
                                                    Icons.Outlined.Check,
                                                    null,
                                                    tint = colors.success,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Text(
                                                    "Approve",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.success,
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.error.copy(alpha = 0.12f),
                                            border = BorderStroke(0.75.dp, colors.error.copy(alpha = 0.4f)),
                                            onClick = { onResolveGate(gate.gateId, ApprovalDecision.Deny()) },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Icon(
                                                    Icons.Outlined.Close,
                                                    null,
                                                    tint = colors.error,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Text(
                                                    "Deny",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.error,
                                                )
                                            }
                                        }
                                    }
                                }
                                is NeedsYouGate.UserQuestion -> {
                                    Text(
                                        gate.question,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.foreground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = colors.accentMuted,
                                        border = BorderStroke(0.75.dp, colors.accent.copy(alpha = 0.65f)),
                                        onClick = { onJumpToMission(gate.missionId) },
                                    ) {
                                        Text(
                                            "Reply in Mission",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }

                                is NeedsYouGate.PlanApproval -> {
                                    Text(
                                        "Approve plan: ${gate.planFilePath.substringAfterLast('/')}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.foreground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.success.copy(alpha = 0.16f),
                                            border = BorderStroke(0.75.dp, colors.success.copy(alpha = 0.45f)),
                                            onClick = {
                                                onResolveGate(
                                                    gate.gateId,
                                                    ApprovalDecision.ApprovePlan(ApprovalMode.AUTO_EDIT),
                                                )
                                            },
                                        ) {
                                            Text(
                                                "Approve & Run",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.success,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            )
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.accentMuted,
                                            border = BorderStroke(0.75.dp, colors.accent.copy(alpha = 0.65f)),
                                            onClick = { onJumpToMission(gate.missionId) },
                                        ) {
                                            Text(
                                                "Review",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.accent,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (filter != MissionFilter.NEEDS_YOU) {
                item(key = "missions_hdr") {
                    Text(
                        text = "MISSIONS (${filteredMissions.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                    )
                }

                if (filteredMissions.isEmpty()) {
                    item(key = "missions_empty") {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "No matching missions",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.mutedForeground,
                            )
                        }
                    }
                } else {
                    items(filteredMissions, key = { it.id }) { m ->
                        val active = m.id == activeMissionId
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.sidebarElevated else colors.card.copy(alpha = 0.72f),
                            border = if (active) BorderStroke(1.dp, colors.accent.copy(alpha = 0.6f)) else null,
                            onClick = { onSelectMission(m) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier =
                                        Modifier.size(7.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    m.isRunning -> colors.success
                                                    active -> colors.accent
                                                    else -> colors.placeholder
                                                }
                                            )
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = m.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (active) colors.foreground else colors.secondaryForeground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val approvalTag =
                                        when (m.approvalMode) {
                                            ApprovalMode.DEFAULT -> "Default"
                                            ApprovalMode.AUTO_EDIT -> "Auto-Edit"
                                            ApprovalMode.PLAN -> "Plan"
                                            ApprovalMode.YOLO -> "Autonomous"
                                        }
                                    val subtitleParts =
                                        listOfNotNull(
                                            m.activeTopicTitle.takeIf { it.isNotBlank() },
                                            approvalTag,
                                            "${m.artifacts.size} artifacts",
                                        )
                                    Text(
                                        text = subtitleParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        color = colors.mutedForeground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(onClick = { onPinMission(m) }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Outlined.PushPin,
                                        "Pin mission",
                                        tint = if (m.isPinned) colors.accent else colors.placeholder,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                                IconButton(onClick = { onDeleteMission(m.id) }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Outlined.DeleteOutline,
                                        "Delete mission",
                                        tint = colors.mutedForeground,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    workspaceDialogMode?.let { initialMode ->
        WorkspaceActionDialog(
            initialMode = initialMode,
            onDismiss = { workspaceDialogMode = null },
            onCreateNew = { name, seed ->
                onCreateWorkspace(name, seed)
                workspaceDialogMode = null
            },
            onClone = { url ->
                onCloneRepo(url)
                workspaceDialogMode = null
            },
            onRegisterFolder = { path ->
                onOpenLocalFolder(path)
                workspaceDialogMode = null
            },
            onImportSafTree =
                onImportSafTree?.let { cb ->
                    { uri ->
                        cb(uri)
                        workspaceDialogMode = null
                    }
                },
        )
    }
}

@Composable
private fun WorkspaceActionDialog(
    initialMode: Int,
    onDismiss: () -> Unit,
    onCreateNew: (String, Boolean) -> Unit,
    onClone: (String) -> Unit,
    onRegisterFolder: (String) -> Unit,
    onImportSafTree: ((Uri) -> Unit)? = null,
) {
    val colors = LocalAntigravityColors.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var mode by
        remember(initialMode) { mutableIntStateOf(initialMode) } // 0 = Local Storage, 1 = Git Clone, 2 = Starter
    var hasFullStorage by remember { mutableStateOf(LocalStoragePaths.hasFullStorageAccess(context)) }
    var volumes by remember { mutableStateOf(LocalStoragePaths.listStorageVolumes(context)) }
    var preferSafCopyImport by remember { mutableStateOf(false) }

    val defaultRoot = Environment.getExternalStorageDirectory()
    var browsePath by remember { mutableStateOf(defaultRoot.absolutePath) }
    var cloneOrNameDraft by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasFullStorage = LocalStoragePaths.hasFullStorageAccess(context)
                volumes = LocalStoragePaths.listStorageVolumes(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val docTreeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                val resolved = LocalStoragePaths.resolveTreeUri(context, uri)
                val directPath =
                    resolved?.takeIf { candidate ->
                        !preferSafCopyImport &&
                            hasFullStorage &&
                            File(candidate).let { it.exists() && it.canRead() } &&
                            LocalStoragePaths.classifyStorageTier(candidate) != StorageTier.RESTRICTED_ANDROID_DATA
                    }
                preferSafCopyImport = false
                if (directPath != null) {
                    onRegisterFolder(directPath)
                } else if (onImportSafTree != null) {
                    onImportSafTree(uri)
                } else if (!resolved.isNullOrBlank() && File(resolved).exists()) {
                    onRegisterFolder(resolved)
                } else {
                    folderError = "Selected folder could not be opened directly; enable App-Private SAF import."
                }
            }
        }

    val browseDir = remember(browsePath) { File(browsePath) }
    val subdirs by
        produceState(initialValue = emptyList<File>(), browsePath, hasFullStorage) {
            value = withContext(Dispatchers.IO) { LocalStoragePaths.listSubdirectories(browseDir) }
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("Open / Add Workspace", color = colors.foreground) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("Local Storage", "Git Clone", "Starter App").forEachIndexed { idx, label ->
                        val selected = mode == idx
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = if (selected) colors.accentMuted else colors.sidebarElevated,
                            border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                            onClick = {
                                mode = idx
                                folderError = null
                            },
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) colors.accent else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                if (mode == 0) {
                    if (!hasFullStorage) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.warning.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.45f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text =
                                        "All-Files access lets Botix browse /sdcard directly, or import any folder into fast App-Private POSIX without broad permission.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.foreground,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = {
                                            if (!AndroidPermissionsManager.openAllFilesAccessSettings(context)) {
                                                folderError =
                                                    "System Settings could not be opened on this device; use Import POSIX."
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = colors.warning),
                                        shape = RoundedCornerShape(7.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            text = "Grant Access",
                                            color = colors.canvas,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            preferSafCopyImport = true
                                            docTreeLauncher.launch(null)
                                        },
                                        shape = RoundedCornerShape(7.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(text = "Import POSIX", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    preferSafCopyImport = true
                                    docTreeLauncher.launch(null)
                                },
                                shape = RoundedCornerShape(7.dp),
                            ) {
                                Text("Import -> Fast POSIX", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    preferSafCopyImport = false
                                    docTreeLauncher.launch(null)
                                },
                                shape = RoundedCornerShape(7.dp),
                            ) {
                                Text("System Picker", fontSize = 11.sp)
                            }
                            volumes.forEach { vol ->
                                val active = browsePath == vol.path
                                Surface(
                                    shape = RoundedCornerShape(7.dp),
                                    color = if (active) colors.accentMuted else colors.sidebarElevated,
                                    border = BorderStroke(1.dp, if (active) colors.accent else colors.border),
                                    onClick = { browsePath = vol.path },
                                ) {
                                    Text(
                                        text = vol.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) colors.accent else colors.foreground,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val parent = browseDir.parentFile
                        if (parent != null && parent.canRead()) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = colors.sidebarElevated,
                                border = BorderStroke(1.dp, colors.border),
                                onClick = { browsePath = parent.absolutePath },
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.ArrowBack,
                                    "Parent folder",
                                    tint = colors.foreground,
                                    modifier = Modifier.padding(6.dp).size(15.dp),
                                )
                            }
                        }
                        Text(
                            text = browsePath,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.secondaryForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.sidebar,
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 210.dp),
                    ) {
                        if (!browseDir.exists() || !browseDir.canRead()) {
                            Box(modifier = Modifier.padding(14.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text =
                                        if (hasFullStorage) "Folder unreadable: $browsePath"
                                        else "Grant Storage Access or use System Picker to view local folders.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.mutedForeground,
                                )
                            }
                        } else if (subdirs.isEmpty()) {
                            Box(modifier = Modifier.padding(14.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    "No subdirectories inside '${browseDir.name}'. Tap Open below to use this folder.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.mutedForeground,
                                )
                            }
                        } else {
                            LazyColumn(modifier = Modifier.fillMaxWidth().padding(4.dp)) {
                                items(subdirs, key = { it.absolutePath }) { sub ->
                                    Row(
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable { browsePath = sub.absolutePath }
                                                .padding(horizontal = 8.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.FolderOpen,
                                            null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = sub.name,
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

                    folderError?.let { err ->
                        Text(err, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                } else {
                    OutlinedTextField(
                        value = cloneOrNameDraft,
                        onValueChange = { cloneOrNameDraft = it },
                        placeholder = {
                            Text(if (mode == 1) "https://github.com/owner/repo.git" else "my-web-agent-app")
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            val canOpenDirectBrowse =
                hasFullStorage &&
                    LocalStoragePaths.hasStorageAccessForPath(context, browseDir.absolutePath) &&
                    browseDir.exists() &&
                    browseDir.isDirectory &&
                    browseDir.canRead()
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                onClick = {
                    when (mode) {
                        0 -> {
                            if (canOpenDirectBrowse) {
                                onRegisterFolder(browseDir.absolutePath)
                            } else {
                                preferSafCopyImport = !hasFullStorage
                                docTreeLauncher.launch(null)
                            }
                        }
                        1 -> if (cloneOrNameDraft.isNotBlank()) onClone(cloneOrNameDraft)
                        else -> onCreateNew(cloneOrNameDraft.ifBlank { "workspace" }, true)
                    }
                },
            ) {
                Text(
                    when (mode) {
                        0 -> if (canOpenDirectBrowse) "Open Folder" else "Pick Folder (SAF)"
                        1 -> "Clone Repo"
                        else -> "Create Workspace"
                    },
                    color = colors.onAccent,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = colors.secondaryForeground) } },
    )
}
