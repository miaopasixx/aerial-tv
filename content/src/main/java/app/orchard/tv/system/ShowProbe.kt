package app.orchard.tv.system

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
 * Finds *the show* on every measurable site and times it — the whole speed test, on the TV.
 *
 * The desktop speedprobe.py did this for a computer that had to be awake; here the box does it
 * itself, so the sheet works with nothing else running. For each site: search the title, keep the
 * closest name, take its first playable line, then measure it with [SpeedProbe].
 */
object ShowProbe {
    private const val TAG = "ShowProbe"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    /** One measured site, the same shape the sheet already rows on. */
    data class Row(
        val site: String,
        val key: String,
        val vodId: String,
        val title: String,
        val url: String?,
        val ttfbMs: Int?,
        val kbps: Int?,
        val episodes: Int,
        val note: String,
        val headroom: Double? = null,
    )

    private fun get(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 9000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d(TAG, "get failed: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()

    /** How well [candidate] matches [want]; MacCMS titles carry suffixes like 《…》第2季/HD中字. */
    private fun score(candidate: String, want: String): Int {
        val a = candidate.replace(Regex("[\\s《》()（）\\[\\]【】·:：,，.。\\-—_]"), "")
        val b = want.replace(Regex("[\\s《》()（）\\[\\]【】·:：,，.。\\-—_]"), "")
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 1000
        if (a.startsWith(b) || b.startsWith(a)) return 800
        if (a.contains(b) || b.contains(a)) return 500
        val common = a.toSet().intersect(b.toSet()).size
        return common * 100 / maxOf(a.length, b.length)
    }

    private class Episode(val name: String, val url: String)

    /** Pick the group that actually holds a m3u8, else the first one; a film has a single entry. */
    private fun episodes(playUrl: String): List<Episode> {
        val groups = playUrl.split("$$$").map { group ->
            group.split('#').mapNotNull { item ->
                val at = item.indexOf('$')
                if (at <= 0 || at == item.lastIndex) return@mapNotNull null
                Episode(item.substring(0, at).trim(), item.substring(at + 1).trim())
            }
        }.filter { it.isNotEmpty() }
        if (groups.isEmpty()) return emptyList()
        return groups.firstOrNull { g -> g.any { it.url.contains(".m3u8") } } ?: groups.first()
    }

    private suspend fun probeOne(site: SourceCatalog.Site, show: String): Row = withContext(Dispatchers.IO) {
        val base = if (site.api.contains("?")) site.api else "${site.api}?"
        val q = base + (if (base.endsWith("?") || base.endsWith("&")) "" else "&") +
            "ac=detail&wd=" + URLEncoder.encode(show, "UTF-8")
        val started = System.nanoTime()
        val body = get(q)
        val ttfb = ((System.nanoTime() - started) / 1_000_000).toInt()
        if (body == null) return@withContext Row(site.name, site.key, "", "", null, null, null, 0, "连不上")
        val list = runCatching { JSONObject(body).optJSONArray("list") }.getOrNull()
        if (list == null || list.length() == 0) {
            return@withContext Row(site.name, site.key, "", "", null, null, null, 0, "无此剧")
        }
        var best: JSONObject? = null
        var bestScore = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val s = score(o.optString("vod_name"), show)
            if (s > bestScore) { bestScore = s; best = o }
        }
        val vod = best
        if (vod == null || bestScore < 400) {
            return@withContext Row(site.name, site.key, "", "", null, null, null, 0, "无此剧")
        }
        val eps = episodes(vod.optString("vod_play_url"))
        val playable = eps.firstOrNull { it.url.contains(".m3u8") } ?: eps.firstOrNull()
        if (playable == null) {
            return@withContext Row(site.name, site.key, vod.optString("vod_id"), vod.optString("vod_name"),
                null, ttfb, null, eps.size, "无播放地址")
        }
        val speed = if (playable.url.contains(".m3u8")) SpeedProbe.measure(playable.url) else
            SpeedProbe.Speed(null, null, "需解析")
        Row(
            site = site.name,
            key = site.key,
            vodId = vod.optString("vod_id"),
            title = vod.optString("vod_name"),
            url = playable.url,
            ttfbMs = speed.ttfbMs ?: ttfb,
            kbps = speed.kbps,
            episodes = eps.size,
            note = speed.note.ifBlank { if (speed.kbps == null) "需解析" else "" },
            headroom = speed.headroom,
        )
    }

    /**
     * 先用几个站快速确认这个名字是不是真有片（a11y 抓到的不一定就是片名）。
     * 只查目录、不测速，几秒钟出结果。
     */
    suspend fun validate(context: android.content.Context, show: String, sample: Int = 8): Int {
        if (show.isBlank()) return 0
        val sites = SourceCatalog.sites(context).take(sample)
        if (sites.isEmpty()) return 0
        return coroutineScope {
            sites.map { site -> async { if (probeOne(site, show).vodId.isNotBlank()) 1 else 0 } }
                .awaitAll().sum()
        }
    }

    /** 同一个片名、同一集，在各个源上的 m3u8 地址——仲裁用的候选池。 */
    suspend fun episodeSources(context: android.content.Context, show: String, index: Int): List<Pair<String, String>> {
        val sites = SourceCatalog.sites(context)
        if (sites.isEmpty()) return emptyList()
        return coroutineScope {
            sites.map { site -> async { site.key to episodesOf(site, show, index) } }.awaitAll()
        }.mapNotNull { (key, url) -> url?.let { key to it } }
    }

    private suspend fun episodesOf(site: SourceCatalog.Site, show: String, index: Int): String? =
        withContext(Dispatchers.IO) {
            val base = if (site.api.contains("?")) site.api else site.api + "?"
            val q = base + (if (base.endsWith("?") || base.endsWith("&")) "" else "&") +
                "ac=detail&wd=" + URLEncoder.encode(show, "UTF-8")
            val body = get(q) ?: return@withContext null
            val list = runCatching { JSONObject(body).optJSONArray("list") }.getOrNull()
                ?: return@withContext null
            var best: JSONObject? = null
            var bestScore = 0
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val sc = score(o.optString("vod_name"), show)
                if (sc > bestScore) { bestScore = sc; best = o }
            }
            val vod = best ?: return@withContext null
            if (bestScore < 400) return@withContext null
            val eps = episodes(vod.optString("vod_play_url"))
            eps.getOrNull(index)?.url?.takeIf { it.contains(".m3u8") }
        }

