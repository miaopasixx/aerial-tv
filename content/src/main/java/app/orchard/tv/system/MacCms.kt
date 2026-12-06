package app.orchard.tv.system

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 直连 MacCMS 采集站的通用客户端：一次 `ac=detail&wd=` 就够，返回的是整条记录。
 *
 * 和 [ShowProbe] 的区别很重要：ShowProbe 是「先测速再排」，这里**不测速**。
 * 搜索只要元数据（片名/年份/地区/类型/简介/全集地址），几百 KB、几秒钟；
 * 速度是播放前才关心的事，放在详情页按需测——把 29 个源全拉一遍分片，
 * 只是为了让用户看十分钟的转圈动画。
 */
object MacCms {
    private const val TAG = "MacCms"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    /** 一个站最多贡献几条结果。搜常见词时有的站会返回上百条，全留下会把列表冲垮。 */
    private const val MAX_PER_SITE = 8

    /**
     * 一个源上的一部片。字段跟着 MacCMS 的 vod_* 走，空字符串表示这家站没给。
     */
    data class Hit(
        val site: String,
        val key: String,
        val api: String,
        val vodId: String,
        val name: String,
        val pic: String,
        val year: String,
        val area: String,
        val type: String,
        val remarks: String,
        val actor: String,
        val director: String,
        val content: String,
        val episodes: List<EpisodeSource.Episode>,
        /** 名字匹配分，0-1000。 */
        val match: Int,
        val vodClass: String = "",
        val updatedAtMs: Long = 0L,
    ) {
        val series: Boolean get() = episodes.size > 1
        val playable: Boolean get() = episodes.any { it.url.contains(".m3u8", ignoreCase = true) }
    }

