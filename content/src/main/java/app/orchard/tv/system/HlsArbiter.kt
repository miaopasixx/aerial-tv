package app.orchard.tv.system

import android.content.Context
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The arbiter behind `/hls/…`: one episode, several upstreams, and a running bet on which one is
 * least likely to stall.
 *
 * Segments are addressed by *time*, not by index, because two sites slice the same episode
 * differently -- after a swap the position is matched to whichever segment covers it.
 *
 * Only plain TS playlists are arbitrated: an fMP4 stream carries an `#EXT-X-MAP` initialisation
 * segment, and AES-128 encrypted streams bind keys to segments -- neither is swapped mid-stream
 * at the proxy layer (instead [PlayerActivity] performs a seek-preserving player failover).
 */
object HlsArbiter {
    private const val TAG = "HlsArbiter"

    /** 滑窗供需比监测参数：最近 4 个真实网络分片，低于 1.1 视为供不上播放消耗。 */
    internal const val WINDOW_SIZE = 4
    internal const val RATIO_THRESHOLD = 1.1
    private const val PREEMPT_COOLDOWN_MS = 4_000L
    private const val FAIL_COOLDOWN_MS = 1_500L
    private const val TRACK_COOLDOWN_MS = 30_000L

    data class Seg(val url: String, val start: Double, val dur: Double)

    data class Candidate(
        val siteKey: String,
        val siteName: String,
        val url: String,
    )

    data class TrackSummary(
        val siteKey: String,
        val label: String,
        val active: Boolean,
        val ok: Boolean,
        val encrypted: Boolean,
        val lastKbps: Int,
        val windowRatio: Double,
        val switched: Int,
    )

    class Track(
        val url: String,
        val label: String,
        val siteKey: String = "",
    ) {
        @Volatile var segs: List<Seg> = emptyList()
        @Volatile var target: Double = 6.0
        @Volatile var ok: Boolean = true

        /** 分辨率+编码。跨源切换只允许在同一签名之间，否则解码器认不了，画面会黑。 */
        @Volatile var signature: String = ""

        /**
         * AES-128 加密流：这类采集站几乎全用 `#EXT-X-KEY:METHOD=AES-128` 把分片加密。
         * 不把这条带着，播放器拿到的就是密文，报「Cannot find sync byte」。
         */
        @Volatile var keyMethod: String = ""
        @Volatile var keyUri: String = ""
        @Volatile var keyIv: String = ""

        /** 实时滑窗供需比状态（仅统计真实网络下载分片，不计入磁盘缓存命中）。 */
        internal val window = ArrayDeque<Pair<Double, Double>>(WINDOW_SIZE)
        @Volatile var lastKbps: Int = 0
        @Volatile var lastRatio: Double = 0.0
        @Volatile var windowRatio: Double = 0.0
        @Volatile var consecutiveSlow: Int = 0
        @Volatile var cooldownUntil: Long = 0L
    }

    class Session(val id: String, val show: String, val index: Int) {
        val tracks = CopyOnWriteArrayList<Track>()
        @Volatile var active: Int = 0
        val switched = AtomicInteger(0)
        @Volatile var lastReason: String = ""
        @Volatile var lastSwitchAt: Long = 0
        @Volatile var served: Long = 0
        @Volatile var locked: Boolean = false
        @Volatile var seeded: Boolean = false

        /** 第一条上游的分片时间轴：客户端要的第 k 个分片，用它换算成"播到第几秒"。 */
        @Volatile var base: List<Seg> = emptyList()
    }

