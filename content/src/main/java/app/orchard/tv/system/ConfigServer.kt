package app.orchard.tv.system

import android.content.Context
import android.util.Log
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Serves TVBox its interface config from the TV itself, and collects what TVBox is playing.
 *
 * TVBox only accepts an http(s) address for its interface, and a path on /sdcard answers
 * "拉取配置失败". The box already trusts 127.0.0.1 for its own web remote, so Aerial publishes the
 * merged config there:
 *
 *     http://127.0.0.1:9998/tvbox.json
 *
 * That keeps the address stable -- no computer has to be awake, and no router-assigned IP sneaks
 * into a setting.
 *
 * The same server answers the danmaku URL the merged config puts in its `danmaku` field. TVBox
 * fills `{name}` and `{episode}` in on every playback, which makes this the one place TVBox tells
 * anyone what it is playing -- without reading its private database or scraping the screen.
 */
object ConfigServer {
    private const val TAG = "ConfigServer"
    private const val PORT = 9998
    /**
     * 实际监听的端口。Aerial 自己用 9998；独立的播放器（app.orchard.tv.player）装在同一台电视上时
     * 会换一个端口，免得两个进程抢同一个 Socket。
     */
    @Volatile private var port = PORT
    private fun self() = "http://127.0.0.1:" + port
    private const val FILE = "tvbox-merged.json"
    private const val PLAYING = "tvbox_playing.txt"
    private const val SEP = "\n"

    /** HTTP 头必须用 CRLF；不写字面转义，免得跨层传输被改坏。 */
    private val CRLF = String(charArrayOf(13.toChar(), 10.toChar()))
    private val LF = 10.toChar().toString()
    private const val M3U8 = "application/vnd.apple.mpegurl"

    @Volatile private var started = false
    @Volatile private var app: Context? = null

