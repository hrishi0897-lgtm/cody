package dev.cody.editor

/**
 * The single replacement that turns one editor snapshot into the next.
 *
 * [start] and [end] are half-open Unicode scalar indices for the Rust core,
 * while [inserted] is the replacement text.
 */
internal data class TextEdit(
    val start: Int,
    val end: Int,
    val inserted: String,
)

/**
 * Computes the minimal single-range edit between two UTF-16 strings, returning
 * offsets in Unicode scalar indices without ever splitting a surrogate pair.
 */
internal fun computeTextEdit(oldText: String, newText: String): TextEdit {
    if (oldText == newText) {
        return TextEdit(start = 0, end = 0, inserted = "")
    }

    val maxPrefix = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < maxPrefix && oldText[prefix] == newText[prefix]) {
        prefix++
    }

    // A shared high surrogate must not be counted without its low surrogate.
    if (prefix > 0 && (
            (prefix < oldText.length && Character.isLowSurrogate(oldText[prefix])) ||
                (prefix < newText.length && Character.isLowSurrogate(newText[prefix]))
            )
    ) {
        prefix--
    }

    val maxSuffix = minOf(oldText.length - prefix, newText.length - prefix)
    var suffix = 0
    while (suffix < maxSuffix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) {
        suffix++
    }

    // A shared low surrogate must not be counted without its high surrogate.
    if (suffix > 0 && (
            Character.isLowSurrogate(oldText[oldText.length - suffix]) ||
                Character.isLowSurrogate(newText[newText.length - suffix])
            )
    ) {
        suffix--
    }

    val oldEnd = oldText.length - suffix
    val newEnd = newText.length - suffix
    return TextEdit(
        start = oldText.codePointCount(0, prefix),
        end = oldText.codePointCount(0, oldEnd),
        inserted = newText.substring(prefix, newEnd),
    )
}