    private data class SeedSpec(
        val primaryKey: String,
        val primaryName: String,
        val candidates: List<Candidate>,
        val locked: Boolean,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val pendingSeeds = ConcurrentHashMap<String, SeedSpec>()

    /** 应用上下文：预取和落盘都要用它。由 [ConfigServer.start] 注入，避免在 object 里存 Activity。 */
    @Volatile var app: Context? = null

    /**
     * 分片地址的主机部分。Aerial 用 9998，独立的播放器用 9990；由 [ConfigServer.start] 在启动时设好。
     */
    @Volatile var host: String = "http://127.0.0.1:9998"

    private fun httpGet(url: String, maxBytes: Int): Pair<ByteArray, String?>? = runCatching {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "okhttp/3.15")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { ins ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (buf.size() < maxBytes) {
                    val n = ins.read(chunk)
                    if (n <= 0) break
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray() to conn.contentType
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d(TAG, "get failed ${it.javaClass.simpleName}") }.getOrNull()

    private fun resolve(base: String, ref: String): String =
        runCatching { java.net.URI(base).resolve(ref).toString() }.getOrDefault(ref)

    /** Read a media playlist into timed segments; false when it is not arbitrable. */
    fun loadTrack(track: Track): Boolean {
        var url = track.url
        var hops = 0
        while (hops < 3) {
            val got = httpGet(url, 4 * 1024 * 1024) ?: return false
            val text = String(got.first, Charsets.UTF_8)
            if (!text.contains("#EXTINF")) {
                var inf = ""
                var variant: String? = null
                for (line in text.lineSequence().map { it.trim() }) {
                    if (line.startsWith("#EXT-X-STREAM-INF")) inf = line
                    else if (line.isNotEmpty() && !line.startsWith("#")) { variant = line; break }
                }
                val v = variant ?: return false
                val res = Regex("RESOLUTION=([0-9x]+)").find(inf)?.groupValues?.get(1) ?: ""
                val codec = Regex("CODECS=\"([^\"]+)\"").find(inf)?.groupValues?.get(1) ?: ""
                if (track.signature.isEmpty()) track.signature = "$res/$codec"
                url = resolve(url, v)
                hops++
                continue
            }
            if (text.contains("#EXT-X-MAP")) {
                Log.i(TAG, "fMP4 playlist, not arbitrable: ${track.url.take(60)}")
                return false
            }
            val segs = ArrayList<Seg>()
            var start = 0.0
            var dur = 0.0
            var target = 6.0
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.startsWith("#EXT-X-TARGETDURATION:")) {
                    target = t.substringAfter(':').toDoubleOrNull() ?: target
                } else if (t.startsWith("#EXT-X-KEY:")) {
                    val attrs = t.substringAfter(':')
                    val method = Regex("METHOD=([^,\"]+)").find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
                    val ref = Regex("URI=\"([^\"]+)\"").find(attrs)?.groupValues?.get(1)
                    val iv = Regex("IV=([^,\"]+)").find(attrs)?.groupValues?.get(1).orEmpty()
                    if (method.isNotEmpty() && method != "NONE" && ref != null) {
                        track.keyMethod = method
                        track.keyUri = resolve(url, ref)
                        track.keyIv = iv
                    }
                } else if (t.startsWith("#EXTINF:")) {
                    dur = t.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                } else if (t.isNotEmpty() && !t.startsWith("#")) {
                    segs += Seg(resolve(url, t), start, if (dur > 0) dur else 0.0)
                    start += dur
                    dur = 0.0
                }
            }
            if (segs.isEmpty()) return false
            track.segs = segs
            track.target = target.coerceAtLeast(1.0)
            return true
        }
        return false
    }

    /**
     * 预注册本集已知的全部同片可播源（按健康度排好序）。
     *
     * 详情页或后台已经搜全了各站分集，直接喂进来即可：
     * 后台线程只解析备用源的 m3u8 元数据与 `signature` 匹配，绝不盲目并发拉分片；
     * 同时免去再次调 [ShowProbe] 重搜全网 29 个站。
     */
    fun seed(
        id: String,
        primarySiteKey: String = "",
        primarySiteName: String = "",
        candidates: List<Candidate>,
        locked: Boolean = false,
    ) {
        val spec = SeedSpec(primarySiteKey, primarySiteName, candidates, locked)
        pendingSeeds[id] = spec
        val existing = sessions[id] ?: return
        existing.locked = locked
        if (candidates.isNotEmpty()) {
            existing.seeded = true
            seedTracksAsync(existing, candidates)
        }
    }

    fun setLocked(id: String, locked: Boolean) {
        pendingSeeds[id]?.let { pendingSeeds[id] = it.copy(locked = locked) }
        sessions[id]?.locked = locked
    }

    fun open(id: String, show: String, index: Int, first: String): Session {
        sessions[id]?.let { existing ->
            pendingSeeds.remove(id)?.let { spec ->
                existing.locked = spec.locked
                if (spec.candidates.isNotEmpty()) {
                    existing.seeded = true
                    seedTracksAsync(existing, spec.candidates)
                }
            }
            return existing
        }
        val spec = pendingSeeds.remove(id)
        val session = Session(id, show, index).apply {
            locked = spec?.locked ?: false
            seeded = spec?.candidates?.isNotEmpty() == true
        }
        val primaryName = spec?.primaryName?.takeIf { it.isNotBlank() } ?: "上游1"
        val primaryKey = spec?.primaryKey.orEmpty()
        val track = Track(first, primaryName, primaryKey)
        if (loadTrack(track)) {
            session.tracks += track
            session.base = track.segs
        }
        sessions[id] = session
        if (spec != null && spec.candidates.isNotEmpty() && session.base.isNotEmpty()) {
            seedTracksAsync(session, spec.candidates)
        }
        return session
    }

