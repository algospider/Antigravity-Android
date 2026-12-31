@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.AgentThinkingMode
import dev.algospider.agent.kernel.AutonomyPolicy
import dev.algospider.agent.kernel.DynamicAgentKernel
import dev.algospider.agent.kernel.ToolCapabilityGroup
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyRule
import dev.algospider.agent.llm.providers.ProviderSetting
import dev.algospider.agent.syntax.SyntaxCodeVisualTransformation
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PolicyAndToolsTab(
    mode: AgentMode,
    policy: AutonomyPolicy,
    approvalMode: ApprovalMode,
    enableLoopDetection: Boolean,
    enableNextSpeakerCheck: Boolean,
    thinking: AgentThinkingMode,
    enabledGroups: Set<ToolCapabilityGroup>,
    savedPolicies: List<PolicyRule>,
    providers: List<ProviderSetting>,
    useFastSummarizer: Boolean,
    fastProviderId: String,
    fastModelId: String,
    onSetFastSummarizer: (Boolean, String?, String?) -> Unit,
    onSelectMode: (AgentMode) -> Unit,
    onSelectPolicy: (AutonomyPolicy) -> Unit,
    onSelectApprovalMode: (ApprovalMode) -> Unit,
    onToggleLoopDetection: () -> Unit,
    onToggleNextSpeakerCheck: () -> Unit,
    onRemovePolicy: (String) -> Unit,
    onSelectThinking: (AgentThinkingMode) -> Unit,
    onToggleGroup: (ToolCapabilityGroup) -> Unit,
    initialRulesText: String = "",
    onSaveExecutionRules: (String) -> DynamicAgentKernel.ExecutionRulesSaveResult = {
        DynamicAgentKernel.ExecutionRulesSaveResult(ok = false, ruleCount = 0, filePath = "", error = "Not connected")
    },
    onTestCommandPolicy: (String, String?) -> DynamicAgentKernel.ExecutionRuleTestResult = { cmd, _ ->
        DynamicAgentKernel.ExecutionRuleTestResult(
            decision = "ASK_USER",
            reason = "Simulator unavailable",
            riskTier = "MEDIUM",
            matchedRules = emptyList(),
            semanticSummary = cmd,
            allowPrefixPreview = null,
            warningFlags = emptyList(),
        )
    },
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
                            ApprovalMode.YOLO -> "Autonomous"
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

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { onSetFastSummarizer(!useFastSummarizer, null, null) }
                        .defaultMinSize(minHeight = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Fast Compaction / Summarizer Model",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.foreground,
                    )
                    Text(
                        "Route history summarization to a lightweight/free model to protect primary context cache",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryForeground,
                    )
                }
                Switch(
                    checked = useFastSummarizer,
                    onCheckedChange = { checked -> onSetFastSummarizer(checked, null, null) },
                )
            }
            if (useFastSummarizer) {
                val fastChoices =
                    providers.filter { it.enabled }.flatMap { p -> p.models.take(4).map { m -> p to m } }.take(10)
                if (fastChoices.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        fastChoices.forEach { (p, m) ->
                            val isSelected = p.id.toString() == fastProviderId && m.modelId == fastModelId
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (isSelected) colors.accentMuted else colors.sidebarElevated,
                                border = BorderStroke(1.dp, if (isSelected) colors.accent else colors.border),
                                onClick = { onSetFastSummarizer(true, p.id.toString(), m.modelId) },
                            ) {
                                Text(
                                    text = m.modelId,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected) colors.accent else colors.foreground,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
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

    val scope = rememberCoroutineScope()
    var hasEditedRules by remember { mutableStateOf(false) }
    var rulesDraft by remember { mutableStateOf(initialRulesText) }
    var saveResult by remember { mutableStateOf<DynamicAgentKernel.ExecutionRulesSaveResult?>(null) }
    var testCommandInput by remember { mutableStateOf("git status && ./gradlew testDebugUnitTest") }
    var testResult by remember { mutableStateOf<DynamicAgentKernel.ExecutionRuleTestResult?>(null) }

    LaunchedEffect(initialRulesText) {
        if (!hasEditedRules && initialRulesText.isNotEmpty()) {
            rulesDraft = initialRulesText
        }
    }

    Text(
        "Native Execution Rules (.agent/rules/default.rules)",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Evaluated locally via tree-sitter-bash AST + Starlark prefix_rule(). Supports pattern alternatives, allow/prompt/forbidden decisions, and live verification.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )

            val presets =
                listOf(
                    "+ Allow Gradle" to
                        """
                        prefix_rule(
                            pattern = ["./gradlew", ["testDebugUnitTest", "assembleDebug", "ktfmtCheck"]],
                            decision = "allow",
                            justification = "Allow local Gradle verification tasks.",
                        )
                        """
                            .trimIndent(),
                    "+ Allow Git Read" to
                        """
                        prefix_rule(
                            pattern = ["git", ["status", "diff", "log", "show", "branch"]],
                            decision = "allow",
                            justification = "Read-only Git repository inspection.",
                        )
                        """
                            .trimIndent(),
                    "+ Prompt Git Push" to
                        """
                        prefix_rule(
                            pattern = ["git", "push"],
                            decision = "prompt",
                            justification = "Require confirmation before pushing commits.",
                        )
                        """
                            .trimIndent(),
                    "+ Forbid rm -rf" to
                        """
                        prefix_rule(
                            pattern = ["rm", ["-rf", "-fr"]],
                            decision = "forbidden",
                            justification = "Recursive force delete is forbidden by workspace rules.",
                        )
                        """
                            .trimIndent(),
                )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                presets.forEach { (label, snippet) ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.sidebarElevated,
                        border = BorderStroke(1.dp, colors.border),
                        onClick = {
                            val sep = if (rulesDraft.isBlank() || rulesDraft.endsWith("\n\n")) "" else "\n\n"
                            rulesDraft = rulesDraft.trimEnd() + sep + snippet + "\n"
                            hasEditedRules = true
                            saveResult = null
                        },
                    ) {
                        Box(
                            modifier =
                                Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.foreground)
                        }
                    }
                }
            }

            val starlarkSpec = remember {
                SyntaxLanguageRegistry.findById("starlark") ?: SyntaxLanguageRegistry.PlainText
            }
            val rulesVisual =
                remember(starlarkSpec.id, colors.isDark) { SyntaxCodeVisualTransformation(starlarkSpec, colors.isDark) }
            OutlinedTextField(
                value = rulesDraft,
                onValueChange = {
                    rulesDraft = it
                    hasEditedRules = true
                    saveResult = null
                },
                visualTransformation = rulesVisual,
                modifier = Modifier.fillMaxWidth(),
                minLines = 5,
                maxLines = 10,
                label = { Text("Starlark .rules policy") },
                textStyle =
                    MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = colors.foreground,
                    ),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.accentMuted,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                    onClick = {
                        val draft = rulesDraft
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { onSaveExecutionRules(draft) }
                            saveResult = res
                        }
                    },
                ) {
                    Row(
                        modifier =
                            Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Outlined.Save, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                        Text("Save Rules", style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.sidebarElevated,
                    border = BorderStroke(1.dp, colors.border),
                    onClick = {
                        rulesDraft = initialRulesText
                        hasEditedRules = false
                        saveResult = null
                    },
                ) {
                    Box(
                        modifier =
                            Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Reset", style = MaterialTheme.typography.labelMedium, color = colors.secondaryForeground)
                    }
                }
            }

            saveResult?.let { res ->
                val bannerColor = if (res.ok) colors.success else colors.error
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = bannerColor.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, bannerColor.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text =
                            if (res.ok) "Validated & saved ${res.ruleCount} rule(s) to default.rules"
                            else res.error ?: "Rule validation failed",
                        style = MaterialTheme.typography.bodySmall,
                        color = bannerColor,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            Text(
                "Command Policy Simulator (live draft)",
                style = MaterialTheme.typography.labelMedium,
                color = colors.foreground,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = testCommandInput,
                    onValueChange = { testCommandInput = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Command to simulate") },
                    textStyle =
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            color = colors.foreground,
                        ),
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.sidebarElevated,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                    onClick = {
                        val cmd = testCommandInput.trim()
                        if (cmd.isNotEmpty()) {
                            val draft = rulesDraft
                            scope.launch {
                                val eval = withContext(Dispatchers.IO) { onTestCommandPolicy(cmd, draft) }
                                testResult = eval
                            }
                        }
                    },
                ) {
                    Row(
                        modifier =
                            Modifier.defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Outlined.PlayArrow, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                        Text("Test Rule", style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    }
                }
            }

            testResult?.let { sim ->
                val decColor =
                    when (sim.decision) {
                        "ALLOW" -> colors.success
                        "DENY" -> colors.error
                        else -> colors.warning
                    }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.sidebar,
                    border = BorderStroke(1.dp, decColor.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Surface(shape = RoundedCornerShape(4.dp), color = decColor.copy(alpha = 0.16f)) {
                                Text(
                                    sim.decision,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = decColor,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                            Surface(shape = RoundedCornerShape(4.dp), color = colors.card) {
                                Text(
                                    "Risk: ${sim.riskTier}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.secondaryForeground,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                            sim.warningFlags.forEach { flag ->
                                Surface(shape = RoundedCornerShape(4.dp), color = colors.warning.copy(alpha = 0.14f)) {
                                    Text(
                                        "AST: $flag",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.warning,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                        if (sim.semanticSummary.isNotBlank()) {
                            Text(
                                "Semantic AST: ${sim.semanticSummary}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.link,
                            )
                        }
                        Text(sim.reason, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                        if (sim.matchedRules.isNotEmpty()) {
                            Text(
                                "Matched: ${sim.matchedRules.joinToString(" | ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.mutedForeground,
                            )
                        }
                        sim.allowPrefixPreview?.let { preview ->
                            Text(
                                "Saveable prefix: $preview",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.accent,
                            )
                        }
                    }
                }
            }
        }
    }
}
