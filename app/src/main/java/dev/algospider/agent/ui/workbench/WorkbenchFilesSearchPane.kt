package dev.algospider.agent.ui.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.SearchHit
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WorkbenchFilesSearchPane(
    workspacePath: String,
    workspaceFiles: List<File>,
    coordinator: StudioCoordinator,
    isDesktopLayout: Boolean,
    onOpenEditor: () -> Unit,
    onRequestNewFile: () -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val root = remember(workspacePath) { File(workspacePath) }
    var fileSearchQuery by remember(workspacePath) { mutableStateOf("") }
    var contentGrepMode by remember { mutableStateOf(false) }
    var grepRegex by remember { mutableStateOf(false) }

    val fuzzyMatches by
        produceState<List<File>?>(
            initialValue = null,
            workspacePath,
            fileSearchQuery,
            contentGrepMode,
            workspaceFiles,
        ) {
            value =
                if (fileSearchQuery.isBlank() || contentGrepMode) {
                    null
                } else {
                    withContext(Dispatchers.IO) {
                        WorkspaceDiscovery.fuzzySearchFiles(
                            rootDir = root,
                            query = fileSearchQuery.trim(),
                            respectIgnoreFiles = true,
                            maxResults = 60,
                        )
                    }
                }
        }

    val grepHits by
        produceState<List<SearchHit>?>(
            initialValue = null,
            workspacePath,
            fileSearchQuery,
            contentGrepMode,
            grepRegex,
            workspaceFiles,
        ) {
            value =
                if (fileSearchQuery.isBlank() || !contentGrepMode) {
                    null
                } else {
                    withContext(Dispatchers.IO) {
                        WorkspaceFiles.grepSearch(
                            workspaceRoot = root,
                            query = fileSearchQuery.trim(),
                            limit = 80,
                            isRegex = grepRegex,
                        )
                    }
                }
        }

    val displayedFiles = fuzzyMatches ?: workspaceFiles

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "files_header") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val countLabel =
                        when {
                            contentGrepMode && fileSearchQuery.isNotBlank() -> "${grepHits?.size ?: 0} grep hits"
                            fuzzyMatches != null -> "${fuzzyMatches!!.size} matched of ${workspaceFiles.size} files"
                            else -> "${workspaceFiles.size} workspace files"
                        }
                    Text(
                        text = countLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.mutedForeground,
                    )
                    Box(
                        modifier =
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clickable(onClick = onRequestNewFile),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(shape = RoundedCornerShape(999.dp), color = colors.sidebarElevated) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Outlined.Add, null, tint = colors.accent, modifier = Modifier.size(14.dp))
                                Text(
                                    "New File",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.foreground,
                                )
                            }
                        }
                    }
                }

                // Unified Obsidian Search Capsule
                Surface(shape = RoundedCornerShape(14.dp), color = colors.card, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Search,
                            contentDescription = null,
                            tint = colors.mutedForeground,
                            modifier = Modifier.size(17.dp),
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (fileSearchQuery.isEmpty()) {
                                Text(
                                    if (contentGrepMode) "Grep contents (ripgrep)…" else "Search files (nucleo)…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.placeholder,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = fileSearchQuery,
                                onValueChange = { fileSearchQuery = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.foreground),
                                cursorBrush = SolidColor(colors.accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (fileSearchQuery.isNotEmpty()) {
                            IconButton(onClick = { fileSearchQuery = "" }, modifier = Modifier.size(48.dp)) {
                                Icon(
                                    Icons.Outlined.Close,
                                    contentDescription = "Clear search",
                                    tint = colors.mutedForeground,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier =
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                                contentGrepMode = false
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (!contentGrepMode) colors.accent else colors.card,
                        ) {
                            Text(
                                "Fuzzy Files",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (!contentGrepMode) colors.onAccent else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                    Box(
                        modifier =
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                                contentGrepMode = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (contentGrepMode) colors.accent else colors.card,
                        ) {
                            Text(
                                "Grep Content",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (contentGrepMode) colors.onAccent else colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                    if (contentGrepMode) {
                        Box(
                            modifier =
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                                    grepRegex = !grepRegex
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (grepRegex) colors.accentMuted else colors.card,
                            ) {
                                Text(
                                    ".*",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (grepRegex) colors.accent else colors.secondaryForeground,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (contentGrepMode && fileSearchQuery.isNotBlank()) {
            val hits = grepHits.orEmpty()
            if (hits.isEmpty()) {
                item(key = "grep_empty") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.card,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "No content matches found for \"${fileSearchQuery.trim()}\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            } else {
                items(hits, key = { "${it.absolutePath}:${it.line}:${it.preview.hashCode()}" }) { hit ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.card,
                        onClick = {
                            val target = File(hit.absolutePath)
                            if (target.exists() && target.isFile) {
                                coordinator.openFileInEditor(target, switchView = false)
                                onOpenEditor()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                "${hit.file}:${hit.line}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                fontFamily = FontFamily.Monospace,
                                color = colors.link,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                hit.preview.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colors.foreground,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            items(displayedFiles, key = { it.absolutePath }) { file ->
                val rel = PathSafety.relativePath(root, file)
                val lang = remember(rel) { SyntaxLanguageRegistry.detectLanguage(rel) }
                val langDotColor =
                    when (lang.id.lowercase()) {
                        "kotlin",
                        "java" -> colors.accent
                        "rust",
                        "c",
                        "cpp" -> colors.warning
                        "typescript",
                        "javascript",
                        "html",
                        "astro",
                        "css" -> colors.link
                        "python",
                        "shell",
                        "bash" -> colors.success
                        else -> colors.secondaryForeground
                    }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.card,
                    onClick = {
                        coordinator.openFileInEditor(file, switchView = false)
                        onOpenEditor()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(modifier = Modifier.size(9.dp).clip(CircleShape).background(langDotColor))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                rel,
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${lang.displayName} · ${formatHumanFileSize(file.length())}",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.5.sp,
                                color = colors.mutedForeground,
                            )
                        }
                        Box(
                            modifier =
                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                                    coordinator.attachFile(file)
                                    if (!isDesktopLayout) coordinator.selectDestination(StudioDestination.MISSION)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(shape = RoundedCornerShape(999.dp), color = colors.accentMuted) {
                                Text(
                                    "@file",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.link,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatHumanFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(java.util.Locale.US, "%.1f MB", mb)
}
