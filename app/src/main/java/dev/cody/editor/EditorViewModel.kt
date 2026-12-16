package dev.cody.editor

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.cody_core.EditorBuffer
import uniffi.cody_core.EditorException
import uniffi.cody_core.HighlightSpan
import kotlin.math.min

/**
 * Owns the Rust [EditorBuffer] and mirrors its current snapshot into Compose
 * state. Every text mutation goes through the Rust core.
 *
 * Syntax spans are requested for a bounded line window around the cursor.
 * Legacy `BasicTextField` with `VisualTransformation` does not expose its
 * scroll offset, so this window is intentionally larger than a phone viewport;
 * it keeps the visible text highlighted while avoiding whole-file queries.
 */
class EditorViewModel(application: Application) : AndroidViewModel(application) {
    private val resolver: ContentResolver = application.contentResolver
    private var buffer: EditorBuffer = EditorBuffer()
    private var version: Long = 0L
    private var cursorLine: Int = 0
    private var highlightStart: Int = -1
    private var highlightEnd: Int = -1

    var fieldValue by mutableStateOf(TextFieldValue(""))
        private set
    var fileName by mutableStateOf(DEFAULT_FILE_NAME)
        private set
    var languageName by mutableStateOf("Plain Text")
        private set
    var status by mutableStateOf("Ready")
        private set
    var lineCount by mutableStateOf(1)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set
    var isDirty by mutableStateOf(false)
        private set
    var highlightSpans by mutableStateOf<List<HighlightSpan>>(emptyList())
        private set

    fun onValueChange(newValue: TextFieldValue) {
        val oldText = fieldValue.text
        if (newValue.text == oldText) {
            // Selection or IME composition changed; the buffer text did not.
            fieldValue = newValue
            return
        }

        val edit = computeTextEdit(oldText, newValue.text)
        try {
            if (edit.end > edit.start) {
                buffer.delete(edit.start.toULong(), edit.end.toULong())
            }
            if (edit.inserted.isNotEmpty()) {
                buffer.insert(edit.start.toULong(), edit.inserted)
            }

            val actualText = buffer.text()
            fieldValue = if (actualText == newValue.text) {
                newValue
            } else {
                TextFieldValue(
                    text = actualText,
                    selection = clampSelection(newValue.selection, actualText.length),
                )
            }
            version++
            refreshBufferState(dirty = true)
        } catch (error: EditorException) {
            status = "Edit failed: ${error.readableMessage()}"
            syncEditorFromBuffer(dirty = true)
        }
    }

    fun undo() {
        runHistoryOperation(actionName = "Undo") { buffer.undo() }
    }

    fun redo() {
        runHistoryOperation(actionName = "Redo") { buffer.redo() }
    }

    fun openDocument(uri: Uri) {
        viewModelScope.launch {
            status = "Opening…"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = resolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?: error("The selected file could not be read.")
                    val name = resolver.displayName(uri) ?: DEFAULT_FILE_NAME
                    val loadedBuffer = EditorBuffer.fromText(text)
                    val language = loadedBuffer.setLanguageFromPath(name)
                    OpenedDocument(loadedBuffer, text, name, language)
                }
            }

