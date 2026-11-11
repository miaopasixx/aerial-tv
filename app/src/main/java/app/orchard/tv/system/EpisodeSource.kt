package app.orchard.tv.system

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The episode list a source itself publishes.
 *
 * TVBox's push channel only accepts one media URL, so a pushed show always shows up as a single
 * unnamed "在线视频" item -- fine for a film, useless for a series. The MacCMS APIs the sheet
 * measures do expose the full list, so the sheet asks here and lets the owner pick the episode,
 * then hands that one episode to TVBox.
 */
object EpisodeSource {
    private const val TAG = "EpisodeSource"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    data class Episode(val name: String, val url: String) {
        val label: String
            get() = name.substringAfterLast('/').ifBlank { name }.trim()
    }

    private fun get(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d(TAG, "get $url failed: ${it.javaClass.simpleName}") }.getOrNull()

    /**
     * Fetch the play list for [vodId] from [api]. [matchUrl] is the stream the sheet already
     * measured: the group that contains it wins, so the episode list stays on the same line.
     */
    suspend fun load(api: String, vodId: String, matchUrl: String?): List<Episode> =
        withContext(Dispatchers.IO) {
            val base = if (api.contains("?")) api else "$api?"
            val q = buildString {
                append(base)
                if (!base.endsWith("?") && !base.endsWith("&")) append('&')
                append("ac=detail&ids=").append(URLEncoder.encode(vodId, "UTF-8"))
            }
            val body = get(q) ?: return@withContext emptyList()
            val list = runCatching { JSONObject(body).optJSONArray("list") }.getOrNull()
                ?: return@withContext emptyList()
            if (list.length() == 0) return@withContext emptyList()
            val play = list.getJSONObject(0).optString("vod_play_url")
            if (play.isBlank()) return@withContext emptyList()

            val groups = play.split("$$$").map { group ->
                group.split('#').mapNotNull { item ->
                    val at = item.indexOf('$')
                    if (at <= 0 || at == item.lastIndex) return@mapNotNull null
                    Episode(item.substring(0, at).trim(), item.substring(at + 1).trim())
                }
            }.filter { it.isNotEmpty() }
            if (groups.isEmpty()) return@withContext emptyList()
            val hit = matchUrl?.let { want -> groups.firstOrNull { g -> g.any { it.url == want } } }
            (hit ?: groups.first()).take(600)
        }
}