    /** Measure every site at once; failures stay in the list so the sheet can say why. */
    suspend fun probe(context: android.content.Context, show: String,
                      onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): List<Row> {
        val sites = SourceCatalog.sites(context)
        if (sites.isEmpty()) return emptyList()
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val rows = coroutineScope {
            sites.map { site ->
                async {
                    val row = probeOne(site, show)
                    onProgress(done.incrementAndGet(), sites.size)
                    row
                }
            }.awaitAll()
        }
        // 排序三档：能测出速度的在前 → 集数最全的在前 → 速度快的在前。
        // 有的源快但少集，光看码率会把人带坑里。
        val maxEpisodes = rows.maxOfOrNull { it.episodes } ?: 0
        val isSeries = maxEpisodes > 1
        /**
         * 0 全且够快 > 1 全但偏慢 > 2 快但少集 > 3 少集且慢 > 4 测不了/太慢。
         * "够快"优先看余量（实测码率 / 流的码率），读不到码率时用 250 KB/s 兜底；
         * 低于 60 KB/s 的直接判不可播——否则 5 KB/s 的源会因为"集数全"排到第一。
         */
        fun tier(r: Row): Int {
            val kbps = r.kbps
            val complete = !isSeries || r.episodes >= maxEpisodes
            val fits = when {
                r.headroom != null -> r.headroom!! >= 1.2
                kbps != null -> kbps >= 250
                else -> false
            }
            val usable = kbps != null && kbps >= 60
            return when {
                complete && fits && usable -> 0
                complete && usable -> 1
                fits && usable -> 2
                usable -> 3
                else -> 4
            }
        }
        return rows.sortedWith(
            compareBy({ tier(it) }, { -(it.kbps ?: 0) }, { it.ttfbMs ?: Int.MAX_VALUE })
        )
    }
}