    fun start(context: Context, listenPort: Int = PORT) {
        if (started) return
        started = true
        port = listenPort
        HlsArbiter.host = self()
        // 先拿上下文再交给仲裁器：预取和落盘都要用 cacheDir，
        // 写反了就是 `app == null`，一集播完一片也存不下来。
        app = context.applicationContext
        HlsArbiter.app = app
        val app = context.applicationContext
        Thread({
            runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
                }
            }.onFailure { Log.w(TAG, "cannot listen on $listenPort", it) }
                .getOrNull()?.use { server ->
                    Log.i(TAG, "serving http://127.0.0.1:$listenPort/tvbox.json")
                    while (true) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: break
                        Thread({ serve(app, socket) }, "config-serve").start()
                    }
                }
        }, "config-server").apply { isDaemon = true }.start()
    }

    /** `{name}` and `{episode}` come from TVBox, URL-encoded. Remember them. */
    private fun notePlaying(context: Context, path: String) {
        runCatching {
            val query = path.substringAfter('?', "")
            fun arg(key: String): String = query.split('&').firstOrNull { it.startsWith("$key=") }
                ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
            val name = arg("name").trim()
            val episode = arg("episode").trim()
            if (name.isBlank()) return
            val stamp = System.currentTimeMillis().toString()
            File(context.getExternalFilesDir(null), PLAYING)
                .writeText(stamp + SEP + name + SEP + episode)
            Log.i(TAG, "playing: $name / $episode")
        }.onFailure { Log.w(TAG, "note playing failed", it) }
    }

    /**
     * 伪装成一个 MacCMS 站点：路径 /api/<站点key>，其余查询串原样转给真实站点。
     * 这样 TVBox 的每次搜索/详情请求都经过我们，我们就知道它在看什么，
     * 也就能把播放地址换成自己的代理（下一步）。
     */
    private fun proxyMacCms(context: Context, path: String): ByteArray? = runCatching {
        val key = path.substringAfter("/api/").substringBefore('?').trim('/')
        val query = path.substringAfter('?', "")
        if (key.isBlank()) return null
        val map = File(context.getExternalFilesDir(null), "local_api.json")
        if (!map.exists()) { Log.w(TAG, "local_api.json missing"); return null }
        val upstream = org.json.JSONObject(map.readText()).optString(key)
        if (upstream.isBlank()) { Log.w(TAG, "no upstream for $key"); return null }
        val url = upstream + (if (upstream.contains("?")) "&" else "?") + query
        Log.i(TAG, "proxy $key -> " + url.take(140))
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "okhttp/3.15")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "proxy failed: ${it.javaClass.simpleName}") }.getOrNull()

    /**
     * 播放器要的那个地址：这一集交给本地仲裁器，多上游、按时间轴换算、换线都在这条路径上。
     * 参数与 [rewritePlayUrls] 生成的完全一致，只是不需要先经过 TVBox 的详情接口。
     */
    fun streamUrl(show: String, index: Int, upstream: String): String =
        self() + "/hls/index.m3u8?u=" + encode(upstream) + "&n=" + encode(show) + "&i=" + index

    fun sessionId(upstream: String, index: Int): String =
        Integer.toHexString((upstream + "#" + index).hashCode())

    /** 把已知同集多源直接喂给 [HlsArbiter]，避免开播时再去全网重搜。 */
    fun seedEpisodeSources(
        upstream: String,
        index: Int,
        primarySiteKey: String,
        primarySiteName: String,
        candidates: List<HlsArbiter.Candidate>,
        locked: Boolean = false,
    ): String {
        val id = sessionId(upstream, index)
        HlsArbiter.seed(id, primarySiteKey, primarySiteName, candidates, locked)
        return id
    }

    private fun decode(arg: String): String? = Args.decode(arg)

    private fun encode(value: String): String = Args.encode(value)

    /** 加密流的密钥也走本地代理，否则播放器拿到的 URI 相对路径会指向 127.0.0.1 而 404。 */
    private fun toKey(absolute: String): String = "/hls/key?u=" + encode(absolute)

    /** 把绝对/相对 URI 都改成走本地代理，播放器只认识 127.0.0.1。 */
    private fun toSegment(absolute: String): String = "/hls/seg?u=" + encode(absolute)

    private fun toPlaylist(absolute: String): String = "/hls/index.m3u8?u=" + encode(absolute)

    private fun resolve(base: String, ref: String): String = runCatching {
        java.net.URI(base).resolve(ref).toString()
    }.getOrDefault(ref)

    /**
     * 代理 m3u8：分片地址换成 /hls/seg，子播放列表换成 /hls/index.m3u8，其余行原样保留。
     * 播放器看到的是同一个播放列表，字节却都从我们这里过——这就是后面换源的抓手。
     */
    private fun rewritePlaylist(text: String, base: String): String {
        val master = text.contains("#EXT-X-STREAM-INF")
        val out = StringBuilder()
        for (line in text.split(LF)) {
            val t = line.trim()
            out.append(
                when {
                    t.isEmpty() -> line
                    t.startsWith("#EXT-X-KEY") || t.startsWith("#EXT-X-MAP") ->
                        Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                            "URI=\"" + toSegment(resolve(base, m.groupValues[1])) + "\""
                        }
                    t.startsWith("#") -> line
                    master || t.substringBefore('?').endsWith(".m3u8") -> self() + toPlaylist(resolve(base, t))
                    else -> self() + toSegment(resolve(base, t))
                }
            ).append(LF)
        }
        return out.toString()
    }

    private fun fetch(url: String, maxBytes: Int): Pair<ByteArray, String?>? = runCatching {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 15_000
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
    }.onFailure { Log.d(TAG, "fetch failed: ${it.javaClass.simpleName}") }.getOrNull()

    /** 会话模式：/hls/index.m3u8?u=&n=&i= 和 /hls/seg?s=&k= */
    private fun serveArbitrated(sock: Socket, path: String, query: String): Boolean {
        fun arg(key: String): String =
            query.split('&').firstOrNull { it.startsWith("$key=") }?.substringAfter('=') ?: ""
        if (path.startsWith("/hls/index.m3u8")) {
            val upstream = decode(arg("u")) ?: return false
            val show = decode(arg("n")) ?: ""
            val index = arg("i").toIntOrNull() ?: 0
            if (show.isBlank()) return false
            val id = sessionId(upstream, index)
            val session = HlsArbiter.open(id, show, index, upstream)
            if (session.base.isEmpty()) return false
            app?.let { ctx -> if (!session.seeded && session.tracks.size == 1) HlsArbiter.discover(ctx, session) { } }
            val body = HlsArbiter.playlist(session).toByteArray()
            write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: " + M3U8 + CRLF +
                "Content-Length: " + body.size + CRLF + "Connection: close" + CRLF + CRLF, body)
            Log.i(TAG, "arbiter playlist $id (${session.base.size} segs, ${session.tracks.size} upstreams)")
            return true
        }
        if (path.startsWith("/hls/seg")) {
            val id = arg("s")
            val k = arg("k").toIntOrNull() ?: -1
            if (id.isBlank() || k < 0) return false
            val session = HlsArbiter.get(id) ?: return false
            val bytes = HlsArbiter.segment(session, k)
            if (bytes != null) HlsArbiter.prefetch(session, k + 1)
            if (bytes == null) {
                write(sock, "HTTP/1.1 502 Bad Gateway" + CRLF + "Content-Length: 0" + CRLF +
                    "Connection: close" + CRLF + CRLF, ByteArray(0))
            } else {
                write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: video/mp2t" + CRLF +
                    "Content-Length: " + bytes.size + CRLF + "Connection: close" + CRLF + CRLF, bytes)
            }
            return true
        }
        return false
    }

    private fun serveHls(sock: Socket, path: String) {
        val query = path.substringAfter('?', "")
        val encoded = query.split('&').firstOrNull { it.startsWith("u=") }?.substringAfter('=') ?: ""
        val target = decode(encoded) ?: run {
            write(sock, "HTTP/1.1 400 Bad Request" + CRLF + "Content-Length: 0" + CRLF +
                "Connection: close" + CRLF + CRLF, ByteArray(0))
            return
        }
        if (serveArbitrated(sock, path, query)) return
        val isPlaylist = path.startsWith("/hls/index.m3u8")
        val got = fetch(target, if (isPlaylist) 4 * 1024 * 1024 else 16 * 1024 * 1024)
        if (got == null) {
            write(sock, "HTTP/1.1 502 Bad Gateway" + CRLF + "Content-Length: 0" + CRLF +
                "Connection: close" + CRLF + CRLF, ByteArray(0))
            return
        }
        val (bytes, contentType) = got
        val body = if (isPlaylist) rewritePlaylist(String(bytes, Charsets.UTF_8), target).toByteArray() else bytes
        val type = if (isPlaylist) M3U8 else (contentType ?: "application/octet-stream")
        write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: " + type + CRLF +
            "Content-Length: " + body.size + CRLF + "Connection: close" + CRLF + CRLF, body)
        if (isPlaylist) Log.i(TAG, "hls playlist " + target.take(90) + " -> " + body.size + "B")
    }

    /** 把 list[].vod_play_url 里的 m3u8 地址换成我们的代理地址；其它（mp4/需解析）原样。 */
    private fun rewritePlayUrls(raw: ByteArray): ByteArray = runCatching {
        val text = String(raw, Charsets.UTF_8)
        if (!text.contains("vod_play_url")) return raw
        val root = org.json.JSONObject(text)
        val list = root.optJSONArray("list") ?: return raw
        for (i in 0 until list.length()) {
            val vod = list.optJSONObject(i) ?: continue
            val play = vod.optString("vod_play_url")
            if (play.isBlank()) continue
            val showName = vod.optString("vod_name").ifBlank { "" }
            val rewritten = play.split("$$$").joinToString("$$$") { group ->
                group.split('#').mapIndexed { idx, item ->
                    val at = item.indexOf('$')
                    if (at <= 0 || at == item.lastIndex) item
                    else {
                        val name = item.substring(0, at)
                        val url = item.substring(at + 1)
                        name + "$" + if (url.contains(".m3u8")) {
                            self() + toPlaylist(url) +
                                "&n=" + encode(showName) + "&i=" + idx
                        } else url
                    }
                }.joinToString("#")
            }
            vod.put("vod_play_url", rewritten)
        }
        root.toString().toByteArray()
    }.getOrDefault(raw)

    private fun write(sock: Socket, head: String, body: ByteArray) {
        val out = sock.getOutputStream()
        out.write(head.toByteArray())
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun serve(context: Context, socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 4000
                val input = sock.getInputStream().bufferedReader()
                val request = input.readLine() ?: return
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val path = request.split(' ').getOrNull(1) ?: "/"

                if (path.startsWith("/hls/status")) {
                    val body = HlsArbiter.status().toByteArray()
                    write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: application/json; charset=utf-8" + CRLF +
                        "Content-Length: " + body.size + CRLF + "Connection: close" + CRLF + CRLF, body)
                    return
                }

                if (path.startsWith("/hls/poison")) {
                    val sid = path.substringAfter("s=", "")
                    val done = HlsArbiter.get(sid)?.let { HlsArbiter.poison(it) } ?: false
                    val body = org.json.JSONObject().put("switched", done).toString().toByteArray()
                    write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: application/json" + CRLF +
                        "Content-Length: " + body.size + CRLF + "Connection: close" + CRLF + CRLF, body)
                    return
                }

                if (path.startsWith("/hls/degrade")) {
                    val sid = path.substringAfter("s=", "").substringBefore('&')
                    val session = HlsArbiter.get(sid)
                    var switched = false
                    var ratio = 0.0
                    if (session != null) {
                        val active = session.tracks.getOrNull(session.active)
                        if (active != null) {
                            HlsArbiter.recordWindowSample(active, 4.0, 4200L, 120 * 1024)
                            val bad = HlsArbiter.recordWindowSample(active, 4.0, 4500L, 110 * 1024)
                            ratio = active.windowRatio
                            if (bad) {
                                switched = HlsArbiter.switchTo(
                                    session,
                                    0.0,
                                    "滑窗供需比恶化 (${"%.2f".format(ratio)})",
                                    preemptive = true,
                                )
                            }
                        }
                    }
                    val body = org.json.JSONObject()
                        .put("switched", switched)
                        .put("ratio", ratio)
                        .toString().toByteArray()
                    write(sock, "HTTP/1.1 200 OK" + CRLF + "Content-Type: application/json" + CRLF +
                        "Content-Length: " + body.size + CRLF + "Connection: close" + CRLF + CRLF, body)
                    return
                }

                if (path.startsWith("/hls/")) {
                    serveHls(sock, path)
                    return
                }

                if (path.startsWith("/api/")) {
                    val body = proxyMacCms(context, path)
                    if (body == null) {
                        write(sock, "HTTP/1.1 502 Bad Gateway" + CRLF + "Content-Length: 0" + CRLF +
                            "Connection: close" + CRLF + CRLF, ByteArray(0))
                    } else {
                        val patched = rewritePlayUrls(body)
                        write(sock, "HTTP/1.1 200 OK" + CRLF +
                            "Content-Type: application/json; charset=utf-8" + CRLF +
                            "Content-Length: " + patched.size + CRLF +
                            "Connection: close" + CRLF + CRLF, patched)
                    }
                    return
                }

                if (path.startsWith("/danmaku")) {
                    notePlaying(context, path)
                    val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                        "<i><chatserver>chat.bilibili.com</chatserver><chatid>0</chatid>" +
                        "<maxlimit>0</maxlimit><state>0</state><real_name>0</real_name></i>"
                    val body = xml.toByteArray()
                    write(
                        sock,
                        "HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=utf-8\r\n" +
                            "Content-Length: " + body.size + "\r\nConnection: close\r\n\r\n",
                        body,
                    )
                    return
                }

                val file = File(context.getExternalFilesDir(null), FILE)
                if (!file.exists()) {
                    Log.w(TAG, "$FILE missing, nothing to serve")
                    write(sock, "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 19\r\n" +
                        "Connection: close\r\n\r\n", "missing config file".toByteArray())
                    return
                }
                val body = if (path.contains("tvbox")) file.readBytes() else ByteArray(0)
                if (body.isEmpty()) {
                    write(sock, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        ByteArray(0))
                } else {
                    write(
                        sock,
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: " + body.size + "\r\nConnection: close\r\n\r\n",
                        body,
                    )
                }
                Log.i(TAG, "GET $path -> " + body.size + " bytes")
            }.onFailure { Log.d(TAG, "serve failed: ${it.javaClass.simpleName}") }
        }
    }
}
