package dev.cody.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class TextEditTest {
    @Test
    fun asciiInsertAtEnd() {
        assertEquals(
            TextEdit(start = 5, end = 5, inserted = "!"),
            computeTextEdit("hello", "hello!"),
        )
    }

    @Test
    fun asciiDeleteRange() {
        assertEquals(
            TextEdit(start = 5, end = 11, inserted = ""),
            computeTextEdit("hello world", "hello"),
        )
    }

    @Test
    fun asciiReplaceSelection() {
        assertEquals(
            TextEdit(start = 1, end = 2, inserted = "X"),
            computeTextEdit("abc", "aXc"),
        )
    }

    @Test
    fun multilinePaste() {
        val edit = computeTextEdit("ab", "a\nline\nb")
        assertEquals(TextEdit(start = 1, end = 1, inserted = "\nline\n"), edit)
        assertApplied("ab", "a\nline\nb")
    }

    @Test
    fun replacingEmojiNeverSplitsSurrogatePairs() {
        assertApplied("a😀b", "a😁b")
        assertApplied("😀", "😁")
        assertApplied("😀😀", "😀")
    }

    @Test
    fun insertingAroundEmojiUsesScalarIndices() {
        assertEquals(
            TextEdit(start = 1, end = 1, inserted = "😀"),
            computeTextEdit("ab", "a😀b"),
        )
        assertEquals(
            TextEdit(start = 1, end = 1, inserted = "😀"),
            computeTextEdit("😀", "😀😀"),
        )
        assertApplied("a😀b", "aX😀b")
        assertApplied("a😀b", "a😀bX")
    }

    @Test
    fun deletingEmojiUsesScalarIndices() {
        assertEquals(
            TextEdit(start = 1, end = 2, inserted = ""),
            computeTextEdit("a😀b", "ab"),
        )
        assertEquals(
            TextEdit(start = 2, end = 3, inserted = ""),
            computeTextEdit("a😀b", "a😀"),
        )
        assertApplied("😀a", "a")
    }

    private fun assertApplied(oldText: String, newText: String) {
        val edit = computeTextEdit(oldText, newText)
        val startUtf16 = oldText.offsetByCodePoints(0, edit.start)
        val endUtf16 = oldText.offsetByCodePoints(0, edit.end)
        val applied = oldText.substring(0, startUtf16) + edit.inserted + oldText.substring(endUtf16)
        assertEquals(newText, applied)
    }
}