            result.onSuccess { document ->
                buffer = document.buffer
                fieldValue = TextFieldValue(
                    text = document.text,
                    selection = TextRange(0),
                )
                fileName = document.name
                languageName = document.language
                cursorLine = 0
                highlightStart = -1
                highlightEnd = -1
                version++
                refreshBufferState(dirty = false)
                status = "Opened ${document.name}"
            }.onFailure { error ->
                status = "Open failed: ${error.readableMessage()}"
            }
        }
    }

    fun saveDocument(uri: Uri) {
        val bufferToSave = buffer
        val savedVersion = version

        viewModelScope.launch {
            status = "Saving…"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = bufferToSave.text()
                    resolver.openOutputStream(uri, "wt")
                        ?.bufferedWriter(Charsets.UTF_8)
                        ?.use { it.write(text) }
                        ?: error("The selected file could not be written.")
                    resolver.displayName(uri) ?: fileName
                }
            }

            result.onSuccess { savedName ->
                if (buffer === bufferToSave) {
                    val newLanguage = runCatching {
                        buffer.setLanguageFromPath(savedName)
                    }.getOrElse { languageName }
                    if (newLanguage != languageName) {
                        languageName = newLanguage
                        highlightStart = -1
                        highlightEnd = -1
                    }
                }
                if (version == savedVersion) {
                    fileName = savedName
                    isDirty = false
                }
                refreshHighlights(force = true)
                status = "Saved $savedName"
            }.onFailure { error ->
                status = "Save failed: ${error.readableMessage()}"
            }
        }
    }

    private fun runHistoryOperation(actionName: String, operation: () -> Boolean) {
        try {
            if (operation()) {
                version++
                syncEditorFromBuffer(dirty = true)
            }
        } catch (error: EditorException) {
            status = "$actionName failed: ${error.readableMessage()}"
        }
    }

    private fun syncEditorFromBuffer(dirty: Boolean) {
        try {
            val text = buffer.text()
            fieldValue = TextFieldValue(
                text = text,
                selection = clampSelection(fieldValue.selection, text.length),
            )
            refreshBufferState(dirty = dirty)
        } catch (error: EditorException) {
            status = "Buffer read failed: ${error.readableMessage()}"
        }
    }

    private fun refreshBufferState(dirty: Boolean) {
        lineCount = buffer.lineCount().toInt().coerceAtLeast(1)
        canUndo = buffer.canUndo()
        canRedo = buffer.canRedo()
        isDirty = dirty
        refreshHighlights(force = true)
    }

    /**
     * Called by the editor after text layout with the cursor's visible line.
     * This avoids scanning the complete document on every keystroke.
     */
    fun updateCursorLine(line: Int) {
        val clamped = line.coerceAtLeast(0)
        if (clamped == cursorLine) {
            return
        }
        cursorLine = clamped
        updateHighlightWindow(clamped, force = false)
    }

    private fun refreshHighlights(force: Boolean) {
        updateHighlightWindow(cursorLine, force)
    }

    private fun updateHighlightWindow(cursorLine: Int, force: Boolean) {
        val start = (cursorLine - HIGHLIGHT_WINDOW_LINES).coerceAtLeast(0)
        val end = (cursorLine + HIGHLIGHT_WINDOW_LINES).coerceAtMost(lineCount - 1)
        if (!force && start == highlightStart && end == highlightEnd) {
            return
        }
        highlightStart = start
        highlightEnd = end

        highlightSpans = try {
            buffer.highlights(start.toULong(), end.toULong())
        } catch (error: EditorException) {
            status = "Highlight failed: ${error.readableMessage()}"
            emptyList()
        }
    }

    private fun clampSelection(selection: TextRange, textLength: Int): TextRange {
        val start = min(selection.start, textLength).coerceAtLeast(0)
        val end = min(selection.end, textLength).coerceAtLeast(0)
        return if (start <= end) TextRange(start, end) else TextRange(end, start)
    }

    private fun ContentResolver.displayName(uri: Uri): String? {
        return query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) {
                return@use null
            }
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (column < 0) {
                return@use null
            }
            cursor.getString(column)?.takeIf { it.isNotBlank() }
        }
    }

    private fun Throwable.readableMessage(): String {
        return when (this) {
            is EditorException.Io -> reason
            is EditorException.Parse -> reason
            is EditorException.OutOfBounds -> "Index $index is out of bounds (length $len)"
            is EditorException.InvalidRange -> "Invalid range: start $start is greater than end $end"
            is EditorException.Poisoned -> "Editor buffer is unavailable after an internal error"
            else -> message?.takeIf { it.isNotBlank() }
                ?: this::class.simpleName
                ?: "unknown error"
        }
    }

    private data class OpenedDocument(
        val buffer: EditorBuffer,
        val text: String,
        val name: String,
        val language: String,
    )

    companion object {
        const val DEFAULT_FILE_NAME = "untitled.txt"
        private const val HIGHLIGHT_WINDOW_LINES = 150
    }
}
