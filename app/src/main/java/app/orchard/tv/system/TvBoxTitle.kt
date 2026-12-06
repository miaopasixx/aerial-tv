package app.orchard.tv.system

import android.content.Context
import android.util.Log
import java.io.File

/**
 * What TVBox currently has on screen, as read from the accessibility tree.
 *
 * Aerial cannot read TVBox's watch history — that database is private to TVBox, the box has no
 * root and TVBox is not debuggable — so the title is taken from the last thing TVBox showed: the
 * detail page or the player of whatever the owner just put on. The guard service already watches
 * window changes to keep Aerial as Home; this only adds the text it can see there.
 */
object TvBoxTitle {
    private const val TAG = "TvBoxTitle"
    private const val FILE = "tvbox_title.txt"

    /** Phrases that are UI, never a show. */
    private val NOISE = listOf(
        "播放", "收藏", "简介", "推送", "快搜", "倒序", "直连", "嗅探", "解析", "选集",
        "换源", "线路", "高清", "超清", "蓝光", "上一集", "下一集", "第", "集", "℃",
        "没找到数据", "加载中", "请稍候", "暂无", "数据为空", "网络错误", "错误",
        "首页", "设置", "搜索", "历史", "直播", "收藏", "推送", "文件", "我的", "返回",
    )

    data class Seen(val title: String, val at: Long, val where: String, val candidates: List<String> = emptyList())

    /** 一段文字在屏幕上的位置——片名是标题栏里最高的那一段。 */
    data class Item(val text: String, val top: Int, val height: Int)

    private fun file(context: Context) = File(context.getExternalFilesDir(null), FILE)

    fun read(context: Context): Seen? = runCatching {
        val f = file(context)
        if (!f.exists()) return null
        val parts = f.readText().split('\n')
        if (parts.size < 3) return null
        val at = parts[0].trim().toLongOrNull() ?: return null
        val title = parts[1].trim()
        if (title.isBlank()) return null
        Seen(title, at, parts[2].trim())
    }.getOrNull()

    /**
     * 站点名也会出现在详情页上（左下角，比如「热播 • APP」），它的排版位置比片名更靠前，
     * 所以要按配置里所有站点的名字把它剔掉，而不是赌顺序。
     */
    @Volatile private var siteNames: Set<String>? = null

    fun knownSites(context: Context): Set<String> {
        siteNames?.let { return it }
        val names = runCatching {
            val f = File(context.getExternalFilesDir(null), "tvbox-merged.json")
            if (!f.exists()) return@runCatching emptySet<String>()
            val arr = org.json.JSONObject(f.readText()).optJSONArray("sites") ?: return@runCatching emptySet()
            val out = HashSet<String>()
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i).optString("name")
                if (n.isNotBlank()) out += n
            }
            out
        }.getOrDefault(emptySet())
        siteNames = names
        return names
    }

    /** 分集名长这样：20260702先导片 / 第8集 / 20260814纯享，不能当片名。 */
    private val EPISODE_LIKE = Regex("""^(\d{3,}|第\s*\d+|HD|BD|4K|正片|预告).*""")

    /**
     * The page's own name is the first plausible text in layout order -- the title sits at the top
     * of TVBox's detail page. Longest-first used to grab an episode name instead ("20260702先导片"
     * is longer than the show).
     */
    /** 页面上所有像片名的文本，按布局顺序（第一个最可能是标题）。 */
    private fun picks(items: List<Item>, sites: Set<String>): List<String> {
        // 先只看上半屏（标题区），按字高排序：标题 52px、正文/站名 30px 左右的差距很明显
        val top = items.filter { it.top < 320 && it.text.length in 2..40 }
        val ranked = (if (top.isNotEmpty()) top else items)
            .sortedWith(compareByDescending<Item> { it.top < 320 }.thenByDescending { it.height }.thenBy { it.top })
            .map { it.text }
        val clean = ranked.map { it.trim() }.filter { it.length in 2..40 }
            .filter { t -> NOISE.none { t == it || t.startsWith("$it ") } }
            .filter { t -> !t.contains("：") && !t.contains(":") && !t.contains("演员") && !t.contains("导演") }
            .filter { t -> t !in sites && !t.contains(" • ") && !t.contains("｜") }
            .filter { t -> !EPISODE_LIKE.matches(t) }
            .filter { t -> t.any { c -> c in '一'..'鿿' } || t.any { it.isLetter() } }
        return clean.distinct().take(6)
    }

    /**
     * TVBox 的详情页把片名放在固定控件里（`com.github.tvbox.osc.tk:id/tvName`，站点名是 `:id/tvSite`），
     * 按 id 取就是确定的，不需要猜排版。PlayActivity 的标题栏同理（tvName/tvTitle/tvPlayName）。
     */
    val TITLE_IDS = listOf(":id/tvname", ":id/tvtitle", ":id/tvplayname", ":id/tvvodname")

    fun isTitleId(id: String?): Boolean {
        val v = id?.lowercase() ?: return false
        return TITLE_IDS.any { v.endsWith(it) }
    }

    /** 播放页/详情页上到处是「Mbps」「1080P」「42:31」这类字样，不能当片名。 */
    private val JUNK = Regex("(?i)(mbps|kbps|fps|bps|℃|hdmi|^[0-9:./\\ -]+$)")

    fun isJunk(text: String): Boolean {
        val t = text.trim()
        if (t.length !in 2..40) return true
        if (JUNK.containsMatchIn(t)) return true
        if (t.contains(" • ") || t.contains("｜")) return true
        if (t in NOISE) return true
        return false
    }

    /** 精确命中：直接落盘，不再用启发式。 */
    fun rememberExact(context: Context, title: String, where: String) {
        val name = title.trim()
        if (name.length !in 1..60) return
        if (isJunk(name)) {
            Log.i(TAG, "ignored junk title: $name ($where)")
            return
        }
        runCatching {
            file(context).writeText(
                listOf(System.currentTimeMillis().toString(), name, where).joinToString(System.lineSeparator())
            )
            Log.i(TAG, "TVBox title (by id): $name ($where)")
        }.onFailure { Log.w(TAG, "write failed", it) }
    }

    /** Called from the accessibility service with the texts of whatever TVBox just showed. */
    fun remember(context: Context, items: List<Item>, where: String) {
        val picks = picks(items, knownSites(context))
        val title = picks.firstOrNull() ?: return
        val previous = read(context)
        if (previous != null && previous.title == title && System.currentTimeMillis() - previous.at < 60_000) return
        runCatching {
            file(context).writeText("${System.currentTimeMillis()}\n$title\n$where")
            Log.i(TAG, "TVBox showed: $title ($where)")
        }.onFailure { Log.w(TAG, "write failed", it) }
    }
}
