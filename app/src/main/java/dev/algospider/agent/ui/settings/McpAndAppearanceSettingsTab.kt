package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import dev.algospider.agent.browser.SearchEnginePreset
import dev.algospider.agent.config.PermissionStatusSnapshot
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.config.StudioThemePalette
import dev.algospider.agent.mcp.McpConnectionState
import dev.algospider.agent.mcp.McpDiscoveredPrompt
import dev.algospider.agent.mcp.McpDiscoveredResource
import dev.algospider.agent.mcp.McpServerProfile
import dev.algospider.agent.mcp.McpServerStatus
import dev.algospider.agent.mcp.McpTransportKind
import dev.algospider.agent.ui.theme.LocalAntigravityColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McpAndAppearanceTab(
    themeMode: StudioThemeMode,
    themePalette: StudioThemePalette,
    onSelectTheme: (StudioThemeMode) -> Unit,
    onSelectPalette: (StudioThemePalette) -> Unit,
    defaultSearchEngine: String,
    searxngUrl: String,
    onSelectSearchEngine: (String) -> Unit,
    onSaveSearxngUrl: (String) -> Unit,
    permissions: PermissionStatusSnapshot?,
    terminalBackendSummary: String,
    onGrantStorage: () -> Unit,
    onGrantNotifications: () -> Unit,
    onGrantBattery: () -> Unit,
    onRepairSandbox: () -> Unit,
    onOpenSetupGuide: () -> Unit,
    mcpServers: List<McpServerProfile>,
    statuses: Map<String, McpServerStatus>,
    mcpResources: List<McpDiscoveredResource>,
    mcpPrompts: List<McpDiscoveredPrompt>,
    onAddMcp: (String, String, McpTransportKind) -> Unit,
    onToggleMcp: (String) -> Unit,
    onRemoveMcp: (String) -> Unit,
    onAttachMcpResource: (McpDiscoveredResource) -> Unit,
    onInsertMcpPrompt: (String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    var nameDraft by remember { mutableStateOf("") }
    var urlDraft by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf(McpTransportKind.STREAMABLE_HTTP) }
    var searxDraft by remember(searxngUrl) { mutableStateOf(searxngUrl) }

    Text("Android Permissions & Rust Terminal", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Terminal Engine: $terminalBackendSummary",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = colors.accent,
            )
            PermissionRow(
                label = "All-Files Storage (/sdcard & PRoot)",
                granted = permissions?.storageGranted == true,
                onAction = onGrantStorage,
            )
            PermissionRow(
                label = "Foreground Notifications",
                granted = permissions?.notificationsGranted == true,
                onAction = onGrantNotifications,
            )
            PermissionRow(
                label = "Unrestricted Background / Servers",
                granted = permissions?.batteryUnrestricted == true,
                onAction = onGrantBattery,
            )
            PermissionRow(
                label = "Local Network Access (MCP / Dev Servers)",
                granted = permissions?.localNetworkGranted ?: true,
                onAction = onGrantNotifications,
            )
            OutlinedButton(onClick = onRepairSandbox, shape = RoundedCornerShape(8.dp)) {
                Text("Reset / Reinstall Ubuntu PRoot Sandbox")
            }
            OutlinedButton(onClick = onOpenSetupGuide, shape = RoundedCornerShape(8.dp)) {
                Text("Open Setup & Beginner Guide")
            }
        }
    }

    HorizontalDivider(color = colors.border)

    Text("Appearance Theme", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioThemeMode.entries.forEach { mode ->
            val selected = mode == themeMode
            Surface(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable { onSelectTheme(mode) },
                shape = RoundedCornerShape(999.dp),
                color = if (selected) colors.accent else colors.card,
                border = BorderStroke(if (selected) 1.dp else 0.5.dp, if (selected) colors.accent else colors.border),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.onAccent else colors.foreground,
                    )
                }
            }
        }
    }

    Text("Color Palette", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioThemePalette.entries.forEach { palette ->
            val selected = palette == themePalette
            Surface(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable { onSelectPalette(palette) },
                shape = RoundedCornerShape(999.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border =
                    BorderStroke(
                        width = if (selected) 1.dp else 0.5.dp,
                        color = if (selected) colors.accent else colors.border,
                    ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Box(
                        modifier =
                            Modifier.size(10.dp).clip(CircleShape).background(Color(palette.darkAccentPreviewHex))
                    )
                    Text(
                        text = palette.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.accent else colors.foreground,
                    )
                }
            }
        }
    }

    HorizontalDivider(color = colors.border)

    Text("Research Browser & Search Engines", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Default search engine used by the Browser omnibox and agent web search/research tools.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchEnginePreset.entries.forEach { preset ->
                    val selected = preset.key.equals(defaultSearchEngine, ignoreCase = true)
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = if (selected) colors.accentMuted else colors.sidebarElevated,
                        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                        onClick = { onSelectSearchEngine(preset.key) },
                    ) {
                        Box(
                            modifier =
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                preset.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) colors.accent else colors.foreground,
                            )
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = searxDraft,
                    onValueChange = { searxDraft = it },
                    label = { Text("Custom SearXNG Base URL (optional)") },
                    placeholder = { Text("https://searx.example.org") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { onSaveSearxngUrl(searxDraft) },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("Save")
                }
            }
        }
    }

    HorizontalDivider(color = colors.border)

    Text("Dynamic MCP Servers", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = nameDraft,
                onValueChange = { nameDraft = it },
                label = { Text("Server name (e.g. context7)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = urlDraft,
                onValueChange = { urlDraft = it },
                label = { Text("Endpoint URL (http://127.0.0.1:8080/mcp or https://...)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                McpTransportKind.entries.forEach { kind ->
                    val selected = kind == transport
                    Surface(
                        modifier = Modifier.clickable { transport = kind },
                        shape = RoundedCornerShape(6.dp),
                        color = if (selected) colors.accentMuted else colors.secondary,
                        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                    ) {
                        Text(
                            text = kind.name,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.foreground,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Button(
                onClick = {
                    if (nameDraft.isNotBlank() && urlDraft.isNotBlank()) {
                        onAddMcp(nameDraft, urlDraft, transport)
                        nameDraft = ""
                        urlDraft = ""
                    }
                },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Connect MCP Server")
            }
        }
    }

    mcpServers.forEach { srv ->
        val st = statuses[srv.id]
        val statusColor =
            when (st?.state) {
                McpConnectionState.CONNECTED -> colors.success
                McpConnectionState.CONNECTING -> colors.warning
                McpConnectionState.ERROR -> colors.error
                else -> colors.mutedForeground
            }
        val statusText =
            when (st?.state) {
                McpConnectionState.CONNECTED ->
                    "Connected • ${st.toolCount} tools • ${st.resourceCount} resources • ${st.promptCount} prompts"
                McpConnectionState.CONNECTING -> "Connecting…"
                McpConnectionState.ERROR -> st.error ?: "Error"
                else -> "Idle"
            }

        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(srv.name, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                    Text(
                        srv.url,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.secondaryForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(statusText, fontSize = 11.sp, color = statusColor)
                }
                Switch(checked = srv.enabled, onCheckedChange = { onToggleMcp(srv.id) })
                IconButton(onClick = { onRemoveMcp(srv.id) }) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Remove MCP server",
                        tint = colors.error,
                    )
                }
            }
        }
    }

    if (mcpResources.isNotEmpty() || mcpPrompts.isNotEmpty()) {
        Text(
            "MCP Resources & Prompts (${mcpResources.size} / ${mcpPrompts.size})",
            style = MaterialTheme.typography.titleSmall,
            color = colors.foreground,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            mcpResources.take(10).forEach { res ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${res.serverName} · ${res.name}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            Text(
                                res.uri,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.secondaryForeground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.accentMuted,
                            onClick = { onAttachMcpResource(res) },
                            modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                            ) {
                                Text("Attach", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                            }
                        }
                    }
                }
            }
            mcpPrompts.take(10).forEach { prompt ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${prompt.serverName} · ${prompt.slashCommand}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            if (prompt.description.isNotBlank()) {
                                Text(
                                    prompt.description,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.secondaryForeground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.accentMuted,
                            onClick = { onInsertMcpPrompt(prompt.slashCommand) },
                            modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                            ) {
                                Text("Insert", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, onAction: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Row(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.foreground,
            modifier = Modifier.weight(1f),
        )
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (granted) colors.success.copy(alpha = 0.14f) else colors.warning.copy(alpha = 0.16f),
            border = BorderStroke(1.dp, if (granted) colors.success else colors.warning),
            onClick = onAction,
            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
        ) {
            Text(
                text = if (granted) "Granted" else "Grant",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) colors.success else colors.warning,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            )
        }
    }
}
