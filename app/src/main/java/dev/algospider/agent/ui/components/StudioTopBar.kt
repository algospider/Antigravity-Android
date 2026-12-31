package dev.algospider.agent.ui.components

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.DockPanel
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.ui.theme.LocalAntigravityColors

@Composable
fun StudioTopBar(
    workspaceName: String,
    missionTitle: String,
    missionStatus: String,
    isRunning: Boolean,
    needsYouCount: Int,
    terminalTabCount: Int,
    artifactCount: Int,
    changesCount: Int,
    browserIsAgentActive: Boolean,
    isDesktopLayout: Boolean,
    activeDestination: StudioDestination,
    desktopDockPanel: DockPanel,
    showDesktopDock: Boolean,
    onOpenMissionControl: () -> Unit,
    onSelectDestination: (StudioDestination) -> Unit,
    onSelectDesktopDock: (DockPanel) -> Unit,
    onToggleDesktopDock: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    runningMissionsCount: Int = 0,
    onOpenSetupGuide: () -> Unit = {},
) {
    val colors = LocalAntigravityColors.current

    Column(modifier = modifier.fillMaxWidth().background(colors.sidebar)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!isDesktopLayout) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.sidebarElevated,
                        onClick = onOpenMissionControl,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.Menu,
                                contentDescription = "Mission Control",
                                tint = colors.foreground,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }

                    if (needsYouCount > 0) {
                        Box(
                            modifier =
                                Modifier.align(Alignment.TopEnd)
                                    .padding(top = 6.dp, end = 6.dp)
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(colors.warning)
                        )
                    }
                }
            }

            Column(
                modifier =
                    Modifier.weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .clickable(enabled = !isDesktopLayout, onClick = onOpenMissionControl)
                        .padding(horizontal = 6.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = workspaceName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isRunning) {
                        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(colors.success))
                    }
                }
                Text(
                    text = "$missionTitle · $missionStatus",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isRunning) colors.success else colors.secondaryForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (runningMissionsCount > 0) {
                Box(
                    modifier =
                        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onOpenMissionControl),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.success.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "$runningMissionsCount running",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            fontSize = 10.sp,
                            maxLines = 1,
                            color = colors.success,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (needsYouCount > 0) {
                Box(
                    modifier =
                        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onOpenMissionControl),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.warning.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "$needsYouCount Needs you",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            maxLines = 1,
                            color = colors.warning,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (isDesktopLayout) {
                IconButton(onClick = onToggleDesktopDock, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.ViewColumn,
                        contentDescription = "Toggle Inspector Dock",
                        tint = if (showDesktopDock) colors.accent else colors.secondaryForeground,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            IconButton(onClick = onOpenSetupGuide, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                    contentDescription = "Setup & Beginner Guide",
                    tint = colors.secondaryForeground,
                    modifier = Modifier.size(19.dp),
                )
            }

            IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Outlined.Tune,
                    contentDescription = "Studio Configuration",
                    tint = colors.secondaryForeground,
                    modifier = Modifier.size(19.dp),
                )
            }
        }

        if (!isDesktopLayout) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.canvas,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(top = 2.dp, bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StudioDestination.entries.forEach { dest ->
                        val badge: String? =
                            when (dest) {
                                StudioDestination.MISSION -> if (isRunning) "LIVE" else null
                                StudioDestination.WORKBENCH -> if (changesCount > 0) changesCount.toString() else null
                                StudioDestination.TERMINAL ->
                                    if (terminalTabCount > 0) terminalTabCount.toString() else null
                                StudioDestination.BROWSER -> if (browserIsAgentActive) "AUTO" else null
                                StudioDestination.ARTIFACTS -> if (artifactCount > 0) artifactCount.toString() else null
                            }
                        SwitcherChip(
                            label = dest.label,
                            badge = badge,
                            selected = activeDestination == dest,
                            accentBadge =
                                (dest == StudioDestination.MISSION && isRunning) ||
                                    (dest == StudioDestination.BROWSER && browserIsAgentActive),
                            compactMobile = true,
                            onClick = { onSelectDestination(dest) },
                        )
                    }
                }
            }
        } else {
            // Desktop: center shows Mission vs Artifacts, dock tabs control the right workbench
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SwitcherChip(
                        label = "Mission",
                        badge = if (isRunning) "LIVE" else null,
                        selected = activeDestination == StudioDestination.MISSION,
                        accentBadge = isRunning,
                        onClick = { onSelectDestination(StudioDestination.MISSION) },
                    )
                    SwitcherChip(
                        label = "Artifacts",
                        badge = if (artifactCount > 0) artifactCount.toString() else null,
                        selected = activeDestination == StudioDestination.ARTIFACTS,
                        accentBadge = false,
                        onClick = { onSelectDestination(StudioDestination.ARTIFACTS) },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DockPanel.entries.forEach { panel ->
                        val badge =
                            when (panel) {
                                DockPanel.CODE_AND_GIT -> if (changesCount > 0) changesCount.toString() else null
                                DockPanel.TERMINAL -> if (terminalTabCount > 0) terminalTabCount.toString() else null
                                DockPanel.BROWSER -> if (browserIsAgentActive) "AUTO" else null
                                DockPanel.ARTIFACTS -> if (artifactCount > 0) artifactCount.toString() else null
                            }
                        SwitcherChip(
                            label = panel.label,
                            badge = badge,
                            selected = showDesktopDock && desktopDockPanel == panel,
                            accentBadge = panel == DockPanel.BROWSER && browserIsAgentActive,
                            onClick = { onSelectDesktopDock(panel) },
                        )
                    }
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.border)
    }
}

@Composable
private fun SwitcherChip(
    label: String,
    badge: String?,
    selected: Boolean,
    accentBadge: Boolean,
    compactMobile: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val bg by
        animateColorAsState(
            if (selected) colors.sidebarElevated else androidx.compose.ui.graphics.Color.Transparent,
            label = "chipBg",
        )
    val borderColor by
        animateColorAsState(
            if (selected) colors.accent.copy(alpha = 0.55f) else androidx.compose.ui.graphics.Color.Transparent,
            label = "chipBorder",
        )
    val textColor by
        animateColorAsState(if (selected) colors.foreground else colors.mutedForeground, label = "chipText")

    // Outer 48dp touch wrapper guarantees accessible hit targets while keeping the segmented pill track sleek.
    Box(
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = bg,
            border = if (selected) BorderStroke(1.dp, borderColor) else null,
        ) {
            Row(
                modifier =
                    Modifier.padding(
                        horizontal = if (compactMobile) 8.dp else 12.dp,
                        vertical = if (compactMobile) 6.dp else 7.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compactMobile) 4.dp else 5.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = textColor,
                    fontSize = if (compactMobile) 11.5.sp else 12.sp,
                    maxLines = 1,
                    softWrap = false,
                )
                if (badge != null) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        color = if (accentBadge) colors.success else colors.link,
                    )
                }
            }
        }
    }
}
