package app.orchard.tv.system

import android.content.Context
import java.io.File

/**
 * What TVBox says it is playing.
 *
 * The merged interface config points TVBox's `danmaku` at Aerial's own server with
 * `?name={name}&episode={episode}`; TVBox fills those in on every playback, so this file is
 * written by [ConfigServer] exactly when something starts playing. No database access, no screen
 * scraping, no computer.
 */
object TvBoxPlaying {
    data class Playing(val name: String, val episode: String, val at: Long)

    fun read(context: Context): Playing? = runCatching {
        val file = File(context.getExternalFilesDir(null), "tvbox_playing.txt")
        if (!file.exists()) return null
        val parts = file.readText().split('\n')
        if (parts.size < 2) return null
        val at = parts[0].trim().toLongOrNull() ?: return null
        val name = parts[1].trim()
        if (name.isBlank()) return null
        Playing(name, parts.getOrNull(2)?.trim() ?: "", at)
    }.getOrNull()
}
