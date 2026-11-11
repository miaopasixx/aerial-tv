package app.orchard.tv.system

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Times the streams the speed-test sheet already knows about, on this TV's own network.
 *
 * For each stream it reads the playlist (that is the latency figure), follows a master playlist
 * one or two hops to the real media playlist, then pulls the first few segments and reports how
 * many bytes per second that actually delivered. Same idea as the desktop speedprobe.py, minus
 * the searching: the sheet already knows which sources carry the show.
 */
object SpeedProbe {
    private const val TAG = "SpeedProbe"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    /**
     * [headroom] = 实测码率 / 这条流自己要求的码率（从 master 的 BANDWIDTH 读）。
     * 1.2 以下基本会卡；只看绝对 KB/s 会把"低码率流跑得快"误判成好源。
     */
    data class Speed(val ttfbMs: Int?, val kbps: Int?, val note: String = "", val headroom: Double? = null)

    private fun open(url: String, readMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = readMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }

    /** Whole playlist as text plus the time until its first bytes arrived. */
    private fun text(url: String): Pair<String, Int> {
        val started = System.nanoTime()
        val conn = open(url, 9000)
        try {
            conn.inputStream.use { ins ->
                val sb = StringBuilder()
                val buf = ByteArray(8192)
                var ttfb = 0
                while (sb.length < 256 * 1024) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    if (ttfb == 0) ttfb = ((System.nanoTime() - started) / 1_000_000).toInt()
                    sb.append(String(buf, 0, n, Charsets.UTF_8))
                }
                return sb.toString() to ttfb
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Read up to [limit] bytes of [url]; returns how many arrived. */
    private fun bytes(url: String, limit: Int): Int {
        val conn = open(url, 8000)
        try {
            conn.inputStream.use { ins ->
                val buf = ByteArray(32 * 1024)
                var total = 0
                while (total < limit) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                }
                return total
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Measure one stream. Never throws: a failure comes back as a note with no numbers. */
    fun measure(url: String): Speed {
        return try {
        var target = url
        var body = ""
        var ttfb = 0
        var hop = 0
        var bandwidthMbps = 0.0
        while (true) {
            val (t, ms) = text(target)
            if (hop == 0) ttfb = ms
            body = t
            if (bandwidthMbps == 0.0) {
                Regex("BANDWIDTH=([0-9]+)").find(t)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                    bandwidthMbps = it / 1_000_000.0
                }
            }
            if (hop >= 2 || !t.contains("#EXT-X-STREAM-INF")) break
            val next = t.lineSequence().map { it.trim() }
                .dropWhile { !it.startsWith("#EXT-X-STREAM-INF") }
                .drop(1)
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: break
            target = runCatching { URL(URL(target), next).toString() }.getOrNull() ?: break
            hop++
        }

        val segments = body.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(3)
            .toList()
        if (segments.isEmpty()) {
            return Speed(ttfb, null, if (body.contains("#EXTINF")) "列表为空" else "不是 m3u8")
        }

        var got = 0
        val started = System.nanoTime()
        for (seg in segments) {
            val segUrl = runCatching { URL(URL(target), seg).toString() }.getOrNull() ?: break
            got += runCatching { bytes(segUrl, 700 * 1024) }.getOrDefault(0)
            if ((System.nanoTime() - started) / 1_000_000 > 5000) break
        }
        val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
        if (got <= 0) return Speed(ttfb, null, "取不到分片")
        val kbps = (got * 1000L / ms / 1024).toInt()
        val measuredMbps = kbps * 8.0 / 1024.0
        val headroom = if (bandwidthMbps > 0.15) measuredMbps / bandwidthMbps else null
        Speed(ttfb, kbps, "", headroom)
    } catch (t: Throwable) {
        Log.d(TAG, "measure $url failed: ${t.javaClass.simpleName}: ${t.message}")
        Speed(null, null, when (t) {
            is java.net.SocketTimeoutException -> "超时"
            is java.net.UnknownHostException -> "域名解析失败"
            else -> "连不上"
        })
    }
    }

    /** Measure every entry concurrently; the result keeps the input order. */
    suspend fun measureAll(targets: List<Pair<String, String>>): Map<String, Speed> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                targets.map { (site, url) -> async { site to measure(url) } }.awaitAll().toMap()
            }
        }
}
