package dev.cody.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import uniffi.cody_core.HighlightSpan
import uniffi.cody_core.TokenKind

/** Dark editor palette with one clearly distinct color per token kind. */
internal object SyntaxColors {
    val keyword = Color(0xFFC586C0)
    val string = Color(0xFFCE9178)
    val comment = Color(0xFF6A9955)
    val number = Color(0xFFB5CEA8)
    val function = Color(0xFFDCDCAA)
    val type = Color(0xFF4EC9B0)
    val operator = Color(0xFFD4D4D4)
    val punctuation = Color(0xFF9A9A9A)
    val plain = Color(0xFFD4D4D4)

    fun forKind(kind: TokenKind): Color = when (kind) {
        TokenKind.KEYWORD -> keyword
        TokenKind.STRING -> string
        TokenKind.COMMENT -> comment
        TokenKind.NUMBER -> number
        TokenKind.FUNCTION -> function
        TokenKind.TYPE -> type
        TokenKind.OPERATOR -> operator
        TokenKind.PUNCTUATION -> punctuation
        TokenKind.PLAIN -> plain
    }
}

/**
 * Colors the editor text without changing it. Every span is an absolute UTF-16
 * range from the Rust buffer, so the identity offset mapping is exact.
 */
internal class SyntaxHighlightTransformation(
    private val spans: List<HighlightSpan>,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (spans.isEmpty()) {
            return TransformedText(text, OffsetMapping.Identity)
        }

        val builder = AnnotatedString.Builder(text)
        for (span in spans) {
            val start = span.start.toTextOffset(text.length)
            val end = span.end.toTextOffset(text.length)
            if (start < end) {
                builder.addStyle(SpanStyle(color = SyntaxColors.forKind(span.kind)), start, end)
            }
        }
        return TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }

    private fun ULong.toTextOffset(max: Int): Int {
        return if (this > max.toULong()) max else toInt()
    }
}
