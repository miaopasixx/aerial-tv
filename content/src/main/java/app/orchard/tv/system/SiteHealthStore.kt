package app.orchard.tv.system

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 站点级健康画像（带 7 天时间衰减）。
 *
 * 按 `site.key` 长期记录各采集站的：
 * - 历史连通率（probe / segment 成败）
 * - 平均首包延迟 TTFB（ms）
 * - 实测分片吞吐速率（KB/s，与 [StreamVerdict] 同口径，换算 Mbps 为 `kbps * 8 / 1024`）
 * - 播中断流 / 供需比恶化次数
 *
 * 用于：
 * 1. 详情页进页即定默认源 & 竞速优先级；
 * 2. 播放期注册进 [HlsArbiter] 的多源排序；
 * 3. 后续第二阶段动态健康池的抽样与替补依据。
 */
object SiteHealthStore {
    private const val TAG = "SiteHealthStore"
    private const val FILE_NAME = "site_health.json"

    /** 7 天半衰期：7 天前的样本权重减半，新测结果更快主导排序。 */
    const val DECAY_HALF_LIFE_MS = 7L * 24 * 3600 * 1000L

    /** 超过 35 天未活跃且权重极低的条目自动清理。 */
    private const val PRUNE_AGE_MS = 35L * 24 * 3600 * 1000L
    private const val NEUTRAL_SCORE = 50.0

    data class Summary(
        val siteKey: String,
        val connectivity: Double,
        val avgTtfbMs: Int,
        val avgKbps: Int,
        val avgMbps: Double,
        val stallCount: Double,
        val samples: Double,
        val score: Double,
    )

