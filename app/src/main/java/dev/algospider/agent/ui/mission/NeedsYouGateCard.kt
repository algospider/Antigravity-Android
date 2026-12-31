package dev.algospider.agent.ui.mission

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.kernel.ApprovalDecision
import dev.algospider.agent.kernel.NeedsYouGate
import dev.algospider.agent.kernel.confirmation.QuestionOption
import dev.algospider.agent.kernel.confirmation.QuestionSpec
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.ui.theme.LocalAntigravityColors

@Composable
internal fun InlineNeedsYouGateCard(gate: NeedsYouGate, remaining: Int, onResolve: (String, ApprovalDecision) -> Unit) {
    val colors = LocalAntigravityColors.current
    var replyDraft by remember(gate.gateId) { mutableStateOf("") }

    Surface(
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = colors.sidebarElevated,
        border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Outlined.NotificationsActive,
                        null,
                        tint = colors.warning,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text =
                            when (gate) {
                                is NeedsYouGate.ToolApproval ->
                                    listOfNotNull(
                                            "NEEDS YOU",
                                            gate.riskTierLabel,
                                            gate.mcpServerName?.let { "MCP:$it" },
                                            gate.summary,
                                        )
                                        .joinToString(" · ")
                                is NeedsYouGate.UserQuestion -> "AGENT QUESTION"
                                is NeedsYouGate.PlanApproval -> "APPROVE IMPLEMENTATION PLAN"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (remaining > 0) {
                    Text(
                        "+$remaining queued",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                    )
                }
            }

            when (gate) {
                is NeedsYouGate.ToolApproval -> {
                    val diffText = gate.diffPreview
                    if (!diffText.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.canvas,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                diffText.lines().take(10).forEach { line ->
                                    val c =
                                        when {
                                            line.startsWith("+") -> colors.success
                                            line.startsWith("-") -> colors.error
                                            else -> colors.secondaryForeground
                                        }
                                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = c)
                                }
                            }
                        }
                    } else {
                        Text(
                            gate.inputJson.take(180),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = colors.secondaryForeground,
                        )
                    }

                    if (gate.shellWarningFlags.isNotEmpty()) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            gate.shellWarningFlags.forEach { flag ->
                                val isCritical =
                                    flag.equals("Dangerous", ignoreCase = true) ||
                                        flag.equals("Opaque", ignoreCase = true)
                                val flagColor = if (isCritical) colors.error else colors.warning
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = flagColor.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, flagColor.copy(alpha = 0.45f)),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.WarningAmber,
                                            null,
                                            tint = flagColor,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text(
                                            "AST: $flag",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = flagColor,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.success.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveOnce) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Outlined.Check, null, tint = colors.success, modifier = Modifier.size(14.dp))
                                Text("Approve", style = MaterialTheme.typography.labelSmall, color = colors.success)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.accentMuted,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveForMission) },
                        ) {
                            Text(
                                "Always in Mission",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        if (gate.mcpServerName != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveMcpServer) },
                            ) {
                                Text(
                                    "Trust Server",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        } else if (gate.canSaveAlwaysRule) {
                            val saveRuleLabel =
                                gate.allowPrefixPreview?.takeIf { it.isNotBlank() }?.let { "Always & Save: $it" }
                                    ?: "Always & Save"
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.card,
                                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                onClick = { onResolve(gate.gateId, ApprovalDecision.ApproveAndSaveRule) },
                            ) {
                                Text(
                                    saveRuleLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.error.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.Deny()) },
                        ) {
                            Text(
                                "Deny",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                is NeedsYouGate.PlanApproval -> {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                    ) {
                        Text(
                            text = gate.planMarkdown.take(1800),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.foreground,
                            modifier = Modifier.padding(10.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.success.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, colors.success.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApprovePlan(ApprovalMode.AUTO_EDIT)) },
                        ) {
                            Text(
                                "Approve & Auto-Edit",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.success,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.accentMuted,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.ApprovePlan(ApprovalMode.DEFAULT)) },
                        ) {
                            Text(
                                "Approve (Confirm Edits)",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.error.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
                            onClick = { onResolve(gate.gateId, ApprovalDecision.Deny("Revise plan requested")) },
                        ) {
                            Text(
                                "Revise",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                is NeedsYouGate.UserQuestion -> {
                    val questions =
                        gate.questions.ifEmpty {
                            listOf(
                                QuestionSpec(
                                    question = gate.question,
                                    header = "Question",
                                    type = if (gate.options.isNotEmpty()) "choice" else "text",
                                    options = gate.options.map { QuestionOption(it, "") },
                                )
                            )
                        }
                    val singleFastMode = questions.size == 1 && !questions.first().multiSelect
                    var selectedByIndex by remember(gate.gateId) { mutableStateOf<Map<Int, List<String>>>(emptyMap()) }
                    var customByIndex by remember(gate.gateId) { mutableStateOf<Map<Int, String>>(emptyMap()) }

                    if (singleFastMode) {
                        val q = questions.first()
                        if (q.header.isNotBlank() && q.header != "Question") {
                            Text(
                                q.header.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                            )
                        }
                        Text(q.question, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                        if (q.options.isNotEmpty()) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                modifier =
                                    Modifier.fillMaxWidth().heightIn(max = 190.dp).verticalScroll(rememberScrollState()),
                            ) {
                                q.options.forEach { opt ->
                                    Surface(
                                        shape = RoundedCornerShape(7.dp),
                                        color = colors.card,
                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                                        onClick = { onResolve(gate.gateId, ApprovalDecision.Answer(opt.label)) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                            Text(
                                                opt.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.foreground,
                                            )
                                            if (opt.description.isNotBlank()) {
                                                Text(
                                                    opt.description,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.secondaryForeground,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (q.type == "yesno") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("Yes", "No").forEach { choice ->
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colors.card,
                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                        onClick = { onResolve(gate.gateId, ApprovalDecision.Answer(choice)) },
                                    ) {
                                        Text(
                                            choice,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.foreground,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = replyDraft,
                                onValueChange = { replyDraft = it },
                                placeholder = {
                                    Text(q.placeholder ?: "Custom reply…", style = MaterialTheme.typography.bodySmall)
                                },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = colors.accent,
                                onClick = {
                                    if (replyDraft.isNotBlank()) {
                                        onResolve(gate.gateId, ApprovalDecision.Answer(replyDraft))
                                        replyDraft = ""
                                    }
                                },
                            ) {
                                Text(
                                    "Reply",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onAccent,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier =
                                Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        ) {
                            questions.forEachIndexed { idx, q ->
                                val picked = selectedByIndex[idx].orEmpty()
                                val customText = customByIndex[idx].orEmpty()
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "${q.header} (${idx + 1}/${questions.size})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                        )
                                        if (q.multiSelect) {
                                            Text(
                                                "Multi-select",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.mutedForeground,
                                            )
                                        }
                                    }
                                    Text(
                                        q.question,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.foreground,
                                    )
                                    val opts =
                                        if (q.options.isEmpty() && q.type == "yesno") {
                                            listOf(QuestionOption("Yes", ""), QuestionOption("No", ""))
                                        } else {
                                            q.options
                                        }
                                    opts.forEach { opt ->
                                        val isSelected = opt.label in picked
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (isSelected) colors.accentMuted else colors.card,
                                            border =
                                                BorderStroke(1.dp, if (isSelected) colors.accent else colors.border),
                                            onClick = {
                                                val next =
                                                    if (q.multiSelect) {
                                                        if (isSelected) picked - opt.label else picked + opt.label
                                                    } else {
                                                        listOf(opt.label)
                                                    }
                                                selectedByIndex = selectedByIndex + (idx to next)
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    if (isSelected) Icons.Outlined.Check
                                                    else Icons.Outlined.RadioButtonUnchecked,
                                                    null,
                                                    tint = if (isSelected) colors.accent else colors.mutedForeground,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        opt.label,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.foreground,
                                                    )
                                                    if (opt.description.isNotBlank()) {
                                                        Text(
                                                            opt.description,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = colors.secondaryForeground,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (opts.isEmpty() || q.placeholder != null) {
                                        OutlinedTextField(
                                            value = customText,
                                            onValueChange = { customByIndex = customByIndex + (idx to it) },
                                            placeholder = {
                                                Text(
                                                    q.placeholder ?: "Custom answer…",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                        val formattedLines =
                            questions.mapIndexedNotNull { idx, q ->
                                val parts = selectedByIndex[idx].orEmpty()
                                val custom = customByIndex[idx].orEmpty().trim()
                                val combined =
                                    (parts + listOfNotNull(custom.takeIf { it.isNotBlank() })).joinToString(", ")
                                combined.takeIf { it.isNotBlank() }?.let { "${q.header}: $it" }
                            }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (formattedLines.isNotEmpty()) colors.accent else colors.card,
                                onClick = {
                                    if (formattedLines.isNotEmpty()) {
                                        onResolve(
                                            gate.gateId,
                                            ApprovalDecision.Answer(formattedLines.joinToString("\n")),
                                        )
                                    }
                                },
                            ) {
                                Text(
                                    "Submit (${formattedLines.size}/${questions.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color =
                                        if (formattedLines.isNotEmpty()) colors.onAccent else colors.mutedForeground,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
