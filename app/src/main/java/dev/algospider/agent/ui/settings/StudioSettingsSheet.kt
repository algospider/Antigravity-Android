@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.config.AndroidPermissionsManager
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    val context = LocalContext.current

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
                Column(modifier = Modifier.fillMaxWidth().zIndex(2f)) {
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
                                text = "Botix Settings",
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

                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .background(colors.sidebar)
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SettingsTab.entries.forEach { tab ->
                            val selected = tab == activeTab
                            Surface(
                                onClick = { activeTab = tab },
                                shape = RoundedCornerShape(999.dp),
                                color = if (selected) colors.accentMuted else colors.card,
                                border =
                                    BorderStroke(
                                        width = if (selected) 1.dp else 0.5.dp,
                                        color =
                                            if (selected) colors.accent.copy(alpha = 0.75f)
                                            else colors.border.copy(alpha = 0.55f),
                                    ),
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                ) {
                                    Text(
                                        text = tab.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) colors.accent else colors.secondaryForeground,
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = colors.border.copy(alpha = 0.6f))
                }

                Column(
                    modifier = Modifier.weight(1f).clipToBounds().verticalScroll(rememberScrollState()).padding(16.dp),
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
                            var policyRefreshTick by remember { mutableIntStateOf(0) }
                            val savedPolicies by
                                produceState(initialValue = emptyList(), policyRefreshTick) {
                                    value = withContext(Dispatchers.IO) { coordinator.listSavedPolicies() }
                                }
                            val initialRulesText by
                                produceState(initialValue = "", activeWorkspace.path) {
                                    value = withContext(Dispatchers.IO) { coordinator.readExecutionRules() }
                                }
                            PolicyAndToolsTab(
                                mode = config.defaultMode,
                                policy = config.autonomyPolicy,
                                approvalMode = config.approvalMode,
                                enableLoopDetection = config.enableLoopDetection,
                                enableNextSpeakerCheck = config.enableNextSpeakerCheck,
                                thinking = config.thinkingMode,
                                enabledGroups = config.enabledGroups,
                                savedPolicies = savedPolicies,
                                providers = config.providers,
                                useFastSummarizer = config.useFastSummarizerModel,
                                fastProviderId = config.fastProviderId,
                                fastModelId = config.fastModelId,
                                onSetFastSummarizer = coordinator::setFastSummarizer,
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
                                initialRulesText = initialRulesText,
                                onSaveExecutionRules = { draft ->
                                    coordinator.saveExecutionRules(draft).also { res ->
                                        if (res.ok) policyRefreshTick++
                                    }
                                },
                                onTestCommandPolicy = { cmd, draft ->
                                    coordinator.testExecutionCommandPolicy(cmd, draft)
                                },
                            )
                        }

                        SettingsTab.RULES -> {
                            val discoveredSubagents by
                                produceState(initialValue = emptyList(), activeWorkspace.path, config.approvalMode) {
                                    value = withContext(Dispatchers.IO) { coordinator.inspectSubagents() }
                                }
                            val hooks by coordinator.discoveredHooks.collectAsState()
                            val experiences by coordinator.experienceCards.collectAsState()
                            RulesAndSkillsTab(
                                workspacePath = activeWorkspace.path,
                                discoveredSubagents = discoveredSubagents,
                                discoveredHooks = hooks,
                                experienceCards = experiences,
                                readHooksJsonAsync = { coordinator.readHooksJson() },
                                onSaveHooksJson = coordinator::saveHooksJson,
                                onSaveExperienceCard = coordinator::saveExperienceCard,
                                onSaveInstructions = coordinator::saveWorkspaceInstructions,
                                onCreateSkill = coordinator::createSampleSkill,
                            )
                        }

                        SettingsTab.MCP_THEME -> {
                            val mcpResources by coordinator.mcpResources.collectAsState()
                            val mcpPrompts by coordinator.mcpPrompts.collectAsState()
                            McpAndAppearanceTab(
                                themeMode = config.themeMode,
                                themePalette = config.themePalette,
                                onSelectTheme = coordinator::setThemeMode,
                                onSelectPalette = coordinator::setThemePalette,
                                defaultSearchEngine = config.defaultSearchEngine,
                                searxngUrl = config.searxngUrl,
                                onSelectSearchEngine = coordinator::setDefaultSearchEngine,
                                onSaveSearxngUrl = coordinator::setSearxngUrl,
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
                                mcpResources = mcpResources,
                                mcpPrompts = mcpPrompts,
                                onAddMcp = coordinator::addMcpServer,
                                onToggleMcp = coordinator::toggleMcpServer,
                                onRemoveMcp = coordinator::removeMcpServer,
                                onAttachMcpResource = { res ->
                                    coordinator.attachMcpResource(res)
                                    onDismiss()
                                },
                                onInsertMcpPrompt = { cmd ->
                                    coordinator.insertSlashPromptCommand(cmd)
                                    onDismiss()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
