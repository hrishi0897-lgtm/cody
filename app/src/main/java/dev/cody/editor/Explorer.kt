package dev.cody.editor

import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/** One document in the file explorer. [parentKey] identifies its parent folder. */
data class ExplorerNode(
    val document: DocumentFile,
    val name: String,
    val isDirectory: Boolean,
    val parentKey: String,
) {
    val uri: Uri
        get() = document.uri

    val key: String
        get() = uri.toString()
}

/** A flattened, visible row of the folder tree. */
data class ExplorerRow(
    val node: ExplorerNode,
    val depth: Int,
    val expanded: Boolean,
    val loading: Boolean,
)
