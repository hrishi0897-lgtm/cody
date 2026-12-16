package dev.cody.editor

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

class BinaryFileException(val displayName: String) :
    IOException("$displayName is not a UTF-8 text file")

class FileTooLargeException(val displayName: String, val bytes: Long) :
    IOException("$displayName is too large to open")

/**
 * Reads and writes SAF documents as strict UTF-8 text.
 *
 * Files are refused when they contain NUL bytes near the start or when the
 * bytes are not valid UTF-8. Reads are hard-capped to protect phone memory.
 */
class DocumentIo(private val resolver: ContentResolver) {
    data class Metadata(val name: String, val size: Long)

    fun metadata(uri: Uri, fallbackName: String? = null): Metadata {
        var name = fallbackName?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "untitled.txt"
        var size = -1L

        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { name = it }
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }
        return Metadata(name, size)
    }

    fun readText(uri: Uri, displayName: String): String {
        val bytes = readBytes(uri, displayName)
        if (bytes.take(BINARY_SNIFF_BYTES).any { it == 0.toByte() }) {
            throw BinaryFileException(displayName)
        }

        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw BinaryFileException(displayName)
        }
    }

    fun writeText(uri: Uri, text: String) {
        val stream = resolver.openOutputStream(uri, "wt")
            ?: throw IOException("The file could not be opened for writing.")
        stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    private fun readBytes(uri: Uri, displayName: String): ByteArray {
        val input = resolver.openInputStream(uri)
            ?: throw IOException("The file could not be opened.")
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) {
                    break
                }
                total += read
                if (total > HARD_MAX_BYTES) {
                    throw FileTooLargeException(displayName, total)
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    companion object {
        const val LARGE_FILE_BYTES = 2L * 1024L * 1024L
        const val HARD_MAX_BYTES = 20L * 1024L * 1024L
        private const val BINARY_SNIFF_BYTES = 8 * 1024

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L ->
                String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes bytes"
        }
    }
}
