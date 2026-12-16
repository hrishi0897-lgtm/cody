package dev.cody.editor

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.cody_core.EditorBuffer
import uniffi.cody_core.EditorException
import uniffi.cody_core.HighlightSpan
import java.io.FileNotFoundException
import kotlin.math.min

data class PendingOpen(val uri: Uri, val name: String, val size: Long)

data class AlertMessage(val title: String, val message: String)

/**
 * Owns every open tab, one Rust [EditorBuffer] per tab, the file explorer, and
 * the saved session. The ViewModel survives screen rotation, so tab state,
 * cursors, and scroll positions are retained.
 */
class EditorViewModel(application: Application) : AndroidViewModel(application) {
    private val resolver: ContentResolver = application.contentResolver
    private val documentIo = DocumentIo(resolver)
    private val sessionStore = SessionStore(application)

    private val buffers = mutableMapOf<String, EditorBuffer>()
    private val verticalScrollStates = mutableMapOf<String, ScrollState>()
    private val horizontalScrollStates = mutableMapOf<String, ScrollState>()
    private val visibleRanges = mutableMapOf<String, IntRange>()
    private val highlightCache = mutableStateMapOf<String, List<HighlightSpan>>()

    private var folderRoot: DocumentFile? = null

    var tabs by mutableStateOf(TabList())
        private set
    var fieldValue by mutableStateOf(TextFieldValue(""))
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
    var isBusy by mutableStateOf(false)
        private set
    var pendingCloseUri by mutableStateOf<String?>(null)
        private set
    var pendingLargeOpen by mutableStateOf<PendingOpen?>(null)
        private set
    var alert by mutableStateOf<AlertMessage?>(null)
        private set

    var folderUri by mutableStateOf<String?>(null)
        private set
    var folderKey by mutableStateOf<String?>(null)
        private set
    var folderName by mutableStateOf<String?>(null)
        private set
    var expandedFolders by mutableStateOf<Set<String>>(emptySet())
        private set
    var loadingFolders by mutableStateOf<Set<String>>(emptySet())
        private set
    val folderChildren = mutableStateMapOf<String, List<ExplorerNode>>()

    val highlightSpans: List<HighlightSpan>
        get() = tabs.activeUri?.let { highlightCache[it] } ?: emptyList()

    init {
        restoreSession()
    }

    // ---------------------------------------------------------------- tabs

    fun selectTab(uri: String) {
        if (uri == tabs.activeUri || !tabs.contains(uri)) {
            return
        }
        saveCursor()
        tabs = tabs.activate(uri)
        loadActiveTab()
        persistSession()
    }

    fun requestClose(uri: String) {
        val tab = tabs.tabs.firstOrNull { it.uri == uri } ?: return
        if (tab.dirty) {
            pendingCloseUri = uri
        } else {
            closeTab(uri)
        }
    }

    fun discardPendingClose() {
        pendingCloseUri?.let { closeTab(it) }
    }

    fun cancelPendingClose() {
        pendingCloseUri = null
    }

    fun onValueChange(newValue: TextFieldValue) {
        val uri = tabs.activeUri ?: return
        val buffer = buffers[uri] ?: return
        val oldText = fieldValue.text

        if (newValue.text == oldText) {
            fieldValue = newValue
            tabs = tabs.setCursor(uri, newValue.selection.start)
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
            tabs = tabs.setCursor(uri, fieldValue.selection.start).setDirty(uri, true)
            refreshActiveState()
        } catch (error: EditorException) {
            status = "Edit failed: ${error.readableMessage()}"
            syncActiveFromBuffer()
        }
    }

    fun undo() {
        runHistory("Undo") { it.undo() }
    }

    fun redo() {
        runHistory("Redo") { it.redo() }
    }

