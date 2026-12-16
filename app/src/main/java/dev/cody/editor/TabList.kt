package dev.cody.editor

/**
 * One open editor tab. Identity is the document URI, so opening the same file
 * twice always resolves to the existing tab.
 *
 * [cursor] is a UTF-16 offset into the document text and is kept per tab.
 */
data class TabEntry(
    val uri: String,
    val name: String,
    val dirty: Boolean = false,
    val cursor: Int = 0,
)

/**
 * Immutable tab state used by [EditorViewModel] and covered by JVM unit tests.
 * Each tab's text buffer and undo history live outside this class, keyed by URI.
 */
data class TabList(
    val tabs: List<TabEntry> = emptyList(),
    val activeUri: String? = null,
) {
    val active: TabEntry?
        get() = tabs.firstOrNull { it.uri == activeUri }

    fun indexOf(uri: String): Int = tabs.indexOfFirst { it.uri == uri }

    fun contains(uri: String): Boolean = indexOf(uri) >= 0

    /** Adds a new tab, or activates the existing tab for [uri]. */
    fun open(uri: String, name: String): TabList {
        if (contains(uri)) {
            return copy(activeUri = uri)
        }
        return TabList(tabs = tabs + TabEntry(uri = uri, name = name), activeUri = uri)
    }

    /** Switches to [uri] when it is open; unknown URIs are ignored. */
    fun activate(uri: String): TabList =
        if (contains(uri)) copy(activeUri = uri) else this

    /**
     * Closes [uri]. When the active tab closes, the tab that took its place is
     * activated; when the last tab closes, no tab is active.
     */
    fun close(uri: String): TabList {
        val index = indexOf(uri)
        if (index < 0) {
            return this
        }
        val remaining = tabs.filterNot { it.uri == uri }
        val nextActive = when {
            remaining.isEmpty() -> null
            activeUri != uri -> activeUri
            index < remaining.size -> remaining[index].uri
            else -> remaining.last().uri
        }
        return TabList(tabs = remaining, activeUri = nextActive)
    }

    fun setDirty(uri: String, dirty: Boolean): TabList =
        update(uri) { it.copy(dirty = dirty) }

    fun setCursor(uri: String, cursor: Int): TabList =
        update(uri) { it.copy(cursor = cursor.coerceAtLeast(0)) }

    fun rename(uri: String, name: String): TabList =
        update(uri) { it.copy(name = name) }

    private fun update(uri: String, transform: (TabEntry) -> TabEntry): TabList {
        if (!contains(uri)) {
            return this
        }
        return copy(tabs = tabs.map { if (it.uri == uri) transform(it) else it })
    }
}