    private fun seedTracksAsync(session: Session, candidates: List<Candidate>) {
        // 加密流密钥与分片强绑定，跨源切会花屏，没必要把其他站 m3u8 全解析一遍
        if (activeTrack(session)?.keyUri?.isNotBlank() == true) return
        Thread({
            val have = session.tracks.map { it.url }.toHashSet()
            var added = 0
            for (c in candidates) {
                if (session.tracks.size >= 8) break
                if (c.url in have || !c.url.contains(".m3u8", ignoreCase = true)) continue
                val t = Track(c.url, c.siteName.ifBlank { c.siteKey }, c.siteKey)
                if (loadTrack(t)) {
                    have += c.url
                    session.tracks += t
                    added++
                }
            }
            if (added > 0) {
                Log.i(TAG, "session ${session.id}: seeded +$added tracks (total ${session.tracks.size})")
            }
        }, "hls-seed").apply { isDaemon = true }.start()
    }

    /** 后台补齐候选上游（仅在没有预设多源时兜底，如 TVBox 或外部直启）。 */
    fun discover(context: Context, session: Session, onReady: (List<Track>) -> Unit) {
        if (session.seeded) return
        session.seeded = true
        Thread({
            val found = runCatching {
                kotlinx.coroutines.runBlocking { ShowProbe.episodeSources(context, session.show, session.index) }
            }.getOrDefault(emptyList())
            val ordered = SiteHealthStore.sortByHealth(
                context = context,
                items = found,
                keyOf = { it.first },
                episodesOf = { 1 },
            )
            val have = session.tracks.map { it.url }.toHashSet()
            val added = ArrayList<Track>()
            for ((key, url) in ordered) {
                if (url in have) continue
                if (!url.contains(".m3u8")) continue
                val t = Track(url, key, key)
                if (loadTrack(t)) {
                    have += url
                    session.tracks += t
                    added += t
                }
                if (session.tracks.size >= 6) break
            }
            Log.i(TAG, "session ${session.id}: ${session.tracks.size} upstreams (+${added.size})")
            onReady(added)
        }, "hls-discover").apply { isDaemon = true }.start()
    }

    private fun activeTrack(s: Session): Track? = s.tracks.getOrNull(s.active)

    fun playlist(s: Session): String {
        val track = activeTrack(s) ?: return ""
        val builder = StringBuilder()
        builder.append("#EXTM3U").append('\n')
        builder.append("#EXT-X-VERSION:3").append('\n')
        builder.append("#EXT-X-PLAYLIST-TYPE:VOD").append('\n')
        builder.append("#EXT-X-TARGETDURATION:").append(track.target.toInt() + 1).append('\n')
        builder.append("#EXT-X-MEDIA-SEQUENCE:0").append('\n')
        if (track.keyUri.isNotBlank()) {
            builder.append("#EXT-X-KEY:METHOD=").append(track.keyMethod)
                .append(",URI=\"").append(host).append("/hls/seg?u=").append(Args.encode(track.keyUri)).append('\"')
            if (track.keyIv.isNotBlank()) builder.append(",IV=").append(track.keyIv)
            builder.append('\n')
        }
        for (i in s.base.indices) {
            builder.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", s.base[i].dur)).append(",").append('\n')
            builder.append(host).append("/hls/seg?s=").append(s.id).append("&k=").append(i).append('\n')
        }
        builder.append("#EXT-X-ENDLIST").append('\n')
        return builder.toString()
    }

    /** 第 k 个分片对应的播放时间（以第一条上游的时间轴为准）。 */
    private fun position(s: Session, k: Int): Double = s.base.getOrNull(k)?.start ?: 0.0