    private fun runHistory(label: String, operation: (EditorBuffer) -> Boolean) {
        val uri = tabs.activeUri ?: return
        val buffer = buffers[uri] ?: return
        try {
            if (operation(buffer)) {
                syncActiveFromBuffer()
                tabs = tabs.setDirty(uri, true)
            }
        } catch (error: EditorException) {
            status = "$label failed: ${error.readableMessage()}"
        }
    }

    private fun closeTab(uri: String) {
        val name = tabs.tabs.firstOrNull { it.uri == uri }?.name ?: "tab"
        val wasActive = tabs.activeUri == uri
        buffers.remove(uri)
        verticalScrollStates.remove(uri)
        horizontalScrollStates.remove(uri)
        visibleRanges.remove(uri)
        highlightCache.remove(uri)
        tabs = tabs.close(uri)
        pendingCloseUri = null
        if (wasActive) {
            loadActiveTab()
        }
        status = "Closed $name"
        persistSession()
    }

    private fun saveCursor() {
        val uri = tabs.activeUri ?: return
        tabs = tabs.setCursor(uri, fieldValue.selection.start)
    }

    private fun loadActiveTab() {
        val uri = tabs.activeUri
        val tab = tabs.active
        val buffer = uri?.let { buffers[it] }
        if (uri == null || tab == null || buffer == null) {
            fieldValue = TextFieldValue("")
            languageName = "Plain Text"
            lineCount = 1
            canUndo = false
            canRedo = false
            return
        }

        val text = bufferValue("") { buffer.text() }
        val cursor = tab.cursor.coerceIn(0, text.length)
        fieldValue = TextFieldValue(text, TextRange(cursor))
        languageName = bufferValue("Plain Text") { buffer.languageName() }
        lineCount = bufferValue(1) { buffer.lineCount().toInt().coerceAtLeast(1) }
        canUndo = bufferValue(false) { buffer.canUndo() }
        canRedo = bufferValue(false) { buffer.canRedo() }
        refreshActiveHighlights()
    }

    private fun syncActiveFromBuffer() {
        val uri = tabs.activeUri ?: return
        val buffer = buffers[uri] ?: return
        val text = bufferValue("") { buffer.text() }
        fieldValue = TextFieldValue(text, clampSelection(fieldValue.selection, text.length))
        refreshActiveState()
    }

    private fun refreshActiveState() {
        val uri = tabs.activeUri ?: return
        val buffer = buffers[uri] ?: return
        lineCount = bufferValue(1) { buffer.lineCount().toInt().coerceAtLeast(1) }
        canUndo = bufferValue(false) { buffer.canUndo() }
        canRedo = bufferValue(false) { buffer.canRedo() }
        refreshActiveHighlights()
    }

    // ---------------------------------------------------------- open / save

    fun openFile(uri: Uri, nameHint: String? = null) {
        val key = uri.toString()
        if (tabs.contains(key)) {
            selectTab(key)
            status = "Switched to ${tabs.active?.name ?: key}"
            return
        }

        viewModelScope.launch {
            status = "Opening…"
            val metadata = try {
                withContext(Dispatchers.IO) { documentIo.metadata(uri, nameHint) }
            } catch (error: Exception) {
                showOpenFailure(error)
                return@launch
            }

            if (metadata.size > DocumentIo.LARGE_FILE_BYTES) {
                pendingLargeOpen = PendingOpen(uri, metadata.name, metadata.size)
                status = "Large file: ${metadata.name}"
                return@launch
            }
            performOpen(uri, metadata.name)
        }
    }

    fun confirmLargeOpen() {
        val pending = pendingLargeOpen ?: return
        pendingLargeOpen = null
        viewModelScope.launch { performOpen(pending.uri, pending.name) }
    }

    fun cancelLargeOpen() {
        pendingLargeOpen = null
    }

