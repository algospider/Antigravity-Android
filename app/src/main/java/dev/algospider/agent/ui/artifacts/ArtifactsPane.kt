package dev.algospider.agent.ui.artifacts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.kernel.ArtifactKind
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.ui.mission.MarkdownBlockRenderer
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.ui.theme.rememberCopyToClipboard

@Composable
fun ArtifactsPane(
    artifacts: List<ArtifactRecord>,
    selectedArtifact: ArtifactRecord?,
    onSelectArtifact: (ArtifactRecord) -> Unit,
    onExecutePlan: (ArtifactRecord) -> Unit,
    onRunCommandInTerminal: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalAntigravityColors.current
    val copyToClipboard = rememberCopyToClipboard()
    val current = selectedArtifact ?: artifacts.lastOrNull()

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        if (artifacts.isNotEmpty()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.sidebar)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                artifacts.reversed().forEach { item ->
                    val selected = item.id == current?.id
                    val accent =
                        when (item.kind) {
                            ArtifactKind.IMPLEMENTATION_PLAN -> colors.accent
                            ArtifactKind.ARCHITECTURE -> colors.link
                            ArtifactKind.WALKTHROUGH -> colors.success
                            ArtifactKind.REPORT -> colors.warning
                        }
                    Surface(
                        modifier = Modifier.clickable { onSelectArtifact(item) },
                        shape = RoundedCornerShape(8.dp),
                        color = if (selected) colors.secondary else colors.card,
                        border = BorderStroke(1.dp, if (selected) accent else colors.border),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Description,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) colors.foreground else colors.secondaryForeground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.border)
        }

        if (current == null) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.25f)),
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier =
                                Modifier.size(56.dp)
                                    .background(colors.accentMuted, androidx.compose.foundation.shape.CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = "No Mission Artifacts Yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.foreground,
                        )
                        Text(
                            text =
                                "Start a mission in Planning or Autonomous mode to produce Implementation Plans, Architecture Specs, and Walkthroughs here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                }
            }
        } else {
            val badgeColor =
                when (current.kind) {
                    ArtifactKind.IMPLEMENTATION_PLAN -> colors.accent
                    ArtifactKind.ARCHITECTURE -> colors.link
                    ArtifactKind.WALKTHROUGH -> colors.success
                    ArtifactKind.REPORT -> colors.warning
                }

            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = badgeColor.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.5f)),
                        ) {
                            Text(
                                text = current.kind.label.uppercase(),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                        Text(
                            text = current.title,
                            style = MaterialTheme.typography.headlineSmall,
                            color = colors.foreground,
                        )
                    }
                    IconButton(onClick = { copyToClipboard(current.markdown) }) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = "Copy Artifact Markdown",
                            tint = colors.secondaryForeground,
                        )
                    }
                }

                if (current.kind == ArtifactKind.IMPLEMENTATION_PLAN || current.kind == ArtifactKind.ARCHITECTURE) {
                    Button(
                        onClick = { onExecutePlan(current) },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Proceed / Execute Plan")
                    }
                }

                HorizontalDivider(color = colors.border)

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.border),
                ) {
                    MarkdownBlockRenderer(
                        markdown = current.markdown,
                        onRunInTerminal = onRunCommandInTerminal,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }
    }
}