    private fun indexAt(track: Track, pos: Double): Int {
        val segs = track.segs
        if (segs.isEmpty()) return 0
        var lo = 0
        var hi = segs.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (segs[mid].start <= pos) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    /**
     * 记录单个真实网络分片的耗时与时长，更新滑窗供需比。
     *
     * 返回 true 表示主源连续出现供需比恶化（< 1.1），应在缓冲耗尽前静默切往兼容备线。
     */
    internal fun recordWindowSample(
        track: Track,
        durSec: Double,
        spentMs: Long,
        bytes: Int,
    ): Boolean {
        val safeDur = durSec.coerceAtLeast(1.0)
        val spentSec = (spentMs / 1000.0).coerceAtLeast(0.05)
        val segRatio = safeDur / spentSec
        val kbps = (bytes.toLong() * 1000L / spentMs.coerceAtLeast(1L) / 1024L).toInt()
        return synchronized(track.window) {
            track.lastKbps = kbps
            track.lastRatio = segRatio
            if (track.window.size >= WINDOW_SIZE) track.window.removeFirst()
            track.window.addLast(safeDur to spentSec)

            var sumDur = 0.0
            var sumSpent = 0.0
            for ((d, sp) in track.window) {
                sumDur += d
                sumSpent += sp
            }
            track.windowRatio = if (sumSpent > 0.0) sumDur / sumSpent else segRatio
            if (segRatio < RATIO_THRESHOLD) {
                track.consecutiveSlow++
            } else {
                track.consecutiveSlow = 0
            }
            (track.consecutiveSlow >= 2 && track.windowRatio < RATIO_THRESHOLD) ||
                (track.window.size >= 3 && track.windowRatio < RATIO_THRESHOLD)
        }
    }

    private fun resetWindow(track: Track) {
        synchronized(track.window) {
            track.window.clear()
            track.consecutiveSlow = 0
            track.windowRatio = 0.0
        }
    }

    /** 校验一条备线是否允许代理层分片级热切。 */
    internal fun isCompatible(
        active: Track?,
        candidate: Track,
        baseCount: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!candidate.ok || candidate.segs.isEmpty()) return false
        if (nowMs < candidate.cooldownUntil) return false
        // 加密流（主或备）绝不在代理层跨源强切
        if (active?.keyUri?.isNotBlank() == true || candidate.keyUri.isNotBlank()) return false
        val mine = active?.signature.orEmpty()
        if (mine.isNotEmpty() && candidate.signature.isNotEmpty() && candidate.signature != mine) return false
        val diff = kotlin.math.abs(candidate.segs.size - baseCount)
        return diff <= 2 || diff <= baseCount / 50
    }

    /** 换到下一条兼容候选，返回是否成功。 */
    internal fun switchTo(
        s: Session,
        pos: Double,
        reason: String,
        preemptive: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (s.locked) {
            Log.i(TAG, "session ${s.id}: 已锁定当前源，跳过换源 ($reason)")
            return false
        }
        if (s.tracks.size < 2) return false
        val active = activeTrack(s)
        if (active?.keyUri?.isNotBlank() == true) {
            Log.i(TAG, "session ${s.id}: 加密流不中途换源 ($reason)")
            return false
        }
        val minCooldown = if (preemptive) PREEMPT_COOLDOWN_MS else FAIL_COOLDOWN_MS
        if (nowMs - s.lastSwitchAt < minCooldown) return false

        val baseCount = s.base.size
        val candidates = s.tracks.indices
            .filter { it != s.active && isCompatible(active, s.tracks[it], baseCount, nowMs) }
            .sortedByDescending { idx ->
                val t = s.tracks[idx]
                SiteHealthStore.score(app, t.siteKey, nowMs)
            }

        val next = candidates.firstOrNull() ?: return false
        val nextTrack = s.tracks[next]
        if (active != null && preemptive) {
            active.cooldownUntil = nowMs + TRACK_COOLDOWN_MS
            resetWindow(active)
        }
        s.active = next
        s.switched.incrementAndGet()
        s.lastReason = reason
        s.lastSwitchAt = nowMs
        Log.i(
            TAG,
            "session ${s.id} switched to ${nextTrack.label} at ${"%.1f".format(pos)}s " +
                "(segs ${nextTrack.segs.size} vs ${s.base.size}, $reason)",
        )
        return true
    }

