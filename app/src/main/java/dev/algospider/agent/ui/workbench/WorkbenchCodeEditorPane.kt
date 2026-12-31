package dev.algospider.agent.ui.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.CodeEditorBuffer
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.syntax.SyntaxCodeVisualTransformation
import dev.algospider.agent.syntax.SyntaxHighlighter
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.syntax.SyntaxLanguageSpec
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import java.io.File

@Composable
internal fun WorkbenchCodeEditorPane(
    editorBuffer: CodeEditorBuffer?,
    coordinator: StudioCoordinator,
    isDesktopLayout: Boolean,
) {
    val colors = LocalAntigravityColors.current
    if (editorBuffer == null) {
        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                "Select a file from Files to inspect or edit with multi-language syntax highlighting",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedForeground,
            )
        }
        return
    }

    val detectedLanguage =
        remember(editorBuffer.relativePath) { SyntaxLanguageRegistry.detectLanguage(editorBuffer.relativePath) }
    var overrideLanguage by remember(editorBuffer.absolutePath) { mutableStateOf<SyntaxLanguageSpec?>(null) }
    val activeLanguage = overrideLanguage ?: detectedLanguage
    var showLanguagePicker by remember { mutableStateOf(false) }

    val lineCount = remember(editorBuffer.draftText) { editorBuffer.draftText.lines().size.coerceAtLeast(1) }
    val visualTransformation =
        remember(activeLanguage.id, colors.isDark) {
            SyntaxCodeVisualTransformation(language = activeLanguage, isDarkTheme = colors.isDark)
        }
    val highlightSummary =
        remember(editorBuffer.draftText, activeLanguage.id) {
            SyntaxHighlighter.highlight(editorBuffer.draftText, activeLanguage)
        }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier =
                Modifier.fillMaxWidth().background(colors.sidebarElevated).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = editorBuffer.relativePath + if (editorBuffer.isDirty) " *" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (editorBuffer.isDirty) colors.warning else colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = colors.accentMuted,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)),
                    onClick = { showLanguagePicker = true },
                ) {
                    Row(
                        modifier =
                            Modifier.defaultMinSize(minHeight = 36.dp).padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Outlined.Code, null, tint = colors.accent, modifier = Modifier.size(12.dp))
                        Text(
                            activeLanguage.displayName,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (editorBuffer.isDirty) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.secondary,
                        onClick = { coordinator.discardEditorChanges() },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.Undo,
                                null,
                                tint = colors.secondaryForeground,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                "Revert",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.secondaryForeground,
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = colors.success.copy(alpha = 0.2f),
                        border = BorderStroke(1.dp, colors.success.copy(alpha = 0.55f)),
                        onClick = { coordinator.saveEditorBuffer() },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Outlined.Save, null, tint = colors.success, modifier = Modifier.size(13.dp))
                            Text("Save", style = MaterialTheme.typography.labelSmall, color = colors.success)
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.success.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, colors.success.copy(alpha = 0.45f)),
                    onClick = { coordinator.runActiveEditorFile(isDesktopLayout) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.PlayArrow,
                            "Run file",
                            tint = colors.success,
                            modifier = Modifier.size(13.dp),
                        )
                        Text("Run file", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.accentMuted,
                    onClick = {
                        coordinator.attachFile(File(editorBuffer.absolutePath))
                        if (!isDesktopLayout) coordinator.selectDestination(StudioDestination.MISSION)
                    },
                ) {
                    Text(
                        "Ask @file",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.accent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.border)

        val vScroll = rememberScrollState()
        val hScroll = rememberScrollState()
        Row(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(vScroll).padding(vertical = 8.dp)) {
            Column(
                modifier = Modifier.background(colors.sidebar).padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.End,
            ) {
                for (n in 1..lineCount) {
                    Text(
                        text = n.toString(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 18.sp,
                        color = colors.placeholder,
                    )
                }
            }
            Box(modifier = Modifier.weight(1f).horizontalScroll(hScroll).padding(horizontal = 10.dp)) {
                BasicTextField(
                    value = editorBuffer.draftText,
                    onValueChange = { coordinator.updateEditorText(it) },
                    visualTransformation = visualTransformation,
                    textStyle =
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.foreground,
                        ),
                    cursorBrush = SolidColor(colors.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.border)
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text =
                    "$lineCount lines · ${editorBuffer.draftText.length} chars" +
                        if (highlightSummary.truncated) " (highlight truncated for speed)" else "",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.mutedForeground,
            )
            Text(
                text = "Monarch · ${activeLanguage.id}",
                style = MaterialTheme.typography.labelSmall,
                color = colors.secondaryForeground,
            )
        }
    }

    if (showLanguagePicker) {
        var filterQuery by remember { mutableStateOf("") }
        val allLanguages = remember { SyntaxLanguageRegistry.allLanguages() }
        val filtered =
            remember(filterQuery) {
                val q = filterQuery.trim()
                if (q.isEmpty()) allLanguages
                else
                    allLanguages.filter {
                        it.displayName.contains(q, ignoreCase = true) ||
                            it.id.contains(q, ignoreCase = true) ||
                            it.extensions.any { ext -> ext.contains(q, ignoreCase = true) }
                    }
            }

        AlertDialog(
            onDismissRequest = { showLanguagePicker = false },
            containerColor = colors.card,
            title = { Text("Syntax Language (${allLanguages.size}+)", color = colors.foreground) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = filterQuery,
                        onValueChange = { filterQuery = it },
                        singleLine = true,
                        placeholder = { Text("Filter Kotlin, Rust, Python, SQL, TOML…") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        items(filtered, key = { it.id }) { spec ->
                            val selected = spec.id == activeLanguage.id
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .defaultMinSize(minHeight = 44.dp)
                                        .background(
                                            if (selected) colors.accentMuted else colors.card,
                                            RoundedCornerShape(6.dp),
                                        )
                                        .clickable {
                                            overrideLanguage = spec
                                            showLanguagePicker = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    spec.displayName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) colors.accent else colors.foreground,
                                )
                                Text(
                                    spec.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.mutedForeground,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        overrideLanguage = null
                        showLanguagePicker = false
                    }
                ) {
                    Text("Auto-detect")
                }
            },
            dismissButton = { TextButton(onClick = { showLanguagePicker = false }) { Text("Close") } },
        )
    }
}