    private suspend fun performOpen(uri: Uri, name: String) {
        val key = uri.toString()
        if (tabs.contains(key)) {
            selectTab(key)
            return
        }

        persistPermission(uri)
        isBusy = true
        try {
            val buffer = withContext(Dispatchers.IO) {
                val text = documentIo.readText(uri, name)
                EditorBuffer.fromText(text).also { it.setLanguageFromPath(name) }
            }
            buffers[key] = buffer
            tabs = tabs.open(key, name)
            verticalScrollStates.getOrPut(key) { ScrollState(0) }
            horizontalScrollStates.getOrPut(key) { ScrollState(0) }
            visibleRanges[key] = 0..INITIAL_VISIBLE_LINES
            loadActiveTab()
            status = "Opened $name"
            persistSession()
        } catch (error: BinaryFileException) {
            status = "Can't open ${error.displayName}"
            alert = AlertMessage(
                "Can't open file",
                "This looks like a binary or non-UTF-8 file. Cody Editor only opens text files.",
            )
        } catch (error: FileTooLargeException) {
            status = "File too large"
            alert = AlertMessage(
                "File too large",
                "${error.displayName} is larger than ${DocumentIo.formatBytes(DocumentIo.HARD_MAX_BYTES)} and can't be opened on a phone.",
            )
        } catch (error: Exception) {
            showOpenFailure(error)
        } finally {
            isBusy = false
        }
    }

    fun saveActive() {
        val uri = tabs.activeUri ?: return
        saveTab(uri, closeAfter = false)
    }

    fun savePendingClose() {
        if (isBusy) return
        val uri = pendingCloseUri ?: return
        saveTab(uri, closeAfter = true)
    }

    private fun saveTab(uri: String, closeAfter: Boolean) {
        if (isBusy) return
        val buffer = buffers[uri] ?: return
        val tab = tabs.tabs.firstOrNull { it.uri == uri } ?: return

        viewModelScope.launch {
            isBusy = true
            status = "Saving ${tab.name}…"
            try {
                val text = withContext(Dispatchers.IO) { buffer.text() }
                withContext(Dispatchers.IO) { documentIo.writeText(Uri.parse(uri), text) }
                val unchanged = withContext(Dispatchers.IO) { buffer.text() == text }
                tabs = tabs.setDirty(uri, !unchanged)

                if (closeAfter && unchanged) {
                    closeTab(uri)
                    status = "Saved and closed ${tab.name}"
                } else if (closeAfter) {
                    pendingCloseUri = null
                    status = "Saved ${tab.name}"
                    alert = AlertMessage(
                        "File changed",
                        "New edits arrived while saving. The tab was left open.",
                    )
                } else {
                    status = "Saved ${tab.name}"
                }
                persistSession()
            } catch (error: Exception) {
                status = "Save failed: ${error.readableMessage()}"
                pendingCloseUri = null
                alert = AlertMessage(
                    "Save failed",
                    "${tab.name} could not be saved. It may have been moved or deleted outside the app.\n\n${error.readableMessage()}",
                )
            } finally {
                isBusy = false
            }
        }
    }

    private fun showOpenFailure(error: Throwable) {
        status = "Open failed: ${error.readableMessage()}"
        alert = AlertMessage("Can't open file", error.readableMessage())
    }

    fun dismissAlert() {
        alert = null
    }

    // -------------------------------------------------------------- explorer

    fun openFolder(uri: Uri) {
        persistPermission(uri)
        folderUri = uri.toString()
        folderKey = null
        folderName = null
        folderRoot = null
        folderChildren.clear()
        expandedFolders = emptySet()
        loadFolderRoot()
        persistSession()
    }

    fun refreshExplorer() {
        val root = folderRoot ?: return
        folderChildren.clear()
        expandedFolders = emptySet()
        loadChildren(root)
    }

    fun toggleFolder(node: ExplorerNode) {
        if (!node.isDirectory) return
        val key = node.key
        if (key in expandedFolders) {
            expandedFolders = expandedFolders - key
        } else {
            expandedFolders = expandedFolders + key
            if (folderChildren[key] == null) {
                loadChildren(node.document)
            }
        }
    }