    private data class Entry(
        var sw: Double = 0.0,
        var fw: Double = 0.0,
        var ts: Double = 0.0,
        var tw: Double = 0.0,
        var ks: Double = 0.0,
        var kw: Double = 0.0,
        var st: Double = 0.0,
        var updatedAt: Long = 0L,
    )

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    @Volatile private var loaded = false
    @Volatile private var loading = false
    @Volatile private var storageFile: File? = null
    @Volatile private var dirty = false
    @Volatile private var lastFlushAt = 0L

    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "site-health-io").apply { isDaemon = true }
    }

    /**
     * 首读一次 site_health.json。
     *
     * 关键：**读盘不在锁里做**。以前 readText + 解码包在 `synchronized(lock)` 里，
     * 而 [recordProbe] / [score] 也要拿同一把锁，于是首页并发拉站时几十个线程
     * 排队等一个文件读完——真机上实测堵过 4.4 秒，那就是「界面卡住」的直接来源。
     * 现在只让抢到标记的那一个线程去读盘，其他线程先用当前内存快照，毫秒级返回。
     */
    private fun ensureLoaded(context: Context?) {
        if (context == null) return
        val app = context.applicationContext ?: context
        val file = File(app.filesDir, FILE_NAME)
        if (loaded && storageFile == file) return
        synchronized(lock) {
            if (loaded && storageFile == file) return
            // 另一个线程正在读：别跟着排，本次用现有快照就够了。
            if (loading) return
            loading = true
            storageFile = file
        }
        try {
            if (file.exists()) {
                val decoded = runCatching { decodeJson(file.readText()) }
                    .onFailure { Log.w(TAG, "load site_health failed", it) }
                    .getOrNull()
                if (decoded != null) {
                    synchronized(lock) {
                        // 读盘期间可能已经有新样本来，只补缺的，不以磁盘档案覆盖内存。
                        for ((key, entry) in decoded) entries.putIfAbsent(key, entry)
                    }
                }
            }
            loaded = true
        } finally {
            loading = false
        }
    }

    private fun decayed(entry: Entry, nowMs: Long): Entry {
        val dt = (nowMs - entry.updatedAt).coerceAtLeast(0L)
        if (dt == 0L) return entry.copy()
        val factor = 0.5.pow(dt.toDouble() / DECAY_HALF_LIFE_MS.toDouble())
        return Entry(
            sw = entry.sw * factor,
            fw = entry.fw * factor,
            ts = entry.ts * factor,
            tw = entry.tw * factor,
            ks = entry.ks * factor,
            kw = entry.kw * factor,
            st = entry.st * factor,
            updatedAt = nowMs,
        )
    }

    /** 记录一次探测（QuickRace / StreamVerdict）。 */
    fun recordProbe(
        context: Context?,
        siteKey: String,
        ok: Boolean,
        ttfbMs: Int? = null,
        kbps: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (siteKey.isBlank()) return
        ensureLoaded(context)
        synchronized(lock) {
            val cur = entries[siteKey]?.let { decayed(it, nowMs) } ?: Entry(updatedAt = nowMs)
            if (ok) cur.sw += 1.0 else cur.fw += 1.0
            if (ttfbMs != null && ttfbMs > 0) {
                cur.ts += ttfbMs.toDouble()
                cur.tw += 1.0
            }
            if (kbps != null && kbps > 0) {
                cur.ks += kbps.toDouble()
                cur.kw += 1.0
            }
            cur.updatedAt = nowMs
            entries[siteKey] = cur
            scheduleFlush(immediate = true, nowMs = nowMs)
        }
    }

    /** 记录真实播片分片下载：单分片权重温和（0.35），既能实时跟进又不轻易抹掉历史。 */
    fun recordSegment(
        context: Context?,
        siteKey: String,
        ok: Boolean,
        kbps: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (siteKey.isBlank()) return
        ensureLoaded(context)
        synchronized(lock) {
            val cur = entries[siteKey]?.let { decayed(it, nowMs) } ?: Entry(updatedAt = nowMs)
            val w = if (ok) 0.35 else 1.0
            if (ok) cur.sw += w else cur.fw += w
            if (ok && kbps != null && kbps > 0) {
                cur.ks += kbps * 0.35
                cur.kw += 0.35
            }
            cur.updatedAt = nowMs
            entries[siteKey] = cur
            scheduleFlush(immediate = false, nowMs = nowMs)
        }
    }

    /** 记录一次断流 / 供需比恶化 / 切源。 */
    fun recordStall(
        context: Context?,
        siteKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (siteKey.isBlank()) return
        ensureLoaded(context)
        synchronized(lock) {
            val cur = entries[siteKey]?.let { decayed(it, nowMs) } ?: Entry(updatedAt = nowMs)
            cur.st += 1.0
            cur.fw += 0.5
            cur.updatedAt = nowMs
            entries[siteKey] = cur
            scheduleFlush(immediate = true, nowMs = nowMs)
        }
    }

    /** 读取单个站点的衰减后健康摘要；从未记录返回 null。 */
    fun summary(
        context: Context?,
        siteKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Summary? {
        if (siteKey.isBlank()) return null
        ensureLoaded(context)
        val e = synchronized(lock) {
            val raw = entries[siteKey] ?: return null
            if (nowMs - raw.updatedAt > PRUNE_AGE_MS) {
                entries.remove(siteKey)
                return null
            }
            decayed(raw, nowMs)
        }
        val samples = e.sw + e.fw
        if (samples < 0.01) return null
        val connectivity = (e.sw / samples).coerceIn(0.0, 1.0)
        val avgTtfb = if (e.tw > 0.01) (e.ts / e.tw).roundToInt() else 0
        val avgKbps = if (e.kw > 0.01) (e.ks / e.kw).roundToInt() else 0
        val avgMbps = avgKbps * 8.0 / 1024.0
        val score = computeScore(e, connectivity, avgTtfb, avgKbps)
        return Summary(
            siteKey = siteKey,
            connectivity = connectivity,
            avgTtfbMs = avgTtfb,
            avgKbps = avgKbps,
            avgMbps = avgMbps,
            stallCount = e.st,
            samples = samples,
            score = score,
        )
    }

    /** 0..100 健康分；未知站点返回中性分 50.0。 */
    fun score(
        context: Context?,
        siteKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Double = summary(context, siteKey, nowMs)?.score ?: NEUTRAL_SCORE

    private fun computeScore(e: Entry, connectivity: Double, avgTtfb: Int, avgKbps: Int): Double {
        // 贝叶斯平滑连通率：避免 1 次成功就满分、1 次偶发失败就永世翻不了身
        val smoothedConn = (e.sw + 1.0) / (e.sw + e.fw + 2.0)
        val connPart = 45.0 * smoothedConn
        val speedPart = if (e.kw > 0.01) {
            35.0 * (avgKbps / 2048.0).coerceIn(0.0, 1.0)
        } else {
            15.0 * connectivity
        }
        val ttfbPart = if (e.tw > 0.01) {
            20.0 * (1.0 - (avgTtfb / 3000.0).coerceIn(0.0, 1.0))
        } else {
            10.0 * connectivity
        }
        val stallPenalty = (e.st * 8.0).coerceAtMost(35.0)
        return (connPart + speedPart + ttfbPart - stallPenalty).coerceIn(0.0, 100.0)
    }

    /** 结合健康分与集数完整度做初始排序（第一、二阶段通用）。 */
    fun <T> sortByHealth(
        context: Context?,
        items: List<T>,
        keyOf: (T) -> String,
        episodesOf: (T) -> Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<T> {
        if (items.size <= 1) return items
        val maxEps = items.maxOfOrNull(episodesOf)?.coerceAtLeast(1) ?: 1
        return items.sortedByDescending { item ->
            val health = score(context, keyOf(item), nowMs)
            val completeness = episodesOf(item).toDouble() / maxEps.toDouble()
            health + completeness * 25.0
        }
    }

    private fun scheduleFlush(immediate: Boolean, nowMs: Long) {
        val file = storageFile ?: return
        dirty = true
        if (!immediate && nowMs - lastFlushAt < 5_000L) return
        lastFlushAt = nowMs
        val payload = synchronized(lock) {
            if (!dirty) return
            dirty = false
            encodeJson(entries)
        }
        writer.execute { writeAtomic(file, payload) }
    }

    fun flushSync(context: Context? = null) {
        ensureLoaded(context)
        val file = storageFile ?: return
        val payload = synchronized(lock) {
            dirty = false
            encodeJson(entries)
        }
        writeAtomic(file, payload)
    }

    fun loadFileForTest(file: File) {
        synchronized(lock) {
            storageFile = file
            loaded = true
            entries.clear()
            if (file.exists()) entries.putAll(decodeJson(file.readText()))
        }
    }

    fun resetMemoryForTest() {
        synchronized(lock) {
            entries.clear()
            dirty = false
            loaded = false
            storageFile = null
        }
    }

    fun clear(context: Context? = null) {
        synchronized(lock) {
            entries.clear()
            dirty = false
            if (context != null) {
                val app = context.applicationContext ?: context
                File(app.filesDir, FILE_NAME).delete()
            } else {
                storageFile?.delete()
            }
            loaded = false
            storageFile = null
        }
    }

    private fun writeAtomic(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "write site_health failed", it) }
    }

    // ---------- 无依赖 JSON 编解码（纯 JVM 单测与 Android 共用） ----------

    private fun encodeJson(map: Map<String, Entry>): String {
        val sb = StringBuilder()
        sb.append('[')
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"k\":\"").append(escape(k)).append('"')
            sb.append(",\"sw\":").append(fmt(v.sw))
            sb.append(",\"fw\":").append(fmt(v.fw))
            sb.append(",\"ts\":").append(fmt(v.ts))
            sb.append(",\"tw\":").append(fmt(v.tw))
            sb.append(",\"ks\":").append(fmt(v.ks))
            sb.append(",\"kw\":").append(fmt(v.kw))
            sb.append(",\"st\":").append(fmt(v.st))
            sb.append(",\"at\":").append(v.updatedAt)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun decodeJson(text: String): Map<String, Entry> {
        val out = HashMap<String, Entry>()
        val objRegex = Regex("\\{([^}]*)\\}")
        val keyRegex = Regex("\"k\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        fun num(body: String, field: String): Double =
            Regex("\"$field\"\\s*:\\s*([-0-9.eE]+)").find(body)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        fun lng(body: String, field: String): Long =
            Regex("\"$field\"\\s*:\\s*(-?[0-9]+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        for (m in objRegex.findAll(text)) {
            val body = m.groupValues[1]
            val rawKey = keyRegex.find(body)?.groupValues?.get(1) ?: continue
            val key = unescape(rawKey)
            if (key.isBlank()) continue
            out[key] = Entry(
                sw = num(body, "sw"),
                fw = num(body, "fw"),
                ts = num(body, "ts"),
                tw = num(body, "tw"),
                ks = num(body, "ks"),
                kw = num(body, "kw"),
                st = num(body, "st"),
                updatedAt = lng(body, "at"),
            )
        }
        return out
    }

    private fun fmt(d: Double): String = String.format(java.util.Locale.US, "%.4f", d)

    private fun escape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }

    private fun unescape(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    else -> append(n)
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }
}
