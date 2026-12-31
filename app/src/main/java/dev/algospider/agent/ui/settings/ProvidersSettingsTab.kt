@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.config.StudioConfigState
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.ui.components.ProviderConfigForm
import dev.algospider.agent.ui.theme.LocalAntigravityColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProvidersAndModelsTab(
    coordinator: StudioCoordinator,
    configState: StudioConfigState,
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
    var currentApiKeyDraft by remember { mutableStateOf("") }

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
            "Supports Kilo Gateway (free keyless), Gemini AI Studio, NVIDIA NIM, Groq, Cerebras, SambaNova, Z.AI Free, Cohere, OpenCode Zen, OpenRouter, xAI, Mistral, Together, Fireworks, DeepSeek & local endpoints.",
        style = MaterialTheme.typography.bodySmall,
        color = colors.mutedForeground,
    )
    val kiloActive = resolvedActive?.first?.name?.equals(ProviderPreset.KILO.displayName, ignoreCase = true) == true
    if (!kiloActive) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.success.copy(alpha = 0.1f),
            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Instant Free AI · No API Key Needed",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.foreground,
                    )
                    Text(
                        text = "Start coding right now with Kilo Gateway (kilo-auto/free, Nemotron, Solar).",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
                Button(
                    onClick = {
                        selectedPreset = ProviderPreset.KILO
                        coordinator.activateKiloKeylessDefault()
                    },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.success),
                ) {
                    Text("Use Free Kilo", fontSize = 12.sp, color = colors.onAccent)
                }
            }
        }
    }
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ProviderPreset.entries.forEach { preset ->
            val selected = preset == selectedPreset
            val a11yLabel =
                if (preset.costBadge.isBlank()) preset.displayName
                else "${preset.displayName}, ${if (preset.allowsKeyless) "Keyless free" else preset.costBadge}"
            Surface(
                onClick = { selectedPreset = preset },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.accentMuted else colors.card,
                border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = a11yLabel },
            ) {
                Row(
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = preset.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.foreground else colors.secondaryForeground,
                    )
                    if (preset.costBadge.isNotBlank()) {
                        val isFreeBadge = preset.allowsKeyless || preset.costBadge.contains("Free", ignoreCase = true)
                        Text(
                            text = if (preset.allowsKeyless) "KEYLESS" else preset.costBadge,
                            fontSize = 9.sp,
                            color =
                                if (preset.allowsKeyless) colors.success
                                else if (isFreeBadge) colors.accent else colors.mutedForeground,
                        )
                    }
                }
            }
        }
    }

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

    ProviderConfigForm(
        preset = selectedPreset,
        providers = providers,
        activeProviderId = activeProviderId,
        activeModelId = activeModelId,
        chipModelIds = sampleChips,
        apiKeyPlaceholder = "Optional for Kilo Gateway, Ollama & LM Studio",
        urlLabel = "Base URL",
        modelLabel = "Primary Model ID",
        modelFirst = false,
        showFreeChipBadge = true,
        onSelectExistingModel = { providerId, modelId -> coordinator.selectModel(providerId, modelId) },
        onApiKeyDraftChanged = { currentApiKeyDraft = it },
    ) { apiKeyDraft, baseUrlDraft, customModelDraft ->
        Button(
            onClick = { coordinator.upsertProvider(selectedPreset, apiKeyDraft, baseUrlDraft, customModelDraft) },
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            modifier = Modifier.weight(1f),
        ) {
            Text("Save & Activate", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        OutlinedButton(
            onClick = {
                coordinator.fetchLiveModelsForPreset(selectedPreset, apiKeyDraft, baseUrlDraft, customModelDraft)
            },
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, colors.border),
        ) {
            Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Fetch Live", fontSize = 12.sp)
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
                    text = "models.dev Directory (${catalogProviders.size} providers)",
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
                                        if (catProv.id.equals(selectedPreset.catalogId, ignoreCase = true))
                                            currentApiKeyDraft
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
                        val modelFree = m.isFree || ProviderUrlNormalizer.isFreeModelId(m.modelId)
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
                                if (modelFree && !m.displayName.contains("free", ignoreCase = true)) {
                                    Text(
                                        text = "FREE",
                                        fontSize = 9.sp,
                                        color = if (selected) colors.onAccent else colors.success,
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
