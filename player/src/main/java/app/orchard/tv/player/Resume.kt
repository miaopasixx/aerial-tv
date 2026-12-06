package app.orchard.tv.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 最近在看：**多部**片的进度快照。
 *
 * 以前只有一个 `resume.json`，看完一部换一部，上一部就再也找不回来——
 * 想接着看前天那部，只能在电视上把片名重新打一遍，这是这个 App 最不该有的体验。
 * 现在存成一个最近列表（最多 [MAX] 条），首页横着一排，谁都能点回去。
 *
 * 存文件而不是 SharedPreferences：每条都带一整份剧集清单（几百集是几十 KB 的 JSON），
 * 塞进 prefs 会让每次读写 prefs 都拖着它走。
 */
data class Resume(
    val show: String,
    val site: String,
    val pic: String,
    val index: Int,
    val positionMs: Long,
    val episodes: List<Pair<String, String>>,
    val savedAt: Long,
) {
    val episodeCount: Int get() = episodes.size

    /** 集名直接用源站给的那个：有的写「第 3 集」，有的写「第3期下」，自己拼「第 N 集」会重复。 */
    val label: String get() = episodes.getOrNull(index)?.first ?: "第 ${index + 1} 集"
}

object Resumes {
    private const val FILE = "resume.json"
    private const val MAX = 8

    /** 太久没动的记录不再推到首页，多半是看完了或者不想看了。 */
    private const val STALE_MS = 30L * 24 * 3600 * 1000

    fun list(context: Context): List<Resume> = runCatching {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return emptyList()
        val text = file.readText().trim()
        if (text.isEmpty()) return emptyList()

        // 兼容老版本：早先这个文件是一个对象，现在是一页数组。
        val array = if (text.startsWith("[")) JSONArray(text) else JSONArray().put(JSONObject(text))
        val now = System.currentTimeMillis()
        val out = ArrayList<Resume>()
        for (i in 0 until array.length()) {
            val json = array.optJSONObject(i) ?: continue
            if (now - json.optLong("at") > STALE_MS) continue
            val eps = json.optJSONArray("eps") ?: continue
            val episodes = ArrayList<Pair<String, String>>(eps.length())
            for (k in 0 until eps.length()) {
                val one = eps.optJSONArray(k) ?: continue
                val url = one.optString(1)
                if (url.isNotBlank()) episodes += one.optString(0) to url
            }
            if (episodes.isEmpty()) continue
            out += Resume(
                show = json.optString("show"),
                site = json.optString("site"),
                pic = json.optString("pic"),
                index = json.optInt("index").coerceIn(0, episodes.size - 1),
                positionMs = json.optLong("pos"),
                episodes = episodes,
                savedAt = json.optLong("at"),
            )
        }
        out.sortedByDescending { it.savedAt }.take(MAX)
    }.getOrDefault(emptyList())

    /** 最新的一条（首页那张「接着看」用它）。 */
    fun latest(context: Context): Resume? = list(context).firstOrNull()

    fun find(context: Context, show: String): Resume? =
        list(context).firstOrNull { it.show == show }

    /** 同名的旧记录被这次覆盖，再做一次「最近」排序。 */
    fun save(context: Context, resume: Resume) {
        runCatching {
            val next = ArrayList<Resume>()
            next += resume
            for (old in list(context)) {
                if (old.show == resume.show) continue
                next += old
                if (next.size >= MAX) break
            }
            val array = JSONArray()
            for (one in next) {
                val eps = JSONArray()
                for ((name, url) in one.episodes) eps.put(JSONArray().put(name).put(url))
                array.put(
                    JSONObject()
                        .put("show", one.show)
                        .put("site", one.site)
                        .put("pic", one.pic)
                        .put("index", one.index)
                        .put("pos", one.positionMs)
                        .put("at", one.savedAt.coerceAtLeast(System.currentTimeMillis()))
                        .put("eps", eps)
                )
            }
            File(context.filesDir, FILE).writeText(array.toString())
        }
    }

    fun remove(context: Context, show: String) {
        runCatching {
            val rest = list(context).filter { it.show != show }
            if (rest.isEmpty()) {
                File(context.filesDir, FILE).delete()
                return
            }
            val array = JSONArray()
            for (one in rest) {
                val eps = JSONArray()
                for ((name, url) in one.episodes) eps.put(JSONArray().put(name).put(url))
                array.put(
                    JSONObject()
                        .put("show", one.show).put("site", one.site).put("pic", one.pic)
                        .put("index", one.index).put("pos", one.positionMs).put("at", one.savedAt)
                        .put("eps", eps)
                )
            }
            File(context.filesDir, FILE).writeText(array.toString())
        }
    }

    fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE).delete() }
    }
}

/**
 * 追剧：把一部片钉在首页。
 *
 * 综艺每周更新、电视剧每天更两集，靠「搜过什么」找回来是最笨的路——
 * 电视上打字就是最贵的一步。这里只存「怎么再找到它」，不存剧集清单：
 * 点进去先看详情缓存，没有就按片名重新问一遍源，拿到的永远是最新集数。
 */
data class Favorite(
    val show: String,
    val key: String,
    val site: String,
    val pic: String,
    val savedAt: Long,
)

object Favorites {
    private const val PREF = "aerial_play"
    private const val KEY = "favorites"
    private const val MAX = 20

    fun list(context: Context): List<Favorite> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val show = o.optString("show")
                if (show.isBlank()) null else Favorite(
                    show = show,
                    key = o.optString("key"),
                    site = o.optString("site"),
                    pic = o.optString("pic"),
                    savedAt = o.optLong("at"),
                )
            }.sortedByDescending { it.savedAt }
        }.getOrDefault(emptyList())
    }

    fun has(context: Context, show: String): Boolean = list(context).any { it.show == show }

    fun toggle(context: Context, favorite: Favorite): Boolean {
        val now = list(context)
        val exists = now.any { it.show == favorite.show }
        val next = if (exists) now.filter { it.show != favorite.show }
        else (listOf(favorite) + now).take(MAX)
        save(context, next)
        return !exists
    }

    fun remove(context: Context, show: String) =
        save(context, list(context).filter { it.show != show })

    fun clear(context: Context) = save(context, emptyList())

    private fun save(context: Context, items: List<Favorite>) {
        val array = JSONArray()
        for (one in items) {
            array.put(
                JSONObject()
                    .put("show", one.show)
                    .put("key", one.key)
                    .put("site", one.site)
                    .put("pic", one.pic)
                    .put("at", one.savedAt)
            )
        }
        prefs(context).edit().putString(KEY, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}