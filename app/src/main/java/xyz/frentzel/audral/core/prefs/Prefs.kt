package xyz.frentzel.audral.core.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import xyz.frentzel.audral.playback.PlayOrder

/** The few things to remember that aren't in the database. */
class Prefs(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("audral_prefs", Context.MODE_PRIVATE)

    private val folder = MutableStateFlow(prefs.getString(DEFAULT_FOLDER, null))
    private val paused = MutableStateFlow(prefs.getBoolean(DOWNLOADS_PAUSED, false))

    /** The document tree URI of the music folder downloads go to, if the user chose among several. */
    val defaultFolder: StateFlow<String?> = folder
    val downloadsPaused: StateFlow<Boolean> = paused

    fun setDefaultFolder(uri: String) {
        prefs.edit { putString(DEFAULT_FOLDER, uri) }
        folder.value = uri
    }

    /** Up to 0.1.5 downloads had a folder of their own. */
    var oldDownloadFolder: String?
        get() = prefs.getString(DOWNLOAD_FOLDER, null)
        set(value) = prefs.edit { putString(DOWNLOAD_FOLDER, value) }

    fun setDownloadsPaused(value: Boolean) {
        prefs.edit { putBoolean(DOWNLOADS_PAUSED, value) }
        paused.value = value
    }

    /** Where playback was: the queue item's id and the position in it. */
    var resumeAt: Pair<Long, Long>?
        get() = prefs.getLong(RESUME_ITEM, -1).takeIf { it >= 0 }?.let { it to prefs.getLong(RESUME_POSITION, 0) }
        set(value) = prefs.edit {
            putLong(RESUME_ITEM, value?.first ?: -1)
            putLong(RESUME_POSITION, value?.second ?: 0)
        }

    var playOrder: PlayOrder
        get() = PlayOrder.entries.find { it.name == prefs.getString(PLAY_ORDER, null) } ?: PlayOrder.DEFAULT
        set(value) = prefs.edit { putString(PLAY_ORDER, value.name) }

    private companion object {
        const val DEFAULT_FOLDER = "default_folder"
        const val DOWNLOAD_FOLDER = "download_folder"
        const val DOWNLOADS_PAUSED = "downloads_paused"
        const val RESUME_ITEM = "resume_item"
        const val RESUME_POSITION = "resume_position"
        const val PLAY_ORDER = "play_order"
    }
}
