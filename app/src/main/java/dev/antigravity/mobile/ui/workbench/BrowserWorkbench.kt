package dev.antigravity.mobile.ui.workbench

import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.antigravity.mobile.StudioCoordinator
import dev.antigravity.mobile.browser.BrowserControlMode
import dev.antigravity.mobile.ui.theme.LocalAntigravityColors

@Composable
fun BrowserWorkbench(coordinator: StudioCoordinator, modifier: Modifier = Modifier) {
    val colors = LocalAntigravityColors.current
    val browser = coordinator.browserController
    val state by browser.state.collectAsState()
    val focusManager = LocalFocusManager.current

    var urlDraft by remember(state.currentUrl) { mutableStateOf(state.currentUrl) }
    var showConsole by remember { mutableStateOf(false) }

    LaunchedEffect(state.currentUrl) { urlDraft = state.currentUrl }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = { browser.goBack() }, enabled = state.canGoBack, modifier = Modifier.size(34.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    "Back",
                    tint = if (state.canGoBack) colors.foreground else colors.placeholder,
                    modifier = Modifier.size(17.dp),
                )
            }
            IconButton(
                onClick = { browser.goForward() },
                enabled = state.canGoForward,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowForward,
                    "Forward",
                    tint = if (state.canGoForward) colors.foreground else colors.placeholder,
                    modifier = Modifier.size(17.dp),
                )
            }
            IconButton(onClick = { browser.reload() }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Refresh, "Reload", tint = colors.foreground, modifier = Modifier.size(17.dp))
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.weight(1f),
            ) {
                BasicTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelSmall.copy(color = colors.foreground),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions =
                        KeyboardActions(
                            onGo = {
                                browser.navigateUser(urlDraft)
                                focusManager.clearFocus()
                            }
                        ),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Surface(
                shape = RoundedCornerShape(7.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                onClick = { showConsole = !showConsole },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.Outlined.BugReport,
                        "Console",
                        tint =
                            if (state.consoleLogs.any { it.level.contains("ERROR") }) colors.error
                            else colors.secondaryForeground,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        state.consoleLogs.size.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.foreground,
                    )
                }
            }
        }

        Row(
            modifier =
                Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 10.dp).padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
                onClick = { browser.startOrOpenWorkspacePreview() },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Outlined.Visibility, null, tint = colors.success, modifier = Modifier.size(13.dp))
                    Text("Serve Workspace", style = MaterialTheme.typography.labelSmall, color = colors.foreground)
                }
            }
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = colors.accentMuted,
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                onClick = { coordinator.attachBrowserSnapshot() },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, null, tint = colors.accent, modifier = Modifier.size(13.dp))
                    Text("@browser", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                }
            }
        }

        if (state.isLoading) {
            LinearProgressIndicator(
                progress = { state.progress / 100f },
                color = colors.accent,
                trackColor = colors.border,
                modifier = Modifier.fillMaxWidth().height(2.dp),
            )
        } else {
            HorizontalDivider(thickness = 1.dp, color = colors.border)
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(colors.canvas)) {
            AndroidView(
                factory = {
                    val container = browser.hostContainer
                    (container.parent as? ViewGroup)?.removeView(container)
                    container
                },
                modifier = Modifier.fillMaxSize(),
            )

            if (state.currentUrl == "about:blank" && !state.isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize().background(colors.canvas).padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Visibility,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(28.dp),
                            )
                            Text(
                                text = "Preview & Inspector",
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.foreground,
                            )
                            Text(
                                text =
                                    "Tap 'Serve Workspace' above to launch local preview, or enter any URL to inspect DOM and console logs.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryForeground,
                            )
                        }
                    }
                }
            }

            if (state.controlMode == BrowserControlMode.AGENT_ACTIVE || state.userPausedAgent) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.sidebar.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, if (state.userPausedAgent) colors.warning else colors.accent),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = state.lastAgentAction ?: "Browser automation active",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (state.userPausedAgent) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.accent,
                                onClick = { browser.resumeAgentControl() },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.PlayArrow,
                                        null,
                                        tint = colors.onAccent,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text("Resume", style = MaterialTheme.typography.labelSmall, color = colors.onAccent)
                                }
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.warning.copy(alpha = 0.18f),
                                border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.55f)),
                                onClick = { browser.takeControlByUser() },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.PanTool,
                                        null,
                                        tint = colors.warning,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        "Take control",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.warning,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(visible = showConsole) {
            Column(modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 210.dp).background(colors.sidebar)) {
                HorizontalDivider(thickness = 1.dp, color = colors.border)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "CONSOLE (${state.consoleLogs.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.card,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = { browser.clearConsoleLogs() },
                        ) {
                            Text(
                                "Clear",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                        IconButton(onClick = { showConsole = false }, modifier = Modifier.size(26.dp)) {
                            Icon(
                                Icons.Outlined.Close,
                                "Close console",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                if (state.consoleLogs.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "No console output captured",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(state.consoleLogs) { log ->
                            val c =
                                when {
                                    log.level.contains("ERROR") || log.level.contains("BLOCKED") -> colors.error
                                    log.level.contains("WARN") -> colors.warning
                                    else -> colors.foreground
                                }
                            Text(
                                "[${log.timestamp}] ${log.level}: ${log.message}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = c,
                            )
                        }
                    }
                }
            }
        }
    }
}