    fun explorerRows(): List<ExplorerRow> {
        val rootKey = folderKey ?: return emptyList()
        val rows = mutableListOf<ExplorerRow>()

        fun visit(parentKey: String, depth: Int) {
            folderChildren[parentKey]?.forEach { node ->
                val expanded = node.key in expandedFolders
                rows += ExplorerRow(node, depth, expanded, node.key in loadingFolders)
                if (node.isDirectory && expanded) {
                    visit(node.key, depth + 1)
                }
            }
        }

        visit(rootKey, 0)
        return rows
    }

    fun rootNode(): ExplorerNode? {
        val root = folderRoot ?: return null
        return ExplorerNode(
            document = root,
            name = folderName ?: root.name ?: "Folder",
            isDirectory = true,
            parentKey = folderKey ?: root.uri.toString(),
        )
    }

    fun createFile(parent: ExplorerNode, name: String) {
        val trimmed = name.trim()
        if (!isValidName(trimmed)) {
            showNameError()
            return
        }
        viewModelScope.launch {
            status = "Creating $trimmed…"
            val created = withContext(Dispatchers.IO) {
                runCatching { parent.document.createFile(MIME_BINARY, trimmed) }.getOrNull()
            }
            if (created == null) {
                status = "New file failed"
                alert = AlertMessage("New file failed", "Could not create \"$trimmed\" here.")
                return@launch
            }
            refreshFolder(parent.key)
            status = "Created ${created.name ?: trimmed}"
            openFile(created.uri, created.name ?: trimmed)
        }
    }

    fun createFolder(parent: ExplorerNode, name: String) {
        val trimmed = name.trim()
        if (!isValidName(trimmed)) {
            showNameError()
            return
        }
        viewModelScope.launch {
            status = "Creating folder $trimmed…"
            val created = withContext(Dispatchers.IO) {
                runCatching { parent.document.createDirectory(trimmed) }.getOrNull()
            }
            if (created == null) {
                status = "New folder failed"
                alert = AlertMessage("New folder failed", "Could not create \"$trimmed\" here.")
                return@launch
            }
            refreshFolder(parent.key)
            status = "Created folder ${created.name ?: trimmed}"
        }
    }

    fun renameNode(node: ExplorerNode, newName: String) {
        val trimmed = newName.trim()
        if (!isValidName(trimmed)) {
            showNameError()
            return
        }
        viewModelScope.launch {
            status = "Renaming ${node.name}…"
            val renamed = withContext(Dispatchers.IO) {
                runCatching { node.document.renameTo(trimmed) }.getOrDefault(false)
            }
            if (!renamed) {
                status = "Rename failed"
                alert = AlertMessage("Rename failed", "Could not rename \"${node.name}\".")
                return@launch
            }

            tabs = tabs.rename(node.key, trimmed)
            val renamedBuffer = buffers[node.key]
            if (renamedBuffer != null) {
                try {
                    renamedBuffer.setLanguageFromPath(trimmed)
                } catch (error: EditorException) {
                    status = "Language detection failed: ${error.readableMessage()}"
                }
                if (tabs.activeUri == node.key) {
                    languageName = bufferValue(languageName) { renamedBuffer.languageName() }
                    refreshActiveHighlights()
                }
            }
            refreshFolder(node.parentKey)
            status = "Renamed to $trimmed"
            persistSession()
        }
    }

    fun deleteNode(node: ExplorerNode) {
        viewModelScope.launch {
            status = "Deleting ${node.name}…"
            val deleted = withContext(Dispatchers.IO) {
                runCatching { node.document.delete() }.getOrDefault(false)
            }
            if (!deleted) {
                status = "Delete failed"
                alert = AlertMessage("Delete failed", "Could not delete \"${node.name}\".")
                return@launch
            }

            folderChildren.remove(node.key)
            expandedFolders = expandedFolders - node.key
            if (tabs.contains(node.key)) {
                closeTab(node.key)
            }
            refreshFolder(node.parentKey)
            status = "Deleted ${node.name}"
        }
    }

