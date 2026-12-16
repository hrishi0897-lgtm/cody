package dev.cody.editor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A tab as persisted between app launches. Unsaved text is not persisted. */
data class SavedTab(
    val uri: String,
    val name: String,
    val cursor: Int,
)

data class SavedSession(
    val folderUri: String?,
    val tabs: List<SavedTab>,
    val activeUri: String?,
)

/**
 * Stores the open folder, open tabs, and active tab in SharedPreferences.
 * Only document URIs and display names are stored; file contents stay on disk.
 */
class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): SavedSession {
        val folderUri = prefs.getString(KEY_FOLDER, null)
        val activeUri = prefs.getString(KEY_ACTIVE, null)
        val rawTabs = prefs.getString(KEY_TABS, null)
        val tabs = if (rawTabs.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val array = JSONArray(rawTabs)
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.getJSONObject(index)
                        val uri = item.optString("uri")
                        if (uri.isNotBlank()) {
                            add(
                                SavedTab(
                                    uri = uri,
                                    name = item.optString("name", "untitled.txt"),
                                    cursor = item.optInt("cursor", 0),
                                ),
                            )
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }
        return SavedSession(folderUri, tabs, activeUri)
    }

    fun save(folderUri: String?, tabs: List<TabEntry>, activeUri: String?) {
        val array = JSONArray()
        tabs.forEach { tab ->
            array.put(
                JSONObject()
                    .put("uri", tab.uri)
                    .put("name", tab.name)
                    .put("cursor", tab.cursor),
            )
        }
        prefs.edit()
            .putString(KEY_FOLDER, folderUri)
            .putString(KEY_TABS, array.toString())
            .putString(KEY_ACTIVE, activeUri)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "cody_session"
        const val KEY_FOLDER = "folder_uri"
        const val KEY_TABS = "tabs"
        const val KEY_ACTIVE = "active_uri"
    }
}
