package app.orchard.tv.system

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Will this stream keep up for the whole episode, or only at the start?
 *
 * [SpeedProbe] reports an average over the first few seconds, and averages hide the thing that
 * actually causes a spinner: a source that is fast now and slower later. What a player needs is
 * that downloads keep arriving at least as fast as playback consumes them.
 *
 * Supports two-stage probing:
 * 1. [quickCheck]: lightweight 1~2.5s screening (m3u8 + head of first segment) for instant startup.
 * 2. [check]: 3-point supply/demand verification (start, middle, end) for full-episode certainty.
 */
object StreamVerdict {
    private const val TAG = "StreamVerdict"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    /** 绿=全程供得上；黄=能播但没余量，晚高峰可能抖；红=必然越播越干。 */
    enum class Grade { GREEN, AMBER, RED }

    /**
     * @param ratio    这一段里「素材秒数 ÷ 下载耗时」，>1 才追得上播放
     * @param worst    该段最差单个分片的比值，用来看有没有瞬间断档
     * @param kbps     实测字节速率，给面板显示
     */
    data class Check(
        val at: String,
        val ratio: Double,
        val worst: Double,
        val kbps: Int,
        val note: String = "",
    )

    data class Verdict(
        val grade: Grade,
        val checks: List<Check>,
        val reason: String,
        val quick: Boolean = false,
        val ttfbMs: Int = 0,
    ) {
        /** 最紧的那一点，用来排序。 */
        val floor: Double get() = checks.minOfOrNull { it.ratio } ?: 0.0
        val kbps: Int get() = checks.map { it.kbps }.filter { it > 0 }.minOrNull() ?: 0
    }

    private fun open(url: String, connectMs: Int, readMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }

    private data class Playlist(
        val segments: List<String>,
        val durations: List<Double>,
        val ttfbMs: Int = 0,
        val bandwidthBps: Double = 0.0,
    )

