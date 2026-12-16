package dev.cody.editor

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.cody_core.HighlightSpan
import uniffi.cody_core.TokenKind

class SyntaxHighlightingTest {
    @Test
    fun appliesUtf16SpansWithoutChangingText() {
        val text = AnnotatedString("def café 😀():")
        val transformation = SyntaxHighlightTransformation(
            listOf(
                HighlightSpan(start = 0uL, end = 3uL, kind = TokenKind.KEYWORD),
                HighlightSpan(start = 9uL, end = 13uL, kind = TokenKind.STRING),
            ),
        )

        val transformed = transformation.filter(text)

        assertEquals(text.text, transformed.text.text)
        assertEquals(2, transformed.text.spanStyles.size)
        assertEquals(0, transformed.text.spanStyles[0].start)
        assertEquals(3, transformed.text.spanStyles[0].end)
        assertEquals(9, transformed.text.spanStyles[1].start)
        assertEquals(13, transformed.text.spanStyles[1].end)
    }

    @Test
    fun clampsSpansToTheEditorTextLength() {
        val transformation = SyntaxHighlightTransformation(
            listOf(HighlightSpan(start = 0uL, end = 999uL, kind = TokenKind.COMMENT)),
        )

        val transformed = transformation.filter(AnnotatedString("abc"))

        assertEquals(1, transformed.text.spanStyles.size)
        assertEquals(0, transformed.text.spanStyles[0].start)
        assertEquals(3, transformed.text.spanStyles[0].end)
    }
}
