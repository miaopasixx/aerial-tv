package app.orchard.tv.system

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * The plain JSON (type 1) sites from the TVBox interface config Aerial serves.
 *
 * Those are the only ones that can be searched from here: the other sites in that config are
 * spider jars that only run inside TVBox's own process. Each entry keeps the site key, because
 * that is what TVBox needs to open the title's own detail page afterwards.
 */
object SourceCatalog {
    private const val TAG = "SourceCatalog"
    private const val FILE = "tvbox-merged.json"

    data class Site(val key: String, val name: String, val api: String)

    @Volatile private var cached: List<Site>? = null
    @Volatile private var cachedAt = 0L

    fun sites(context: Context): List<Site> {
        val now = System.currentTimeMillis()
        cached?.let { if (now - cachedAt < 10 * 60_000L) return it }
        val list = runCatching {
            val file = File(context.getExternalFilesDir(null), FILE)
            if (!file.exists()) return emptyList()
            val arr = JSONObject(file.readText()).optJSONArray("sites") ?: return emptyList()
            val out = ArrayList<Site>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optInt("type") != 1) continue
                val api = o.optString("api")
                val key = o.optString("key")
                if (key.isBlank() || !api.startsWith("http")) continue
                // 指向本机假接口的站（/api/<key>）不能再拿去外面搜，否则是自己叫自己
                if (api.contains("127.0.0.1:9998")) continue
                out += Site(key, o.optString("name").ifBlank { key }, api)
            }
            out
        }.onFailure { Log.w(TAG, "read failed", it) }.getOrDefault(emptyList())
        cached = list
        cachedAt = now
        return list
    }
}