    /** 读 m3u8；主播放列表挑码率最高的一路（最吃带宽的那一路才该被验）。 */
    private fun load(url: String, connectMs: Int = 6000, readMs: Int = 9000, job: Job? = null): Playlist? {
        var target = url
        var hops = 0
        var firstTtfb = 0
        var declaredBandwidth = 0.0
        while (hops < 4) {
            if (job != null && !job.isActive) return null
            val started = System.nanoTime()
            var ttfb = 0
            val text = runCatching {
                val conn = open(target, connectMs, readMs)
                val cancelHandle = job?.invokeOnCompletion { runCatching { conn.disconnect() } }
                try {
                    if (conn.responseCode !in 200..299) return null
                    ttfb = ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1)
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    cancelHandle?.dispose()
                    runCatching { conn.disconnect() }
                }
            }.onFailure {
                if (it !is CancellationException) Log.d(TAG, "playlist read failed ($target): ${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull() ?: return null

            if (hops == 0) firstTtfb = ttfb

            if (!text.contains("#EXTINF")) {
                var bestBand = -1.0
                var pick: String? = null
                var pending = 0.0
                for (line in text.lineSequence().map { it.trim() }) {
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        pending = Regex("BANDWIDTH=([0-9]+)").find(line)
                            ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                    } else if (line.isNotEmpty() && !line.startsWith("#")) {
                        if (pending >= bestBand) { bestBand = pending; pick = line }
                    }
                }
                if (bestBand > 0) declaredBandwidth = bestBand
                val next = pick ?: return null
                target = runCatching { URL(URL(target), next).toString() }.getOrNull() ?: return null
                hops++
                continue
            }
            val segs = ArrayList<String>()
            val durs = ArrayList<Double>()
            var dur = 0.0
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.startsWith("#EXTINF:")) {
                    dur = t.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                } else if (t.isNotEmpty() && !t.startsWith("#")) {
                    val abs = runCatching { URL(URL(target), t).toString() }.getOrNull() ?: continue
                    segs += abs
                    durs += if (dur > 0) dur else 4.0
                    dur = 0.0
                }
            }
            if (segs.isEmpty()) return null
            return Playlist(segs, durs, ttfbMs = firstTtfb, bandwidthBps = declaredBandwidth)
        }
        return null
    }

    private data class PullResult(val bytes: Long, val ms: Long, val contentLength: Long)

    /** 拉一个分片（支持上限字节数与时间预算，取消时立刻 disconnect）。 */
    private fun pull(
        url: String,
        maxBytes: Long = 8L * 1024 * 1024,
        connectMs: Int = 6000,
        readMs: Int = 15_000,
        deadlineMs: Long = 0L,
        job: Job? = null,
    ): PullResult {
        if (job != null && !job.isActive) return PullResult(0L, 1L, -1L)
        val started = System.nanoTime()
        val conn = runCatching { open(url, connectMs, readMs) }.getOrNull() ?: return PullResult(0L, 1L, -1L)
        val cancelHandle = job?.invokeOnCompletion { runCatching { conn.disconnect() } }
        val cl = runCatching { conn.contentLengthLong }.getOrDefault(-1L)
        var total = 0L
        try {
            if (conn.responseCode !in 200..299) {
                val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
                return PullResult(0L, ms, -1L)
            }
            val len = conn.contentLengthLong
            conn.inputStream.use { ins ->
                val buf = ByteArray(32 * 1024)
                while (total < maxBytes) {
                    if (job != null && !job.isActive) break
                    if (deadlineMs > 0L && System.currentTimeMillis() >= deadlineMs && total > 0L) break
                    val want = minOf(buf.size.toLong(), maxBytes - total).toInt()
                    val n = ins.read(buf, 0, want)
                    if (n <= 0) break
                    total += n
                }
            }
            val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
            return PullResult(total, ms, len)
        } catch (t: Throwable) {
            if (t !is CancellationException) Log.d(TAG, "pull failed ($url) got=$total/$cl: ${t.javaClass.simpleName}: ${t.message}")
            val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
            return PullResult(0L, ms, -1L)
        } finally {
            cancelHandle?.dispose()
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 第一段：极速初筛（目标 1~2.5 秒）。
     *
     * 只拉 m3u8 列表 + 第一个分片的前 [maxBytes]（默认 384 KB）或到时间上限为止。
     * 用于详情页刚进入时的并发快速竞速，避免用户盯着「待验」苦等 20 秒。
     */
    suspend fun quickCheck(
        url: String,
        maxBytes: Int = 384 * 1024,
        timeoutMs: Long = 2_500L,
    ): Verdict = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        if (!url.contains(".m3u8", ignoreCase = true)) {
            return@withContext Verdict(Grade.RED, emptyList(), "需解析，播不了", quick = true)
        }
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(800L)
        val readCap = timeoutMs.toInt().coerceIn(800, 3000)
        val pl = load(url, connectMs = 1800, readMs = readCap, job = job)
            ?: return@withContext Verdict(Grade.RED, emptyList(), "拿不到播放列表", quick = true)
        if (!isActive) return@withContext Verdict(Grade.RED, emptyList(), "已取消", quick = true)

        val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(600L)
        val firstDur = pl.durations.firstOrNull()?.takeIf { it > 0 } ?: 4.0
        val res = pull(
            url = pl.segments.first(),
            maxBytes = maxBytes.toLong(),
            connectMs = 1800,
            readMs = remain.toInt().coerceIn(600, 2500),
            deadlineMs = deadline,
            job = job,
        )
        if (res.bytes <= 0L) {
            return@withContext Verdict(
                Grade.RED, emptyList(), "拉不到分片", quick = true, ttfbMs = pl.ttfbMs,
            )
        }
        val kbps = (res.bytes * 1000L / res.ms / 1024L).toInt()
        val ratio = estimateQuickRatio(
            gotBytes = res.bytes,
            elapsedMs = res.ms,
            segDurSec = firstDur,
            contentLength = res.contentLength,
            bandwidthBps = pl.bandwidthBps,
            maxBytes = maxBytes.toLong(),
        )
        val grade = when {
            ratio < 0.85 || kbps < 120 -> Grade.RED
            ratio < 1.3 || kbps < 380 -> Grade.AMBER
            else -> Grade.GREEN
        }
        val check = Check(at = "初筛", ratio = ratio, worst = ratio, kbps = kbps)
        val reason = when (grade) {
            Grade.GREEN -> "${speed(kbps)} · 极速"
            Grade.AMBER -> "${speed(kbps)} · 可播"
            Grade.RED -> "${speed(kbps)} · 较慢"
        }
        Verdict(grade, listOf(check), reason, quick = true, ttfbMs = pl.ttfbMs)
    }

    internal fun estimateQuickRatio(
        gotBytes: Long,
        elapsedMs: Long,
        segDurSec: Double,
        contentLength: Long,
        bandwidthBps: Double,
        maxBytes: Long,
    ): Double {
        val sec = (elapsedMs / 1000.0).coerceAtLeast(0.001)
        val kbps = (gotBytes / 1024.0) / sec
        // 1) 整个分片已下完（或服务器给了准确 Content-Length），直接算真实供需比
        if (gotBytes < maxBytes) {
            return (segDurSec.coerceAtLeast(1.0) / sec)
        }
        if (contentLength > 0L && segDurSec > 0.0) {
            val streamKbps = (contentLength / 1024.0) / segDurSec
            return kbps / streamKbps.coerceAtLeast(100.0)
        }
        // 2) 主列表声明了 BANDWIDTH 时按声明码率折算
        if (bandwidthBps > 64_000.0) {
            val reqKbps = bandwidthBps / 8.0 / 1024.0
            return kbps / reqKbps.coerceAtLeast(100.0)
        }
        // 3) 未声明码率时，以常规 1080p 均值（~350 KB/s ≈ 2.8 Mbps）作为参考基线
        return kbps / 350.0
    }

    /** 拉 [count] 个分片，算出一段的供需比。 */
    private fun sample(pl: Playlist, from: Int, count: Int, label: String, job: Job?): Check {
        val start = from.coerceIn(0, (pl.segments.size - 1).coerceAtLeast(0))
        val end = (start + count).coerceAtMost(pl.segments.size)
        if (end <= start) {
            return Check(label, 0.0, 0.0, 0, "没有分片")
        }
        var wanted = 0.0
        var spent = 0.0
        var bytes = 0L
        var millis = 0L
        var worst = 99.0
        var missed = 0
        for (i in start until end) {
            if (job != null && !job.isActive) break
            val dur = pl.durations[i]
            val res = pull(pl.segments[i], job = job)
            wanted += dur
            if (res.bytes <= 0L) {
                missed++
                // 拿不到就按耗掉整段时长算：这段等于完全没供上
                spent += dur
                worst = 0.0
                continue
            }
            spent += res.ms / 1000.0
            bytes += res.bytes
            millis += res.ms
            worst = minOf(worst, dur / (res.ms / 1000.0).coerceAtLeast(0.001))
        }
        if (bytes <= 0L) worst = 0.0
        val ratio = if (spent > 0) wanted / spent else 0.0
        val kbps = if (millis > 0) (bytes * 1000L / millis / 1024L).toInt() else 0
        return Check(
            at = label,
            ratio = ratio,
            worst = worst,
            kbps = kbps,
            note = if (missed > 0) "$missed 个分片拉不到" else "",
        )
    }

    /**
     * 验一条流。串行执行，别让几个采样点互相抢带宽把结果测虚低。
     *
     * @param count 每个采样点拉几个分片（默认 6，约 20–30 秒素材）
     * @param rounds 每个采样点重复几轮，取最差（默认 2）
     * @param budgetMs 时间预算，0 表示不限。详情页列表用它兜底。
     */
    suspend fun check(
        url: String,
        count: Int = 6,
        rounds: Int = 2,
        budgetMs: Long = 0L,
    ): Verdict = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val startedAt = System.currentTimeMillis()
        fun overBudget(): Boolean =
            budgetMs > 0 && System.currentTimeMillis() - startedAt > budgetMs
        if (!url.contains(".m3u8")) {
            return@withContext Verdict(Grade.RED, emptyList(), "这个源不给直连地址")
        }
        val pl = load(url, job = job) ?: return@withContext Verdict(Grade.RED, emptyList(), "拿不到播放列表")
        val total = pl.segments.size
        // 分片太少说明这不是正常连续剧切片，验开头就够
        val points = if (total <= count * 2) listOf(0 to "起") else listOf(
            0 to "起",
            (total / 2 - count / 2).coerceAtLeast(0) to "中",
            (total - count).coerceAtLeast(0) to "末",
        )
        val checks = ArrayList<Check>(points.size)
        for ((from, label) in points) {
            if (!isActive || overBudget()) break
            var tightest: Check? = null
            for (r in 0 until rounds.coerceAtLeast(1)) {
                if (!isActive) break
                val one = sample(pl, from, count, label, job)
                if (tightest == null || one.ratio < tightest!!.ratio) tightest = one
                if (tightest!!.kbps <= 0) break   // 已经确认拉不到，不用再试
                if (r < rounds - 1) delay(400)
            }
            if (tightest != null) checks += tightest
            delay(200)
        }
        if (checks.isEmpty()) {
            return@withContext Verdict(Grade.RED, emptyList(), "验速超时", ttfbMs = pl.ttfbMs)
        }
        val dead = checks.firstOrNull { it.kbps <= 0 || it.ratio <= 0.0 }
        if (dead != null) {
            return@withContext Verdict(
                Grade.RED, checks, "${dead.at}段拉不到分片", ttfbMs = pl.ttfbMs,
            )
        }
        val hard = checks.filter { it.at != "末" }.ifEmpty { checks }
        val tight = hard.minByOrNull { it.ratio }!!
        val tail = checks.firstOrNull { it.at == "末" }
        val grade = when {
            tight.ratio < 0.85 -> Grade.RED
            tight.ratio < 1.3 -> Grade.AMBER
            else -> Grade.GREEN
        }
        val slowest = checks.map { it.kbps }.filter { it > 0 }.minOrNull() ?: 0
        val reason = when (grade) {
            Grade.RED -> "${speed(slowest)} · 跟不上"
            Grade.AMBER -> "${speed(slowest)} · 可能卡"
            else -> buildString {
                append("${speed(slowest)} · 全程够")
                if (tail != null && tail.ratio < 1.0) append("，片尾慢")
            }
        }
        Verdict(grade, checks, reason, quick = false, ttfbMs = pl.ttfbMs)
    }

    /** 下载速度，人话：小于 1 MB/s 报 KB/s，免得出现「0.4 MB/s」还要在脑子里换算。 */
    fun speed(kbps: Int): String = when {
        kbps <= 0 -> "0 KB/s"
        kbps >= 1024 -> String.format(java.util.Locale.US, "%.1f MB/s", kbps / 1024.0)
        else -> "$kbps KB/s"
    }
}
