package dev.algospider.agent.ui.mission

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.syntax.highlightCodeToAnnotatedString
import dev.algospider.agent.ui.theme.AntigravityColors
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.ui.theme.rememberCopyToClipboard

private sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock

    data class Bullet(val prefix: String, val text: String) : MdBlock

    data class Blockquote(val text: String) : MdBlock

    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock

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
    val copyToClipboard = rememberCopyToClipboard()
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val semanticLabel =
        remember(markdown) {
            markdown.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(120).orEmpty().ifBlank { "Response" }
        }

    SelectionContainer(modifier = Modifier.semantics { contentDescription = semanticLabel }) {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> {
                        val size =
                            when (block.level) {
                                1 -> 18.sp
                                2 -> 15.5.sp
                                else -> 14.sp
                            }
                        Text(
                            text = formatInlineMarkdown(block.text, colors),
                            fontSize = size,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.foreground,
                            modifier = Modifier.padding(top = 2.dp),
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
                    is MdBlock.Blockquote -> {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.sidebarElevated,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                                Box(modifier = Modifier.width(3.dp).fillMaxHeight().background(colors.accent))
                                Text(
                                    text = formatInlineMarkdown(block.text, colors),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryForeground,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                    is MdBlock.Table -> {
                        val colWidths =
                            remember(block) {
                                block.headers.indices.map { colIdx ->
                                    val headerLen = block.headers[colIdx].length
                                    val maxRowLen =
                                        block.rows.maxOfOrNull { it.getOrNull(colIdx).orEmpty().length } ?: 0
                                    val chars = maxOf(headerLen, maxRowLen)
                                    (chars * 7.2f + 24f).dp.coerceIn(88.dp, 220.dp)
                                }
                            }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.canvas,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                Row(modifier = Modifier.background(colors.sidebarElevated)) {
                                    block.headers.forEachIndexed { colIdx, cell ->
                                        Text(
                                            text = formatInlineMarkdown(cell, colors),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.foreground,
                                            modifier =
                                                Modifier.width(colWidths[colIdx])
                                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                                HorizontalDivider(thickness = 1.dp, color = colors.border)
                                block.rows.forEachIndexed { idx, row ->
                                    if (idx > 0) {
                                        HorizontalDivider(thickness = 1.dp, color = colors.border.copy(alpha = 0.6f))
                                    }
                                    Row {
                                        for (colIdx in block.headers.indices) {
                                            val cell = row.getOrNull(colIdx).orEmpty()
                                            Text(
                                                text = formatInlineMarkdown(cell, colors),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.secondaryForeground,
                                                modifier =
                                                    Modifier.width(colWidths[colIdx])
                                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                }
                            }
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
                                val resolvedLang =
                                    remember(block.language) {
                                        SyntaxLanguageRegistry.detectLanguage(languageHint = block.language)
                                    }
                                val highlightedCode =
                                    remember(block.code, resolvedLang.id, colors.isDark) {
                                        highlightCodeToAnnotatedString(block.code, resolvedLang, colors.isDark)
                                    }
                                Row(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .background(colors.sidebarElevated)
                                            .padding(start = 10.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (block.language.isNotBlank()) resolvedLang.displayName else "code",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.mutedForeground,
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (
                                            onRunInTerminal != null &&
                                                block.language.lowercase() in setOf("sh", "bash", "zsh", "shell", "")
                                        ) {
                                            Box(
                                                modifier =
                                                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .clickable { onRunInTerminal(block.code) }
                                                        .padding(horizontal = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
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
                                        }
                                        Box(
                                            modifier =
                                                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable { copyToClipboard(block.code) }
                                                    .padding(horizontal = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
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
                                }
                                Text(
                                    text = highlightedCode,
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

private fun isTableRow(line: String): Boolean =
    line.startsWith("|") && line.endsWith("|") && line.count { it == '|' } >= 2

private fun isTableSeparator(line: String): Boolean =
    isTableRow(line) &&
        line.removePrefix("|").removeSuffix("|").split('|').all { cell ->
            val c = cell.trim()
            c.isNotEmpty() && c.all { ch -> ch == '-' || ch == ':' }
        }

private fun splitTableCells(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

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

        if (isTableRow(trimmed) && i + 1 < lines.size && isTableSeparator(lines[i + 1].trim())) {
            flushPara()
            val headers = splitTableCells(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && isTableRow(lines[i].trim())) {
                rows.add(splitTableCells(lines[i].trim()))
                i++
            }
            blocks.add(MdBlock.Table(headers, rows))
            continue
        }

        if (trimmed.startsWith(">")) {
            flushPara()
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quoteLines.add(lines[i].trim().removePrefix(">").trim())
                i++
            }
            blocks.add(MdBlock.Blockquote(quoteLines.joinToString("\n")))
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
            text.startsWith("~~", idx) -> {
                val end = text.indexOf("~~", idx + 2)
                if (end > idx) {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.mutedForeground)) {
                        append(text.substring(idx + 2, end))
                    }
                    idx = end + 2
                } else {
                    append("~~")
                    idx += 2
                }
            }
            text[idx] == '[' -> {
                val closeBracket = text.indexOf(']', idx + 1)
                if (closeBracket > idx && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 1) {
                        val label = text.substring(idx + 1, closeBracket)
                        withStyle(
                            SpanStyle(
                                color = colors.link,
                                textDecoration = TextDecoration.Underline,
                                fontWeight = FontWeight.Medium,
                            )
                        ) {
                            append(label)
                        }
                        idx = closeParen + 1
                        continue
                    }
                }
                append('[')
                idx++
            }
            text[idx] == '*' && (idx + 1 < text.length && text[idx + 1] != ' ' && text[idx + 1] != '*') -> {
                val end = text.indexOf('*', idx + 1)
                if (end > idx + 1 && !text.substring(idx + 1, end).contains('\n')) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = colors.foreground)) {
                        append(text.substring(idx + 1, end))
                    }
                    idx = end + 1
                } else {
                    append('*')
                    idx++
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