    /**
     * 第 k 个分片。先查 [DiscCache]——命中就不走网络。
     * 真实下载后实时计入滑窗供需比与 [SiteHealthStore]；连续恶化时静默切到兼容备线。
     */
    fun segment(session: Session, k: Int): ByteArray? {
        val pos = position(session, k)
        var attempts = 0
        while (attempts < 5) {
            attempts++
            val track = activeTrack(session) ?: return null
            val seg = track.segs.getOrNull(indexAt(track, pos)) ?: return null
            val cached = DiscCache.get(seg.url)
            if (cached != null) {
                session.served += cached.length()
                return cached.readBytes()
            }
            val started = System.currentTimeMillis()
            val got = httpGet(seg.url, 16 * 1024 * 1024)
            val ms = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            val bytes = got?.first
            if (bytes != null && bytes.size > 1024) {
                session.served += bytes.size.toLong()
                val ctx = app
                if (ctx != null) DiscCache.put(seg.url, bytes, ctx)

                val dur = if (seg.dur > 0.1) seg.dur else track.target
                val deteriorated = recordWindowSample(track, dur, ms, bytes.size)
                SiteHealthStore.recordSegment(ctx, track.siteKey, ok = true, kbps = track.lastKbps)
                if (deteriorated && !session.locked) {
                    val switched = switchTo(
                        session,
                        pos,
                        "滑窗供需比恶化 (${"%.2f".format(track.windowRatio)})",
                        preemptive = true,
                    )
                    if (switched) {
                        SiteHealthStore.recordStall(ctx, track.siteKey)
                    }
                }
                return bytes
            }
            SiteHealthStore.recordSegment(app, track.siteKey, ok = false)
            SiteHealthStore.recordStall(app, track.siteKey)
            track.ok = false
            if (!switchTo(session, pos, "取片失败/过慢 ${ms}ms", preemptive = false)) return null
        }
        return null
    }

    /**
     * 预取 [from] 之后的几片：后台线程悄悄拉下来放进 [DiscCache]。
     */
    fun prefetch(session: Session, from: Int, ahead: Int = 6) {
        val track = activeTrack(session) ?: return
        if (track.keyUri.isNotBlank()) return   // 加密流密钥绑定分片，预取换源会花屏；不预取
        app?.let { ctx ->
            val end = (from + ahead).coerceAtMost(session.base.size)
            for (k in from until end) {
                val p = position(session, k)
                val url = track.segs.getOrNull(indexAt(track, p))?.url ?: continue
                if (DiscCache.has(url)) continue
                if (!DiscCache.claim(url)) continue
                Thread({
                    val bytes = httpGet(url, 16 * 1024 * 1024)?.first
                    if (bytes != null && bytes.size > 1024) DiscCache.put(url, bytes, ctx)
                    DiscCache.release(url)
                }, "hls-prefetch").apply { isDaemon = true }.start()
            }
        }
    }

    /** 手动把当前上游标成坏的：用来验证"卡了换源"。 */
    fun poison(session: Session): Boolean {
        val track = activeTrack(session) ?: return false
        track.ok = false
        return switchTo(session, 0.0, "手动测试", preemptive = false)
    }

    fun get(id: String): Session? = sessions[id]

    fun activeTrackInfo(id: String): TrackSummary? {
        val s = sessions[id] ?: return null
        val t = activeTrack(s) ?: return null
        return TrackSummary(
            siteKey = t.siteKey,
            label = t.label,
            active = true,
            ok = t.ok,
            encrypted = t.keyUri.isNotBlank(),
            lastKbps = t.lastKbps,
            windowRatio = t.windowRatio,
            switched = s.switched.get(),
        )
    }

    fun trackSummaries(id: String): List<TrackSummary> {
        val s = sessions[id] ?: return emptyList()
        return s.tracks.mapIndexed { idx, t ->
            TrackSummary(
                siteKey = t.siteKey,
                label = t.label,
                active = idx == s.active,
                ok = t.ok,
                encrypted = t.keyUri.isNotBlank(),
                lastKbps = t.lastKbps,
                windowRatio = t.windowRatio,
                switched = s.switched.get(),
            )
        }
    }

    fun clearForTest() {
        sessions.clear()
        pendingSeeds.clear()
    }

    fun status(): String {
        val root = org.json.JSONArray()
        for (s in sessions.values) {
            val active = activeTrack(s)
            root.put(
                org.json.JSONObject()
                    .put("id", s.id)
                    .put("show", s.show)
                    .put("episode", s.index)
                    .put("active", active?.label ?: "?")
                    .put("activeKey", active?.siteKey ?: "")
                    .put("upstreams", s.tracks.size)
                    .put("switched", s.switched.get())
                    .put("locked", s.locked)
                    .put("reason", s.lastReason)
                    .put("lastKbps", active?.lastKbps ?: 0)
                    .put("windowRatio", active?.windowRatio ?: 0.0)
                    .put("served", s.served)
                    .put("segments", s.base.size)
            )
        }
        return root.toString()
    }
}
