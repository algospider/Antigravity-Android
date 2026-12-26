@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.config.PermissionStatusSnapshot
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.AutonomyPolicy
import dev.algospider.agent.kernel.ToolCapabilityGroup
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.mcp.McpConnectionState
import dev.algospider.agent.mcp.McpTransportKind
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File

private enum class SettingsTab(val label: String) {
    PROVIDERS("Models"),
    POLICY("Agent"),
    RULES("Workspace"),
    MCP_THEME("System"),
}

@Composable
fun StudioSettingsSheet(coordinator: StudioCoordinator, onOpenSetupGuide: () -> Unit = {}, onDismiss: () -> Unit) {
    val colors = LocalAntigravityColors.current
    val config by coordinator.config.collectAsState()
    val activeWorkspace by coordinator.workspaceStore.activeWorkspace.collectAsState()
    val modelFetchStatus by coordinator.modelFetchStatus.collectAsState()
    val mcpStatuses by coordinator.mcpClient.statuses.collectAsState()
    val permissions by coordinator.permissions.collectAsState()
    val backendSummary by coordinator.terminalRuntime.backendSummary.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    var activeTab by remember { mutableStateOf(SettingsTab.PROVIDERS) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                Modifier.fillMaxWidth(0.95f)
                    .widthIn(max = 760.dp)
                    .fillMaxHeight(0.90f)
                    .navigationBarsPadding()
                    .imePadding(),
            shape = RoundedCornerShape(14.dp),
            color = colors.canvas,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Antigravity Studio Settings",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.foreground,
                        )
                        Text(
                            text = "Models, agent autonomy, workspace rules & system runtime",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close Settings",
                            tint = colors.foreground,
                        )
                    }
                }

                // Tab bar
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(colors.sidebar)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsTab.entries.forEach { tab ->
                        val selected = tab == activeTab
                        Surface(
                            modifier = Modifier.clickable { activeTab = tab },
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) colors.secondary else colors.card,
                            border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                        ) {
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) colors.foreground else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
                HorizontalDivider(color = colors.border)

                // Body
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when (activeTab) {
                        SettingsTab.PROVIDERS ->
                            ProvidersAndModelsTab(
                                coordinator = coordinator,
                                configState = config,
                                providers = config.providers,
                                activeProviderId = config.activeProviderId,
                                activeModelId = config.activeModelId,
                                modelFetchStatus = modelFetchStatus,
                            )

                        SettingsTab.POLICY -> {
                            var policyRefreshTick by remember { mutableStateOf(0) }
                            val savedPolicies = remember(policyRefreshTick) { coordinator.listSavedPolicies() }
                            PolicyAndToolsTab(
                                mode = config.defaultMode,
                                policy = config.autonomyPolicy,
                                approvalMode = config.approvalMode,
                                enableLoopDetection = config.enableLoopDetection,
                                enableNextSpeakerCheck = config.enableNextSpeakerCheck,
                                thinking = config.thinkingMode,
                                enabledGroups = config.enabledGroups,
                                savedPolicies = savedPolicies,
                                onSelectMode = coordinator::setMode,
                                onSelectPolicy = coordinator::setPolicy,
                                onSelectApprovalMode = coordinator::setApprovalMode,
                                onToggleLoopDetection = coordinator::toggleLoopDetection,
                                onToggleNextSpeakerCheck = coordinator::toggleNextSpeakerCheck,
                                onRemovePolicy = { id ->
                                    coordinator.removeSavedPolicy(id)
                                    policyRefreshTick++
                                },
                                onSelectThinking = coordinator::setThinkingMode,
                                onToggleGroup = coordinator::toggleToolGroup,
                            )
                        }

                        SettingsTab.RULES -> {
                            val discoveredSubagents =
                                remember(activeWorkspace.path, config.approvalMode) { coordinator.inspectSubagents() }
                            RulesAndSkillsTab(
                                workspacePath = activeWorkspace.path,
                                discoveredSubagents = discoveredSubagents,
                                onSaveInstructions = coordinator::saveWorkspaceInstructions,
                                onCreateSkill = coordinator::createSampleSkill,
                            )
                        }

                        SettingsTab.MCP_THEME ->
                            McpAndAppearanceTab(
                                themeMode = config.themeMode,
                                onSelectTheme = coordinator::setThemeMode,
                                permissions = permissions,
                                terminalBackendSummary = backendSummary,
                                onGrantStorage = {
                                    runCatching {
                                        context.startActivity(
                                            AndroidPermissionsManager.createAllFilesAccessIntent(context)
                                        )
                                    }
                                },
                                onGrantNotifications = {
                                    runCatching {
                                        context.startActivity(
                                            AndroidPermissionsManager.createNotificationSettingsIntent(context)
                                        )
                                    }
                                },
                                onGrantBattery = {
                                    runCatching {
                                        context.startActivity(
                                            AndroidPermissionsManager.createBatteryOptimizationIntent(context)
                                        )
                                    }
                                },
                                onRepairSandbox = { coordinator.terminalRuntime.resetAndReinstallSandbox() },
                                onOpenSetupGuide = {
                                    onDismiss()
                                    onOpenSetupGuide()
                                },
                                mcpServers = config.mcpServers,
                                statuses = mcpStatuses,
                                onAddMcp = coordinator::addMcpServer,
                                onToggleMcp = coordinator::toggleMcpServer,
                                onRemoveMcp = coordinator::removeMcpServer,
                            )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProvidersAndModelsTab(
    coordinator: StudioCoordinator,
    configState: dev.algospider.agent.config.StudioConfigState,
    providers: List<ProviderSetting>,
    activeProviderId: String,
    activeModelId: String,
    modelFetchStatus: String?,
) {
    val colors = LocalAntigravityColors.current
    val catalogProviders by coordinator.catalogProviders.collectAsState()
    var catalogFilter by remember { mutableStateOf("") }
    val resolvedActive = remember(configState) { configState.resolveActiveProviderAndModel() }
    var selectedPreset by remember {
        mutableStateOf(resolvedActive?.first?.let { configState.presetForProvider(it) } ?: ProviderPreset.GEMINI)
    }
    var apiKey by
        remember(selectedPreset) {
            val existing = providers.firstOrNull { it.name.equals(selectedPreset.displayName, ignoreCase = true) }
            val key =
                when (existing) {
                    is ProviderSetting.Google -> existing.apiKey
                    is ProviderSetting.Claude -> existing.apiKey
                    is ProviderSetting.OpenAI -> existing.apiKey
                    else -> ""
                }
            mutableStateOf(key)
        }
    var baseUrl by
        remember(selectedPreset) {
            val existing = providers.firstOrNull { it.name.equals(selectedPreset.displayName, ignoreCase = true) }
            val url =
                when (existing) {
                    is ProviderSetting.Google -> existing.baseUrl
                    is ProviderSetting.Claude -> existing.baseUrl
                    is ProviderSetting.OpenAI -> existing.baseUrl
                    else -> selectedPreset.defaultBaseUrl
                }
            mutableStateOf(url)
        }
    var customModel by
        remember(selectedPreset, activeProviderId, activeModelId) {
            val existing = providers.firstOrNull { it.name.equals(selectedPreset.displayName, ignoreCase = true) }
            val currentModel =
                if (existing != null && existing.id.toString() == activeProviderId && activeModelId.isNotBlank()) {
                    activeModelId
                } else {
                    existing?.models?.firstOrNull()?.modelId ?: selectedPreset.sampleModels.first()
                }
            mutableStateOf(currentModel)
        }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.accentMuted,
        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(11.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = "Current Active Model", style = MaterialTheme.typography.labelSmall, color = colors.accent)
            Text(
                text = "${resolvedActive?.first?.name ?: "None"} · ${resolvedActive?.second?.modelId ?: activeModelId}",
                style = MaterialTheme.typography.titleSmall,
                fontFamily = FontFamily.Monospace,
                color = colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (!modelFetchStatus.isNullOrBlank()) {
        val isErrorStatus =
            modelFetchStatus.startsWith("Fetch failed", ignoreCase = true) ||
                modelFetchStatus.contains("returned 0 models", ignoreCase = true)
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (isErrorStatus) colors.error.copy(alpha = 0.14f) else colors.accentMuted,
            border =
                BorderStroke(
                    1.dp,
                    if (isErrorStatus) colors.error.copy(alpha = 0.5f) else colors.accent.copy(alpha = 0.4f),
                ),
        ) {
            Text(
                text = modelFetchStatus,
                style = MaterialTheme.typography.bodySmall,
                color = colors.foreground,
                modifier = Modifier.padding(10.dp),
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Quick Provider Setup", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
        OutlinedButton(
            onClick = { coordinator.syncOpenCodeCatalog() },
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, colors.border),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(13.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text("Sync models.dev", fontSize = 11.sp)
        }
    }
    Text(
        text =
            "Supports OpenCode's models.dev ecosystem: NVIDIA NIM, Google AI Studio / Vertex, Anthropic, OpenRouter, xAI, Mistral, Together, Fireworks, Cerebras, DeepSeek, Groq & local.",
        style = MaterialTheme.typography.bodySmall,
        color = colors.mutedForeground,
    )
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ProviderPreset.entries.forEach { preset ->
            val selected = preset == selectedPreset
            Surface(
                modifier = Modifier.clickable { selectedPreset = preset },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Text(
                    text = preset.displayName,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) colors.foreground else colors.secondaryForeground,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("API Key") },
                placeholder = { Text("Optional for local endpoints (e.g. Ollama)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.border,
                        focusedTextColor = colors.foreground,
                        unfocusedTextColor = colors.foreground,
                    ),
            )
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("Base URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.border,
                        focusedTextColor = colors.foreground,
                        unfocusedTextColor = colors.foreground,
                    ),
            )
            OutlinedTextField(
                value = customModel,
                onValueChange = { customModel = it },
                label = { Text("Primary Model ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.border,
                        focusedTextColor = colors.foreground,
                        unfocusedTextColor = colors.foreground,
                    ),
            )
            val sampleChips =
                remember(selectedPreset, catalogProviders) {
                    val catModels =
                        selectedPreset.catalogId
                            .takeIf { it.isNotBlank() }
                            ?.let { cid ->
                                catalogProviders
                                    .firstOrNull { it.id.equals(cid, ignoreCase = true) }
                                    ?.models
                                    ?.take(8)
                                    ?.map { it.id }
                            }
                            .orEmpty()
                    (selectedPreset.sampleModels + catModels).distinct()
                }
            if (sampleChips.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    sampleChips.forEach { sampleId ->
                        val isPicked = customModel.trim().equals(sampleId, ignoreCase = true)
                        val existingForPreset =
                            providers.firstOrNull { it.name.equals(selectedPreset.displayName, ignoreCase = true) }
                        Surface(
                            modifier =
                                Modifier.clickable {
                                    customModel = sampleId
                                    if (existingForPreset != null && apiKey.isNotBlank()) {
                                        coordinator.selectModel(existingForPreset.id.toString(), sampleId)
                                    }
                                },
                            shape = RoundedCornerShape(6.dp),
                            color = if (isPicked) colors.accentMuted else colors.secondary,
                            border = BorderStroke(1.dp, if (isPicked) colors.accent else colors.border),
                        ) {
                            Text(
                                text = sampleId,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (isPicked) colors.accent else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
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
                Button(
                    onClick = { coordinator.upsertProvider(selectedPreset, apiKey, baseUrl, customModel) },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save & Activate", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { coordinator.fetchLiveModelsForPreset(selectedPreset, apiKey, baseUrl, customModel) },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, colors.border),
                ) {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Fetch Live", fontSize = 12.sp)
                }
            }
        }
    }

    if (catalogProviders.isNotEmpty()) {
        val visibleCatalog =
            remember(catalogProviders, catalogFilter) {
                if (catalogFilter.isBlank()) catalogProviders.take(18)
                else
                    catalogProviders
                        .filter {
                            it.name.contains(catalogFilter, ignoreCase = true) ||
                                it.id.contains(catalogFilter, ignoreCase = true)
                        }
                        .take(18)
            }
        Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "OpenCode models.dev Directory (${catalogProviders.size} providers)",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.foreground,
                )
                OutlinedTextField(
                    value = catalogFilter,
                    onValueChange = { catalogFilter = it },
                    placeholder = { Text("Search provider (nvidia, nebius, deepinfra…)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.accent,
                            unfocusedBorderColor = colors.border,
                            focusedTextColor = colors.foreground,
                            unfocusedTextColor = colors.foreground,
                        ),
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleCatalog.forEach { catProv ->
                        Surface(
                            modifier =
                                Modifier.clickable {
                                    val keyForCatalog =
                                        if (catProv.id.equals(selectedPreset.catalogId, ignoreCase = true)) apiKey
                                        else ""
                                    coordinator.applyCatalogProvider(catProv, keyForCatalog)
                                    ProviderPreset.entries
                                        .firstOrNull { it.catalogId.equals(catProv.id, ignoreCase = true) }
                                        ?.let { selectedPreset = it }
                                },
                            shape = RoundedCornerShape(6.dp),
                            color = colors.secondary,
                            border = BorderStroke(1.dp, colors.border),
                        ) {
                            Text(
                                text = "${catProv.name} (${catProv.models.size})",
                                fontSize = 11.sp,
                                color = colors.foreground,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    Text("Configured Providers & Live Models", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    providers.forEach { provider ->
        val isProvActive = provider.id.toString() == activeProviderId
        val subtitle =
            when (provider) {
                is ProviderSetting.Google -> provider.baseUrl
                is ProviderSetting.Claude -> provider.baseUrl
                is ProviderSetting.OpenAI -> provider.baseUrl
            }
        var modelFilter by remember(provider.id) { mutableStateOf("") }
        val filteredModels =
            remember(provider.models, modelFilter) {
                val base =
                    if (modelFilter.isBlank()) provider.models
                    else
                        provider.models.filter {
                            it.modelId.contains(modelFilter, ignoreCase = true) ||
                                it.displayName.contains(modelFilter, ignoreCase = true)
                        }
                base.take(if (modelFilter.isBlank()) 40 else 80)
            }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.card,
            border = BorderStroke(1.dp, if (isProvActive) colors.accent else colors.border),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${provider.name} (${provider.models.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = { coordinator.fetchLiveModels(provider) },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding =
                            androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Fetch Live", fontSize = 12.sp)
                    }
                }

                if (provider.models.size > 10) {
                    OutlinedTextField(
                        value = modelFilter,
                        onValueChange = { modelFilter = it },
                        placeholder = {
                            Text("Filter ${provider.models.size} models…", style = MaterialTheme.typography.bodySmall)
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors =
                            OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = colors.accent,
                                unfocusedBorderColor = colors.border,
                                focusedTextColor = colors.foreground,
                                unfocusedTextColor = colors.foreground,
                            ),
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    filteredModels.forEach { m ->
                        val selected = isProvActive && m.modelId.equals(activeModelId, ignoreCase = true)
                        Surface(
                            modifier =
                                Modifier.clickable {
                                    selectedPreset = configState.presetForProvider(provider)
                                    coordinator.selectModel(provider.id.toString(), m.modelId)
                                },
                            shape = RoundedCornerShape(6.dp),
                            color = if (selected) colors.accent else colors.secondary,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (selected) {
                                    Icon(
                                        Icons.Outlined.Check,
                                        contentDescription = null,
                                        tint = colors.onAccent,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                                Text(
                                    text = m.displayName.ifEmpty { m.modelId },
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (selected) colors.onAccent else colors.foreground,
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
private fun PolicyAndToolsTab(
    mode: AgentMode,
    policy: AutonomyPolicy,
    approvalMode: ApprovalMode,
    enableLoopDetection: Boolean,
    enableNextSpeakerCheck: Boolean,
    thinking: AgentThinkingMode,
    enabledGroups: Set<ToolCapabilityGroup>,
    savedPolicies: List<PolicyRule>,
    onSelectMode: (AgentMode) -> Unit,
    onSelectPolicy: (AutonomyPolicy) -> Unit,
    onSelectApprovalMode: (ApprovalMode) -> Unit,
    onToggleLoopDetection: () -> Unit,
    onToggleNextSpeakerCheck: () -> Unit,
    onRemovePolicy: (String) -> Unit,
    onSelectThinking: (AgentThinkingMode) -> Unit,
    onToggleGroup: (ToolCapabilityGroup) -> Unit,
) {
    val colors = LocalAntigravityColors.current

    Text("Default Mission Mode", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AgentMode.entries.forEach { item ->
            val selected = item == mode
            Surface(
                modifier = Modifier.fillMaxWidth().clickable { onSelectMode(item) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                        Text(
                            item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                    if (selected) Icon(Icons.Outlined.Check, contentDescription = null, tint = colors.accent)
                }
            }
        }
    }

    Text("Autonomy Approval Policy", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AutonomyPolicy.entries.forEach { item ->
            val selected = item == policy
            Surface(
                modifier = Modifier.fillMaxWidth().clickable { onSelectPolicy(item) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall, color = colors.foreground)
                        Text(
                            item.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                    if (selected) Icon(Icons.Outlined.Check, contentDescription = null, tint = colors.accent)
                }
            }
        }
    }

    Text("Reasoning Effort", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AgentThinkingMode.entries.forEach { item ->
            val selected = item == thinking
            Surface(
                modifier = Modifier.clickable { onSelectThinking(item) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accent else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) colors.onAccent else colors.foreground,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }

    Text("Dynamic Tool Capabilities", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ToolCapabilityGroup.entries.forEach { grp ->
            val enabled = grp in enabledGroups
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clickable { onToggleGroup(grp) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(grp.label, style = MaterialTheme.typography.bodyMedium, color = colors.foreground)
                    Switch(checked = enabled, onCheckedChange = { onToggleGroup(grp) })
                }
            }
        }
    }

    Text("Edit & Command Approval", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ApprovalMode.entries.forEach { m ->
            val selected = m == approvalMode
            Surface(
                modifier = Modifier.weight(1f).clickable { onSelectApprovalMode(m) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accent else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Text(
                    text =
                        when (m) {
                            ApprovalMode.DEFAULT -> "Ask"
                            ApprovalMode.AUTO_EDIT -> "Auto-Edit"
                            ApprovalMode.PLAN -> "Plan"
                            ApprovalMode.YOLO -> "Full Auto"
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) colors.onAccent else colors.foreground,
                    modifier = Modifier.padding(vertical = 8.dp).wrapContentWidth(),
                )
            }
        }
    }

    Text("Execution Safeguards", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { onToggleLoopDetection() }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "3-Layer Loop Detection",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.foreground,
                    )
                    Text(
                        "Detects repeated tool cycles, chanting streams, and stalls",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
                Switch(checked = enableLoopDetection, onCheckedChange = { onToggleLoopDetection() })
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { onToggleNextSpeakerCheck() }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Next-Speaker Auto-Continue",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.foreground,
                    )
                    Text(
                        "Automatically resumes turns that ended mid-plan without tools",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
                Switch(checked = enableNextSpeakerCheck, onCheckedChange = { onToggleNextSpeakerCheck() })
            }
        }
    }

    if (savedPolicies.isNotEmpty()) {
        Text(
            "Saved Allowlist Policy Rules (${savedPolicies.size})",
            style = MaterialTheme.typography.titleSmall,
            color = colors.foreground,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            savedPolicies.forEach { rule ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                rule.commandPrefix ?: rule.mcpServerName ?: rule.toolName ?: rule.id,
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            Text(
                                rule.description ?: "${rule.decision} · priority ${rule.priority}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryForeground,
                            )
                        }
                        IconButton(onClick = { onRemovePolicy(rule.id) }) {
                            Icon(Icons.Outlined.DeleteOutline, "Remove rule", tint = colors.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RulesAndSkillsTab(
    workspacePath: String,
    discoveredSubagents: List<LocalAgentDefinition>,
    onSaveInstructions: (String) -> Unit,
    onCreateSkill: (String, String, String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val inspection = remember(workspacePath) { WorkspaceFiles.inspectWorkspace(File(workspacePath)) }
    var agentsMd by
        remember(workspacePath, inspection.instructionsText) {
            mutableStateOf(
                inspection.instructionsText
                    ?: "# Project Instructions (AGENTS.md)\n\n- Keep changes modular and verified.\n"
            )
        }
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }
    var skillBody by remember { mutableStateOf("") }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Workspace Context Snapshot", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
            Text(
                text =
                    "Files: ${inspection.fileCount} • Stack: ${inspection.techStack.ifEmpty { listOf("Generic") }.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
            if (discoveredSubagents.isNotEmpty()) {
                Text(
                    text = "Subagents: ${discoveredSubagents.joinToString(", ") { it.name }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedForeground,
                )
            }
        }
    }

    Text("Workspace AGENTS.md Instructions", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    OutlinedTextField(
        value = agentsMd,
        onValueChange = { agentsMd = it },
        minLines = 5,
        modifier = Modifier.fillMaxWidth(),
        colors =
            OutlinedTextFieldDefaults.colors(
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.border,
                focusedTextColor = colors.foreground,
                unfocusedTextColor = colors.foreground,
            ),
    )
    Button(
        onClick = { onSaveInstructions(agentsMd) },
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
    ) {
        Text("Save AGENTS.md")
    }

    Text("Discovered Skills (.agent/skills)", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    if (inspection.skills.isEmpty()) {
        Text(
            "No local workspace skills yet.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.mutedForeground,
        )
    } else {
        inspection.skills.forEach { sk ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(sk.name, style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    if (sk.description.isNotBlank()) {
                        Text(
                            sk.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                }
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Create Workspace Skill", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
            OutlinedTextField(
                value = skillName,
                onValueChange = { skillName = it },
                label = { Text("Skill slug (e.g. api-testing)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = skillDesc,
                onValueChange = { skillDesc = it },
                label = { Text("When to use this skill") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = skillBody,
                onValueChange = { skillBody = it },
                label = { Text("Skill instructions (Markdown)") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    if (skillName.isNotBlank()) {
                        onCreateSkill(skillName, skillDesc, skillBody)
                        skillName = ""
                        skillDesc = ""
                        skillBody = ""
                    }
                },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            ) {
                Text("Add Skill")
            }
        }
    }
}

@Composable
private fun McpAndAppearanceTab(
    themeMode: StudioThemeMode,
    onSelectTheme: (StudioThemeMode) -> Unit,
    permissions: PermissionStatusSnapshot?,
    terminalBackendSummary: String,
    onGrantStorage: () -> Unit,
    onGrantNotifications: () -> Unit,
    onGrantBattery: () -> Unit,
    onRepairSandbox: () -> Unit,
    onOpenSetupGuide: () -> Unit,
    mcpServers: List<dev.algospider.agent.mcp.McpServerProfile>,
    statuses: Map<String, dev.algospider.agent.mcp.McpServerStatus>,
    onAddMcp: (String, String, McpTransportKind) -> Unit,
    onToggleMcp: (String) -> Unit,
    onRemoveMcp: (String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    var nameDraft by remember { mutableStateOf("") }
    var urlDraft by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf(McpTransportKind.STREAMABLE_HTTP) }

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
                modifier = Modifier.clickable { onSelectTheme(mode) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accent else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
            ) {
                Text(
                    text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) colors.onAccent else colors.foreground,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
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
                McpConnectionState.CONNECTED -> "Connected • ${st.toolCount} tools"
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
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, onAction: () -> Unit) {
    val colors = LocalAntigravityColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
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
        ) {
            Text(
                text = if (granted) "Granted" else "Grant",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) colors.success else colors.warning,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
    }
}
