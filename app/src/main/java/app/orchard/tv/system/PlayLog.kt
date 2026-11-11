package app.orchard.tv.system

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * The last episode handed to TVBox.
 *
 * A pushed stream is a lone, nameless item inside TVBox: it has no episode list, so TVBox has
 * nothing to advance to when the episode ends. Remembering where the owner was at least lets the
 * sheet offer the next episode in one press the next time it is opened.
 */
object PlayLog {
    private const val TAG = "PlayLog"

    data class Last(
        val show: String,
        val site: String,
        val api: String,
        val vodId: String,
        val episode: Int,
        val label: String,
        val at: Long,
    )

    private fun file(context: Context) = File(context.getExternalFilesDir(null), "lastplay.json")

    fun write(context: Context, last: Last) {
        val body = JSONObject()
            .put("show", last.show)
            .put("site", last.site)
            .put("api", last.api)
            .put("vodId", last.vodId)
            .put("episode", last.episode)
            .put("label", last.label)
            .put("at", last.at)
            .toString()
        runCatching { file(context).writeText(body) }
            .onFailure { Log.w(TAG, "write failed", it) }
    }

    fun read(context: Context): Last? = runCatching {
        val f = file(context)
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        val site = o.optString("site")
        if (site.isBlank()) return null
        Last(
            show = o.optString("show"),
            site = site,
            api = o.optString("api"),
            vodId = o.optString("vodId"),
            episode = o.optInt("episode", -1),
            label = o.optString("label"),
            at = o.optLong("at"),
        )
    }.getOrNull()
}
