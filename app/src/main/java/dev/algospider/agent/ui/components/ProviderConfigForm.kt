@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.config.ProviderPreset
import dev.algospider.agent.llm.core.ProviderUrlNormalizer
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.ui.theme.LocalAntigravityColors

fun ProviderSetting?.apiKeyOrEmpty(): String =
    when (this) {
        is ProviderSetting.Google -> apiKey
        is ProviderSetting.Claude -> apiKey
        is ProviderSetting.OpenAI -> apiKey
        null -> ""
    }

fun ProviderSetting?.baseUrlOrEmpty(): String =
    when (this) {
        is ProviderSetting.Google -> baseUrl
        is ProviderSetting.Claude -> baseUrl
        is ProviderSetting.OpenAI -> baseUrl
        null -> ""
    }

/**
 * Shared provider credential, base URL, and quick model selector card used across Studio Settings and Onboarding Setup.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProviderConfigForm(
    preset: ProviderPreset,
    providers: List<ProviderSetting>,
    activeProviderId: String,
    activeModelId: String,
    chipModelIds: List<String>,
    apiKeyLabelDefault: String = "API Key",
    apiKeyPlaceholder: String? = null,
    urlLabel: String = "Base URL",
    modelLabel: String = "Primary Model ID",
    modelFirst: Boolean = false,
    showFreeChipBadge: Boolean = true,
    statusFooterText: String? = null,
    onSelectExistingModel: (providerId: String, modelId: String) -> Unit,
    onApiKeyDraftChanged: (String) -> Unit = {},
    actions: @Composable RowScope.(apiKey: String, baseUrl: String, modelId: String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val existingForPreset =
        remember(providers, preset) { providers.firstOrNull { it.name.equals(preset.displayName, ignoreCase = true) } }

    var apiKey by remember(preset) { mutableStateOf(existingForPreset.apiKeyOrEmpty()) }
    var baseUrl by
        remember(preset) { mutableStateOf(existingForPreset.baseUrlOrEmpty().ifBlank { preset.defaultBaseUrl }) }
    var modelId by
        remember(preset, activeProviderId, activeModelId) {
            val initialModel =
                if (
                    existingForPreset != null &&
                        existingForPreset.id.toString() == activeProviderId &&
                        activeModelId.isNotBlank()
                ) {
                    activeModelId
                } else {
                    existingForPreset?.models?.firstOrNull()?.modelId ?: preset.sampleModels.first()
                }
            mutableStateOf(initialModel)
        }

    LaunchedEffect(preset, apiKey) { onApiKeyDraftChanged(apiKey) }

    val fieldColors =
        OutlinedTextFieldDefaults.colors(
            focusedBorderColor = colors.accent,
            unfocusedBorderColor = colors.border,
            focusedTextColor = colors.foreground,
            unfocusedTextColor = colors.foreground,
        )

    @Composable
    fun ModelFieldAndChips() {
        OutlinedTextField(
            value = modelId,
            onValueChange = { modelId = it },
            label = { Text(modelLabel) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = fieldColors,
        )
        if (chipModelIds.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                chipModelIds.forEach { sampleId ->
                    val isPicked = modelId.trim().equals(sampleId, ignoreCase = true)
                    val isSampleFree = ProviderUrlNormalizer.isFreeModelId(sampleId) || preset.allowsKeyless
                    Surface(
                        modifier =
                            Modifier.clickable {
                                modelId = sampleId
                                if (existingForPreset != null && (preset.allowsKeyless || apiKey.isNotBlank())) {
                                    onSelectExistingModel(existingForPreset.id.toString(), sampleId)
                                }
                            },
                        shape = RoundedCornerShape(6.dp),
                        color = if (isPicked) colors.accentMuted else colors.secondary,
                        border = BorderStroke(1.dp, if (isPicked) colors.accent else colors.border),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = sampleId,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (isPicked) colors.accent else colors.secondaryForeground,
                            )
                            if (showFreeChipBadge && isSampleFree && !sampleId.contains("free", ignoreCase = true)) {
                                Text(text = "FREE", fontSize = 9.sp, color = colors.success)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    fun BaseUrlField() {
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text(urlLabel) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = fieldColors,
        )
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = apiKey,
                onValueChange = {
                    apiKey = it
                    onApiKeyDraftChanged(it)
                },
                label = {
                    Text(
                        if (preset.allowsKeyless) {
                            "API Key (optional, free without key)"
                        } else {
                            apiKeyLabelDefault
                        }
                    )
                },
                placeholder =
                    apiKeyPlaceholder?.let { ph ->
                        {
                            Text(
                                if (preset.allowsKeyless) {
                                    "Leave blank for free ${preset.displayName} models"
                                } else {
                                    ph
                                }
                            )
                        }
                    },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors,
            )

            if (modelFirst) {
                ModelFieldAndChips()
                BaseUrlField()
            } else {
                BaseUrlField()
                ModelFieldAndChips()
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions(apiKey, baseUrl, modelId)
            }

            if (!statusFooterText.isNullOrBlank()) {
                Text(statusFooterText, style = MaterialTheme.typography.bodySmall, color = colors.accent)
            }
        }
    }
}
