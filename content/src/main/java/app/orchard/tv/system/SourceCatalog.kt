package app.orchard.tv.system

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 搜索用的站点清单：**用户导入的 TVBox 配置优先**，一个都没导入时才用自带的那份。
 *
 * 只能搜「CMS JSON（type 1）」站：type 3 的 js/py/jar 要在脚本运行时里跑，
 * 本模块不执行第三方代码（见 [TvBoxConfig] 里的说明）。每个站点保留 key，
 * 因为那是 TVBox 自己打开详情页时用的标识。
 */
object SourceCatalog {
    private const val TAG = "SourceCatalog"
    private const val FILE = "tvbox-merged.json"
    private const val BUNDLED = "sites.json"

    data class Site(val key: String, val name: String, val api: String)

    @Volatile private var cached: List<Site>? = null
    @Volatile private var cachedAt = 0L

    fun sites(context: Context): List<Site> {
        val now = System.currentTimeMillis()
        cached?.let { if (now - cachedAt < 60_000L) return it }
        val imported = runCatching { ConfigStore.sites(context) }
            .onFailure { Log.w(TAG, "read imported configs failed", it) }
            .getOrDefault(emptyList())
        val list = if (imported.isNotEmpty()) imported else bundled(context)
        cached = list
        cachedAt = now
        return list
    }

    /** 导入配置后要立刻生效，不能等缓存过期。 */
    fun invalidate() {
        cached = null
        cachedAt = 0L
    }

    private fun bundled(context: Context): List<Site> = runCatching {
        val file = File(context.getExternalFilesDir(null), FILE)
        // 独立的播放器没有 TVBox 的配置可读，自带一份站点清单在 assets 里。
        val text = if (file.exists()) file.readText()
            else context.assets.open(BUNDLED).bufferedReader().use { it.readText() }
        val arr = JSONObject(text).optJSONArray("sites") ?: return emptyList()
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
}
