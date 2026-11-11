package app.orchard.tv.system

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The arbiter behind `/hls/…`: one episode, several upstreams, and a running bet on which one is
 * least likely to stall.
 *
 * TVBox keeps asking for the same playlist and the same segment numbers; this object decides where
 * each byte actually comes from, so a slow or dying source can be swapped mid-episode without the
 * player noticing. Segments are addressed by *time*, not by index, because two sites slice the same
 * episode differently -- after a swap the position is matched to whichever segment covers it.
 *
 * Only plain TS playlists are arbitrated: an fMP4 stream carries an `#EXT-X-MAP` initialisation
 * segment that would have to be re-sent after a swap, and a swap there tends to break playback.
 */
object HlsArbiter {
    private const val TAG = "HlsArbiter"

    data class Seg(val url: String, val start: Double, val dur: Double)

    class Track(val url: String, val label: String) {
        @Volatile var segs: List<Seg> = emptyList()
        @Volatile var target: Double = 6.0
        @Volatile var ok: Boolean = true
        /** 分辨率+编码。跨源切换只允许在同一签名之间，否则解码器认不了，画面会黑。 */
        @Volatile var signature: String = ""
    }

    class Session(val id: String, val show: String, val index: Int) {
        val tracks = CopyOnWriteArrayList<Track>()
        @Volatile var active: Int = 0
        val switched = AtomicInteger(0)
        @Volatile var lastReason: String = ""
        @Volatile var lastSwitchAt: Long = 0
        @Volatile var served: Long = 0
        /** 第一条上游的分片时间轴：客户端要的第 k 个分片，用它换算成"播到第几秒"。 */
        @Volatile var base: List<Seg> = emptyList()
    }

    private val sessions = ConcurrentHashMap<String, Session>()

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

    /** Read a media playlist into timed segments; null when it is not arbitrable. */
    fun loadTrack(track: Track): Boolean {
        var url = track.url
        var hops = 0
        while (hops < 3) {
            val got = httpGet(url, 4 * 1024 * 1024) ?: return false
            val text = String(got.first, Charsets.UTF_8)
            if (!text.contains("#EXTINF")) {
                // 主播放列表：取第一条变体，并记下它的分辨率/编码
                var inf = ""
                var variant: String? = null
                for (line in text.lineSequence().map { it.trim() }) {
                    if (line.startsWith("#EXT-X-STREAM-INF")) inf = line
                    else if (line.isNotEmpty() && !line.startsWith("#")) { variant = line; break }
                }
                val v = variant ?: return false
                val res = Regex("RESOLUTION=([0-9x]+)").find(inf)?.groupValues?.get(1) ?: ""
                val codec = Regex("CODECS=\"([^\"]+)\"").find(inf)?.groupValues?.get(1) ?: ""
                if (track.signature.isEmpty()) track.signature = res + "/" + codec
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

    fun open(id: String, show: String, index: Int, first: String): Session {
        sessions[id]?.let { return it }
        val session = Session(id, show, index)
        val track = Track(first, "上游1")
        if (loadTrack(track)) {
            session.tracks += track
            session.base = track.segs
        }
        sessions[id] = session
        return session
    }

    /** 后台补齐候选上游（同一个片名、同一集）。 */
    fun discover(context: Context, session: Session, onReady: (List<Track>) -> Unit) {
        Thread({
            val found = runCatching {
                kotlinx.coroutines.runBlocking { ShowProbe.episodeSources(context, session.show, session.index) }
            }.getOrDefault(emptyList())
            val have = session.tracks.map { it.url }.toHashSet()
            val added = ArrayList<Track>()
            for ((key, url) in found) {
                if (url in have) continue
                if (!url.contains(".m3u8")) continue
                val t = Track(url, key)
                if (loadTrack(t)) {
                    session.tracks += t
                    added += t
                }
                if (session.tracks.size >= 6) break
            }
            Log.i(TAG, "session ${session.id}: ${session.tracks.size} upstreams (+${added.size})")
            onReady(added)
        }, "hls-discover").start()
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
        for (i in s.base.indices) {
            builder.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", s.base[i].dur)).append(",").append('\n')
            builder.append("http://127.0.0.1:9998/hls/seg?s=").append(s.id).append("&k=").append(i).append('\n')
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

    /** 换到下一条候选，返回是否成功。 */
    private fun switchTo(s: Session, pos: Double, reason: String): Boolean {
        if (s.tracks.size < 2) return false
        val now = System.currentTimeMillis()
        if (now - s.lastSwitchAt < 1500) return false
        val mine = s.tracks.getOrNull(s.active)?.signature ?: ""
        val baseCount = s.base.size
        /**
         * 只有"同一个片源被镜像到另一台 CDN"才能中途切换：分片数几乎一样、编码分辨率一样。
         * 不同聚合站的片源是不同打包（分片数 1994 对 916 这种），切过去时间轴对不上，
         * 解码器也认不了，宁可让它报错也不要假装成功。
         */
        fun compatible(t: Track): Boolean {
            if (t.segs.isEmpty()) return false
            if (mine.isNotEmpty() && t.signature.isNotEmpty() && t.signature != mine) return false
            val diff = kotlin.math.abs(t.segs.size - baseCount)
            return diff <= 2 || diff <= baseCount / 50
        }
        val order = (1 until s.tracks.size).map { (s.active + it) % s.tracks.size }
            .sortedByDescending { compatible(s.tracks[it]) }
        for (next in order) {
            val t = s.tracks[next]
            if (!t.ok || t.segs.isEmpty()) continue
            if (!compatible(t)) {
                Log.i(TAG, "skip ${t.label}: ${t.segs.size} segs/${t.signature} vs $baseCount/$mine")
                continue
            }
            s.active = next
            s.switched.incrementAndGet()
            s.lastReason = reason
            s.lastSwitchAt = now
            Log.i(TAG, "session ${s.id} switched to ${t.label} at ${"%.1f".format(pos)}s " +
                "(segs ${t.segs.size} vs ${s.base.size}, $reason)")
            return true
        }
        return false
    }

    fun segment(session: Session, k: Int): ByteArray? {
        val pos = position(session, k)
        var attempts = 0
        while (attempts < 5) {
            attempts++
            val track = activeTrack(session) ?: return null
            val seg = track.segs.getOrNull(indexAt(track, pos)) ?: return null
            val started = System.currentTimeMillis()
            val got = httpGet(seg.url, 16 * 1024 * 1024)
            val ms = System.currentTimeMillis() - started
            val bytes = got?.first
            if (bytes != null && bytes.size > 1024) {
                session.served += bytes.size.toLong()
                return bytes
            }
            track.ok = false
            if (!switchTo(session, pos, "取片失败/过慢 ${ms}ms")) return null
        }
        return null
    }

    /** 手动把当前上游标成坏的：用来验证"卡了换源"。 */
    fun poison(session: Session): Boolean {
        val track = activeTrack(session) ?: return false
        track.ok = false
        return switchTo(session, 0.0, "手动测试")
    }

    fun get(id: String): Session? = sessions[id]

    fun status(): String {
        val root = org.json.JSONArray()
        for (s in sessions.values) {
            root.put(
                org.json.JSONObject()
                    .put("id", s.id)
                    .put("show", s.show)
                    .put("episode", s.index)
                    .put("active", activeTrack(s)?.label ?: "?")
                    .put("upstreams", s.tracks.size)
                    .put("switched", s.switched.get())
                    .put("reason", s.lastReason)
                    .put("served", s.served)
                    .put("segments", s.base.size)
            )
        }
        return root.toString()
    }
}
