package dev.algospider.agent.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.algospider.agent.terminal.runtime.RunnableModuleTarget
import dev.algospider.agent.ui.theme.LocalAntigravityColors

/**
 * Shared module target picker dialog used by both [dev.algospider.agent.ui.workbench.TerminalWorkbench] and
 * [dev.algospider.agent.ui.workbench.CodeAndGitWorkbench].
 */
@Composable
fun RunModuleTargetDialog(
    title: String,
    targets: List<RunnableModuleTarget>,
    emptyMessage: String,
    showCommandLine: Boolean = true,
    onSelectTarget: (RunnableModuleTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text(title, color = colors.foreground) },
        text = {
            if (targets.isEmpty()) {
                Text(
                    text = emptyMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryForeground,
                )
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                ) {
                    targets.forEach { tgt ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.sidebarElevated,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = { onSelectTarget(tgt) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.PlayArrow,
                                    null,
                                    tint = colors.success,
                                    modifier = Modifier.size(16.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "${tgt.ecosystem.label} · ${tgt.title}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.foreground,
                                    )
                                    Text(
                                        if (showCommandLine) tgt.command else tgt.subtitle,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.secondaryForeground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
