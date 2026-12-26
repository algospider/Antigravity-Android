package dev.antigravity.mobile.ui.mission

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antigravity.mobile.ui.theme.AntigravityColors
import dev.antigravity.mobile.ui.theme.LocalAntigravityColors

private sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock

    data class Bullet(val prefix: String, val text: String) : MdBlock

    data class Paragraph(val text: String) : MdBlock

    data class CodeFence(val language: String, val code: String) : MdBlock

    data object Divider : MdBlock
}

@Composable
fun MarkdownBlockRenderer(
    markdown: String,
    modifier: Modifier = Modifier,
    onRunInTerminal: ((String) -> Unit)? = null,
) {
    val colors = LocalAntigravityColors.current
    val clipboard = LocalClipboardManager.current
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }

    SelectionContainer {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> {
                        val size =
                            when (block.level) {
                                1 -> 18.sp
                                2 -> 16.sp
                                else -> 14.sp
                            }
                        Text(
                            text = formatInlineMarkdown(block.text, colors),
                            fontSize = size,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.foreground,
                        )
                    }
                    is MdBlock.Bullet -> {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = block.prefix,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.accent,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = formatInlineMarkdown(block.text, colors),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.foreground,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    is MdBlock.Paragraph -> {
                        Text(
                            text = formatInlineMarkdown(block.text, colors),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.foreground,
                        )
                    }
                    is MdBlock.CodeFence -> {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.canvas,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column {
                                Row(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .background(colors.sidebarElevated)
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = block.language.ifBlank { "code" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.mutedForeground,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        if (
                                            onRunInTerminal != null &&
                                                block.language.lowercase() in setOf("sh", "bash", "zsh", "shell", "")
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                                modifier = Modifier.clickable { onRunInTerminal(block.code) },
                                            ) {
                                                Icon(
                                                    Icons.Outlined.Terminal,
                                                    null,
                                                    tint = colors.success,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Text(
                                                    "Run",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.success,
                                                )
                                            }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            modifier =
                                                Modifier.clickable { clipboard.setText(AnnotatedString(block.code)) },
                                        ) {
                                            Icon(
                                                Icons.Outlined.ContentCopy,
                                                null,
                                                tint = colors.secondaryForeground,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(
                                                "Copy",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.secondaryForeground,
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = block.code,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = colors.foreground,
                                    modifier =
                                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(10.dp),
                                )
                            }
                        }
                    }
                    MdBlock.Divider -> HorizontalDivider(thickness = 1.dp, color = colors.border)
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val lines = raw.lines()
    val blocks = mutableListOf<MdBlock>()
    var i = 0
    val paraBuf = StringBuilder()

    fun flushPara() {
        val text = paraBuf.toString().trim()
        if (text.isNotEmpty()) blocks.add(MdBlock.Paragraph(text))
        paraBuf.clear()
    }

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        if (trimmed.startsWith("```")) {
            flushPara()
            val lang = trimmed.removePrefix("```").trim()
            val codeBuf = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                codeBuf.append(lines[i])
                i++
            }
            blocks.add(MdBlock.CodeFence(lang, codeBuf.toString()))
            i++
            continue
        }

        if (trimmed.isEmpty()) {
            flushPara()
            i++
            continue
        }

        if (trimmed == "---" || trimmed == "***") {
            flushPara()
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        if (trimmed.startsWith("#")) {
            flushPara()
            val level = trimmed.takeWhile { it == '#' }.length.coerceIn(1, 4)
            blocks.add(MdBlock.Heading(level, trimmed.drop(level).trim()))
            i++
            continue
        }

        val numMatch = Regex("""^(\d+\.)\s+(.*)$""").find(trimmed)
        if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
            flushPara()
            blocks.add(MdBlock.Bullet("•", trimmed.drop(2).trim()))
            i++
            continue
        } else if (numMatch != null) {
            flushPara()
            blocks.add(MdBlock.Bullet(numMatch.groupValues[1], numMatch.groupValues[2].trim()))
            i++
            continue
        }

        if (paraBuf.isNotEmpty()) paraBuf.append(' ')
        paraBuf.append(trimmed)
        i++
    }
    flushPara()
    return blocks
}

private fun formatInlineMarkdown(text: String, colors: AntigravityColors) = buildAnnotatedString {
    var idx = 0
    while (idx < text.length) {
        when {
            text.startsWith("**", idx) -> {
                val end = text.indexOf("**", idx + 2)
                if (end > idx) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.foreground)) {
                        append(text.substring(idx + 2, end))
                    }
                    idx = end + 2
                } else {
                    append("**")
                    idx += 2
                }
            }
            text[idx] == '`' -> {
                val end = text.indexOf('`', idx + 1)
                if (end > idx) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            color = colors.codeForeground,
                            background = colors.secondary,
                        )
                    ) {
                        append(" ${text.substring(idx + 1, end)} ")
                    }
                    idx = end + 1
                } else {
                    append('`')
                    idx++
                }
            }
            else -> {
                append(text[idx])
                idx++
            }
        }
    }
}
