package app.orchard.tv.player

import android.content.Context
import org.json.JSONArray

/**
 * 搜过什么。电视上打字本来就慢，第二次搜同一部片不该再拼一遍。
 *
 * 存在 SharedPreferences 里（几十条短字符串，没必要上数据库）。
 * 用 JSON 存而不是用分隔符拼接：片名里可能有任何字符。
 */
object History {
    private const val PREF = "aerial_play"
    private const val KEY = "searches"
    private const val MAX = 12

    fun list(context: Context): List<String> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /**
     * 记一次搜索。同一个词移到最前面，超出 [MAX] 条就丢掉最老的。
     *
     * 手机上边打边搜，历史里会先落「三」再落「三体」，看起来像一串错字。
     * 所以新词会吃掉自己的前缀：有更完整的词了，半截的就该消失。
     */
    fun add(context: Context, word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        val next = ArrayList<String>()
        next.add(clean)
        for (old in list(context)) {
            if (old == clean) continue
            if (clean.startsWith(old)) continue
            next.add(old)
            if (next.size >= MAX) break
        }
        save(context, next)
    }

    fun remove(context: Context, word: String) {
        save(context, list(context).filter { it != word })
    }

    fun clear(context: Context) = save(context, emptyList())

    private fun save(context: Context, words: List<String>) {
        prefs(context).edit()
            .putString(KEY, JSONArray(words).toString())
            .apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}

/**
 * 看到哪了。
 *
 * 电视上看剧经常一集看不完，第二天接着看：详情页要能直接说「上次看到第 3 集，12:34」，
 * 点一下就回去。只记进度数值，不引入任何播放器状态。
 */
object Progress {
    private const val PREF = "aerial_play"
    private const val POS = "pos:"
    private const val LAST = "last:"
    private const val SITE = "site:"

    /** 一集放的位置。按片名分，不同源共用一份——毕竟看的是同一部剧。 */
    fun save(context: Context, show: String, index: Int, positionMs: Long) {
        // 开头 5 秒以内按「没看」处理，免得每次都从片头广告续播。
        if (positionMs < 5000) return
        prefs(context).edit()
            .putLong(POS + show + "#" + index, positionMs)
            .putInt(LAST + show, index)
            .apply()
    }

    /** 上次用哪个源看的。同名片下次进来默认还选它，不用每次重新挑。 */
    fun site(context: Context, show: String): String =
        prefs(context).getString(SITE + show, "").orEmpty()

    fun saveSite(context: Context, show: String, site: String) {
        if (site.isBlank()) return
        prefs(context).edit().putString(SITE + show, site).apply()
    }

    fun position(context: Context, show: String, index: Int): Long =
        prefs(context).getLong(POS + show + "#" + index, 0L)

    /** 上次看到第几集；没看过返回 -1。 */
    fun lastEpisode(context: Context, show: String): Int =
        prefs(context).getInt(LAST + show, -1)

    fun clear(context: Context, show: String) {
        val all = prefs(context).all
        val edit = prefs(context).edit()
        for (key in all.keys) {
            if (key.contains(show)) edit.remove(key)
        }
        edit.apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