    private fun get(url: String, timeoutMs: Int = 9000): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d(TAG, "get failed: ${it.javaClass.simpleName}") }.getOrNull()

    fun squashName(text: String): String = squash(text)

    /** 解析 MacCMS 常见的 `vod_time`（如 `2026-11-30 14:20:00` 或时间戳秒/毫秒）。 */
    fun parseVodTimeMs(raw: String): Long {
        val t = raw.trim()
        if (t.isEmpty()) return 0L
        t.toLongOrNull()?.let { num ->
            return when {
                num > 1_000_000_000_000L -> num
                num > 1_000_000_000L -> num * 1000L
                else -> 0L
            }
        }
        val patterns = arrayOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd", "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd")
        for (pattern in patterns) {
            val parsed = runCatching {
                val fmt = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
                fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                fmt.parse(t)?.time ?: 0L
            }.getOrDefault(0L)
            if (parsed > 0L) return parsed
        }
        return 0L
    }

    /** 名字相似度：去掉《》标点后比较，完全相同 > 互为前缀 > 互相包含 > 字面重合率。 */
    fun score(candidate: String, want: String): Int {
        val a = squash(candidate)
        val b = squash(want)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 1000
        if (a.startsWith(b) || b.startsWith(a)) return 800
        if (a.contains(b) || b.contains(a)) return 500
        val common = a.toSet().intersect(b.toSet()).size
        return common * 100 / maxOf(a.length, b.length)
    }

    private fun squash(text: String): String =
        text.replace(Regex("[\\s《》()（）\\[\\]【】·:：,，.。\\-—_!！?？]"), "")

    /** 分集：`名称$地址#名称$地址`，多线路之间用 `$$$` 分隔。挑含 m3u8 的那条线。 */
    fun parseEpisodes(playUrl: String, wantUrl: String? = null): List<EpisodeSource.Episode> {
        if (playUrl.isBlank()) return emptyList()
        val groups = playUrl.split("$$$").map { group ->
            group.split('#').mapNotNull { item ->
                val at = item.indexOf('$')
                if (at <= 0 || at == item.lastIndex) return@mapNotNull null
                EpisodeSource.Episode(item.substring(0, at).trim(), item.substring(at + 1).trim())
            }
        }.filter { it.isNotEmpty() }
        if (groups.isEmpty()) return emptyList()
        val chosen = wantUrl?.let { url -> groups.firstOrNull { g -> g.any { it.url == url } } }
            ?: groups.firstOrNull { g -> g.any { it.url.contains(".m3u8", ignoreCase = true) } }
            ?: groups.first()
        return chosen
    }

    /** `vod_content` 是带 HTML 的一段正文，缩到纯文本给电视上两行、详情页一段用。 */
    fun plain(html: String): String = html
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    internal fun hitFromMap(site: SourceCatalog.Site, obj: Map<String, Any?>, want: String = ""): Hit {
        val playUrl = MiniJson.str(obj, "vod_play_url")
        val eps = parseEpisodes(playUrl)
        val vodName = MiniJson.str(obj, "vod_name").trim()
        val typeName = MiniJson.str(obj, "type_name").trim()
        val vodClass = MiniJson.str(obj, "vod_class").trim()
        val timeRaw = MiniJson.str(obj, "vod_time").ifBlank { MiniJson.str(obj, "vod_time_add") }
        return Hit(
            site = site.name,
            key = site.key,
            api = site.api,
            vodId = MiniJson.str(obj, "vod_id"),
            name = vodName,
            pic = MiniJson.str(obj, "vod_pic").trim(),
            year = MiniJson.str(obj, "vod_year").trim(),
            area = MiniJson.str(obj, "vod_area").trim(),
            type = typeName.ifBlank { vodClass },
            remarks = MiniJson.str(obj, "vod_remarks").trim(),
            actor = MiniJson.str(obj, "vod_actor").trim(),
            director = MiniJson.str(obj, "vod_director").trim(),
            content = plain(MiniJson.str(obj, "vod_content")),
            episodes = eps,
            match = if (want.isBlank()) 0 else score(vodName, want),
            vodClass = vodClass,
            updatedAtMs = parseVodTimeMs(timeRaw),
        )
    }

    private fun toHit(site: SourceCatalog.Site, obj: JSONObject, want: String): Hit {
        val playUrl = obj.optString("vod_play_url")
        val eps = parseEpisodes(playUrl)
        val typeName = obj.optString("type_name").trim()
        val vodClass = obj.optString("vod_class").trim()
        val timeRaw = obj.optString("vod_time").ifBlank { obj.optString("vod_time_add") }
        return Hit(
            site = site.name,
            key = site.key,
            api = site.api,
            vodId = obj.optString("vod_id"),
            name = obj.optString("vod_name").trim(),
            pic = obj.optString("vod_pic").trim(),
            year = obj.optString("vod_year").trim(),
            area = obj.optString("vod_area").trim(),
            type = typeName.ifBlank { vodClass },
            remarks = obj.optString("vod_remarks").trim(),
            actor = obj.optString("vod_actor").trim(),
            director = obj.optString("vod_director").trim(),
            content = plain(obj.optString("vod_content")),
            episodes = eps,
            match = score(obj.optString("vod_name"), want),
            vodClass = vodClass,
            updatedAtMs = parseVodTimeMs(timeRaw),
        )
    }

    /**
     * 一次请求拿这个源上命中的**全部**条目。
     *
     * 以前只留匹配分最高的那一条，结果搜「现在就出发」拿不到「现在就出发第三季」——
     * 同一个站同一部综艺经常有好几季，各自的匹配分都够，只留一条就等于替用户做了个错误的决定。
     * 每站最多留 [MAX_PER_SITE] 条，免得搜个常见词被几百条结果淹没。
     */
    private suspend fun searchOne(site: SourceCatalog.Site, word: String): List<Hit> =
        withContext(Dispatchers.IO) {
            val base = if (site.api.contains("?")) site.api else site.api + "?"
            val url = base + (if (base.endsWith("?") || base.endsWith("&")) "" else "&") +
                "ac=detail&wd=" + URLEncoder.encode(word, "UTF-8")
            val body = get(url) ?: return@withContext emptyList()
            val list = runCatching { JSONObject(body).optJSONArray("list") }.getOrNull()
                ?: return@withContext emptyList()
            val out = ArrayList<Hit>()
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val hit = toHit(site, obj, word)
                if (hit.match < 400 || !hit.playable) continue
                out += hit
                if (out.size >= MAX_PER_SITE) break
            }
            out.sortedWith(
                compareByDescending<Hit> { it.match }.thenByDescending { it.episodes.size }
            )
        }

    /**
     * 仅向指定子集站点并发搜片（用于详情页后台补全未扫站点）。
     */
    suspend fun searchSites(
        sites: List<SourceCatalog.Site>,
        word: String,
        onHits: suspend (List<Hit>) -> Unit = {},
    ): List<Hit> {
        if (word.isBlank() || sites.isEmpty()) return emptyList()
        val all = java.util.Collections.synchronizedList(ArrayList<Hit>())
        coroutineScope {
            sites.map { site ->
                async {
                    val hits = runCatching { searchOne(site, word) }.getOrDefault(emptyList())
                    if (hits.isNotEmpty()) {
                        all += hits
                        onHits(hits)
                    }
                }
            }.awaitAll()
        }
        return all.sortedWith(
            compareByDescending<Hit> { it.match }.thenByDescending { it.episodes.size }
        )
    }

    internal fun buildQueryUrl(api: String, params: String): String {
        val base = if (api.contains("?")) api else "$api?"
        val sep = if (base.endsWith("?") || base.endsWith("&")) "" else "&"
        return base + sep + params
    }

    /**
     * 并发问所有源。不测速，所以整轮通常几秒。
     *
     * [onHits] 每问完一个站就带回一批（在主线程回调），界面边问边显示，
     * 不用等 29 个站全回来才第一次亮结果。[onProgress] 报「已问几个站」。
     */
    suspend fun search(
        context: Context,
        word: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onHits: (List<Hit>) -> Unit = {},
    ): List<Hit> {
        if (word.isBlank()) return emptyList()
        val sites = SourceCatalog.allSites(context)
        if (sites.isEmpty()) return emptyList()
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val all = java.util.Collections.synchronizedList(ArrayList<Hit>())
        coroutineScope {
            sites.map { site ->
                async {
                    val hits = runCatching { searchOne(site, word) }.getOrDefault(emptyList())
                    // 先报进度再报结果：界面上「已显示几部」那行要盖住干巴巴的「已问 x/29」。
                    val asked = done.incrementAndGet()
                    onProgress(asked, sites.size)
                    if (hits.isNotEmpty()) {
                        all += hits
                        onHits(hits)
                    }
                }
            }.awaitAll()
        }
        return all.sortedWith(
            compareByDescending<Hit> { it.match }.thenByDescending { it.episodes.size }
        )
    }
}