    private fun loadFolderRoot() {
        val saved = folderUri ?: return
        viewModelScope.launch {
            val root = withContext(Dispatchers.IO) {
                runCatching {
                    DocumentFile.fromTreeUri(getApplication(), Uri.parse(saved))
                        ?.takeIf { it.exists() && it.canRead() }
                }.getOrNull()
            }
            if (root == null) {
                folderUri = null
                folderKey = null
                folderName = null
                folderRoot = null
                folderChildren.clear()
                expandedFolders = emptySet()
                status = "That folder is no longer available"
                persistSession()
                return@launch
            }

            folderRoot = root
            folderKey = root.uri.toString()
            folderName = root.name ?: "Folder"
            loadChildren(root)
        }
    }

    private fun loadChildren(directory: DocumentFile) {
        val key = directory.uri.toString()
        if (key in loadingFolders) {
            return
        }
        loadingFolders = loadingFolders + key

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    directory.listFiles()
                        .filter { it.exists() }
                        .map { document ->
                            ExplorerNode(
                                document = document,
                                name = document.name ?: "(unnamed)",
                                isDirectory = document.isDirectory,
                                parentKey = key,
                            )
                        }
                        .sortedWith(
                            compareBy<ExplorerNode> { !it.isDirectory }
                                .thenBy { it.name.lowercase() },
                        )
                }
            }
            result.onSuccess { nodes -> folderChildren[key] = nodes }
                .onFailure { error -> status = "Folder read failed: ${error.readableMessage()}" }
            loadingFolders = loadingFolders - key
        }
    }

    private fun refreshFolder(parentKey: String) {
        val directory = documentFor(parentKey) ?: return
        loadChildren(directory)
    }

    private fun documentFor(key: String): DocumentFile? {
        if (key == folderKey) {
            return folderRoot
        }
        return folderChildren.values
            .asSequence()
            .flatten()
            .firstOrNull { it.key == key }
            ?.document
    }

    private fun isValidName(name: String): Boolean =
        name.isNotEmpty() &&
            name != "." &&
            name != ".." &&
            !name.contains('/') &&
            !name.contains('\\')

    private fun showNameError() {
        alert = AlertMessage("Invalid name", "Use a non-empty name without slashes.")
    }

    // ------------------------------------------------------------- highlights

    fun updateVisibleLines(firstLine: Int, lastLine: Int) {
        val uri = tabs.activeUri ?: return
        if (buffers[uri] == null) return
        val start = (minOf(firstLine, lastLine) - HIGHLIGHT_MARGIN_LINES).coerceAtLeast(0)
        val end = (maxOf(firstLine, lastLine) + HIGHLIGHT_MARGIN_LINES).coerceAtLeast(start)
        val previous = visibleRanges[uri]
        if (previous != null && previous.first == start && previous.last == end) {
            return
        }
        visibleRanges[uri] = start..end
        refreshHighlightsFor(uri, start, end)
    }

    private fun refreshActiveHighlights() {
        val uri = tabs.activeUri ?: return
        val range = visibleRanges[uri] ?: (0..INITIAL_VISIBLE_LINES)
        refreshHighlightsFor(uri, range.first, range.last)
    }

    private fun refreshHighlightsFor(uri: String, start: Int, end: Int) {
        val buffer = buffers[uri] ?: return
        val lines = bufferValue(1) { buffer.lineCount().toInt().coerceAtLeast(1) }
        val first = start.coerceIn(0, lines - 1)
        val last = end.coerceIn(first, lines - 1)
        highlightCache[uri] = try {
            buffer.highlights(first.toULong(), last.toULong())
        } catch (error: EditorException) {
            status = "Highlight failed: ${error.readableMessage()}"
            emptyList()
        }
    }

    fun verticalScrollStateFor(uri: String): ScrollState =
        verticalScrollStates.getOrPut(uri) { ScrollState(0) }

    fun horizontalScrollStateFor(uri: String): ScrollState =
        horizontalScrollStates.getOrPut(uri) { ScrollState(0) }

    // --------------------------------------------------------------- session

    private fun restoreSession() {
        val session = sessionStore.load()
        session.folderUri?.let {
            folderUri = it
            loadFolderRoot()
        }
        if (session.tabs.isEmpty()) {
            return
        }

        viewModelScope.launch {
            isBusy = true
            status = "Restoring session…"
            val restored = withContext(Dispatchers.IO) {
                session.tabs.mapNotNull { saved ->
                    runCatching {
                        val uri = Uri.parse(saved.uri)
                        val name = runCatching {
                            documentIo.metadata(uri, saved.name).name
                        }.getOrDefault(saved.name)
                        val text = documentIo.readText(uri, name)
                        val buffer = EditorBuffer.fromText(text)
                        buffer.setLanguageFromPath(name)
                        RestoredTab(saved.copy(name = name), buffer)
                    }.getOrNull()
                }
            }

            restored.forEach { item ->
                val key = item.saved.uri
                if (!tabs.contains(key)) {
                    buffers[key] = item.buffer
                    tabs = tabs.open(key, item.saved.name)
                        .setCursor(key, item.saved.cursor)
                }
            }

            val desired = session.activeUri
                ?.takeIf { tabs.contains(it) }
                ?: tabs.tabs.firstOrNull()?.uri
            if (desired != null) {
                tabs = tabs.activate(desired)
            }

            loadActiveTab()
            isBusy = false
            status = when {
                restored.isEmpty() -> "Session could not be restored"
                restored.size < session.tabs.size ->
                    "Restored ${restored.size} of ${session.tabs.size} tabs"
                else -> "Restored ${restored.size} tabs"
            }
            persistSession()
        }
    }

    private fun persistSession() {
        sessionStore.save(folderUri, tabs.tabs, tabs.activeUri)
    }

    override fun onCleared() {
        persistSession()
        super.onCleared()
    }

    private fun persistPermission(uri: Uri) {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, both)
        } catch (_: SecurityException) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: IllegalArgumentException) {
            // Not a persistable URI; the current grant may still be usable.
        }
    }

    // ----------------------------------------------------------------- utils

    private inline fun <T> bufferValue(default: T, block: () -> T): T {
        return try {
            block()
        } catch (error: EditorException) {
            status = "Buffer error: ${error.readableMessage()}"
            default
        }
    }

    private fun clampSelection(selection: TextRange, textLength: Int): TextRange {
        val start = min(selection.start, textLength).coerceAtLeast(0)
        val end = min(selection.end, textLength).coerceAtLeast(0)
        return if (start <= end) TextRange(start, end) else TextRange(end, start)
    }

    private fun Throwable.readableMessage(): String = when (this) {
        is FileNotFoundException ->
            "The file no longer exists. It may have been moved or deleted outside the app."
        is SecurityException ->
            "Access was denied. Reopen the file or folder to grant access again."
        is BinaryFileException -> "This looks like a binary or non-UTF-8 file."
        is FileTooLargeException -> "The file is too large to open."
        is EditorException.Io -> reason
        is EditorException.Parse -> reason
        is EditorException.OutOfBounds -> "Index $index is out of bounds (length $len)"
        is EditorException.InvalidRange -> "Invalid range: start $start is greater than end $end"
        is EditorException.Poisoned -> "The editor buffer is unavailable after an internal error."
        else -> message?.takeIf { it.isNotBlank() } ?: this::class.simpleName ?: "Unknown error"
    }

    private data class RestoredTab(val saved: SavedTab, val buffer: EditorBuffer)

    private companion object {
        const val HIGHLIGHT_MARGIN_LINES = 30
        const val INITIAL_VISIBLE_LINES = 60
        const val MIME_BINARY = "application/octet-stream"
    }
}
