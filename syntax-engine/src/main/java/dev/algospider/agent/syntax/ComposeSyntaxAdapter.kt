package dev.algospider.agent.syntax

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

data class SyntaxThemeColors(
    val plain: Color,
    val keyword: Color,
    val controlFlow: Color,
    val type: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val tag: Color,
    val attribute: Color,
    val function: Color,
    val operator: Color,
    val regexp: Color,
    val annotation: Color,
    val variable: Color,
    val delimiter: Color,
    val diffAdded: Color,
    val diffRemoved: Color,
    val diffHeader: Color,
) {
    fun styleFor(role: SyntaxTokenRole): SpanStyle? =
        when (role) {
            SyntaxTokenRole.PLAIN -> null
            SyntaxTokenRole.KEYWORD -> SpanStyle(color = keyword, fontWeight = FontWeight.Medium)
            SyntaxTokenRole.CONTROL_FLOW -> SpanStyle(color = controlFlow, fontWeight = FontWeight.Medium)
            SyntaxTokenRole.TYPE -> SpanStyle(color = type)
            SyntaxTokenRole.STRING -> SpanStyle(color = string)
            SyntaxTokenRole.NUMBER -> SpanStyle(color = number)
            SyntaxTokenRole.COMMENT -> SpanStyle(color = comment, fontStyle = FontStyle.Italic)
            SyntaxTokenRole.TAG -> SpanStyle(color = tag)
            SyntaxTokenRole.ATTRIBUTE -> SpanStyle(color = attribute)
            SyntaxTokenRole.FUNCTION -> SpanStyle(color = function)
            SyntaxTokenRole.OPERATOR -> SpanStyle(color = operator)
            SyntaxTokenRole.REGEXP -> SpanStyle(color = regexp)
            SyntaxTokenRole.ANNOTATION -> SpanStyle(color = annotation)
            SyntaxTokenRole.VARIABLE -> SpanStyle(color = variable)
            SyntaxTokenRole.DELIMITER -> SpanStyle(color = delimiter)
            SyntaxTokenRole.DIFF_ADDED -> SpanStyle(color = diffAdded)
            SyntaxTokenRole.DIFF_REMOVED -> SpanStyle(color = diffRemoved)
            SyntaxTokenRole.DIFF_HEADER -> SpanStyle(color = diffHeader, fontWeight = FontWeight.SemiBold)
        }
}

object AntigravitySyntaxThemes {
    /** VS Code Dark+ inspired high-contrast token palette tuned for #101010 canvas. */
    val Dark =
        SyntaxThemeColors(
            plain = Color(0xFFD4D4D4),
            keyword = Color(0xFF569CD6),
            controlFlow = Color(0xFFC586C0),
            type = Color(0xFF4EC9B0),
            string = Color(0xFFCE9178),
            number = Color(0xFFB5CEA8),
            comment = Color(0xFF6A9955),
            tag = Color(0xFF569CD6),
            attribute = Color(0xFF9CDCFE),
            function = Color(0xFFDCDCAA),
            operator = Color(0xFFD4D4D4),
            regexp = Color(0xFFD16969),
            annotation = Color(0xFFDCDCAA),
            variable = Color(0xFF9CDCFE),
            delimiter = Color(0xFF9A9A9A),
            diffAdded = Color(0xFF7AAE66),
            diffRemoved = Color(0xFFDE5555),
            diffHeader = Color(0xFF6A9FCB),
        )

    /** VS Code Light+ inspired accessible token palette tuned for #F8F9FA canvas. */
    val Light =
        SyntaxThemeColors(
            plain = Color(0xFF1F2328),
            keyword = Color(0xFF0000FF),
            controlFlow = Color(0xFFAF00DB),
            type = Color(0xFF267F99),
            string = Color(0xFFA31515),
            number = Color(0xFF098658),
            comment = Color(0xFF008000),
            tag = Color(0xFF800000),
            attribute = Color(0xFFE50000),
            function = Color(0xFF795E26),
            operator = Color(0xFF1F2328),
            regexp = Color(0xFF811F3F),
            annotation = Color(0xFF795E26),
            variable = Color(0xFF001080),
            delimiter = Color(0xFF57606A),
            diffAdded = Color(0xFF15803D),
            diffRemoved = Color(0xFFDC2626),
            diffHeader = Color(0xFF0066B8),
        )

    fun palette(isDark: Boolean): SyntaxThemeColors = if (isDark) Dark else Light
}

fun highlightCodeToAnnotatedString(code: String, language: SyntaxLanguageSpec, isDarkTheme: Boolean): AnnotatedString {
    val palette = AntigravitySyntaxThemes.palette(isDarkTheme)
    val doc = SyntaxHighlighter.highlight(code, language)
    if (doc.lines.isEmpty()) return AnnotatedString(code)

    val builder = AnnotatedString.Builder(code)
    var lineOffset = 0
    for (i in doc.lines.indices) {
        val line = doc.lines[i]
        for (span in line.spans) {
            val style = palette.styleFor(span.role) ?: continue
            val globalStart = (lineOffset + span.start).coerceIn(0, code.length)
            val globalEnd = (lineOffset + span.end).coerceIn(globalStart, code.length)
            if (globalEnd > globalStart) {
                builder.addStyle(style, globalStart, globalEnd)
            }
        }
        lineOffset += line.text.length + 1
        if (lineOffset > code.length) break
    }
    return builder.toAnnotatedString()
}

/**
 * Identity-offset [VisualTransformation] that attaches syntax highlighting spans inside editable Compose
 * `BasicTextField` / `OutlinedTextField` buffers without altering cursor or selection coordinates.
 */
class SyntaxCodeVisualTransformation(private val language: SyntaxLanguageSpec, private val isDarkTheme: Boolean) :
    VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val highlighted = highlightCodeToAnnotatedString(text.text, language, isDarkTheme)
        return TransformedText(highlighted, OffsetMapping.Identity)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyntaxCodeVisualTransformation) return false
        return language.id == other.language.id && isDarkTheme == other.isDarkTheme
    }

    override fun hashCode(): Int = 31 * language.id.hashCode() + isDarkTheme.hashCode()
}
