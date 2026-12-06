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
    private const val FILE = "tvbox-merged.json"
    private const val PLAYING = "tvbox_playing.txt"
    private const val SEP = "\n"

    /** HTTP 头必须用 CRLF；不写字面转义，免得跨层传输被改坏。 */
    private val CRLF = String(charArrayOf(13.toChar(), 10.toChar()))
    private val LF = 10.toChar().toString()
    private const val M3U8 = "application/vnd.apple.mpegurl"

    @Volatile private var started = false
    @Volatile private var app: Context? = null

    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        val app = context.applicationContext
        Thread({
            runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                }
            }.onFailure { Log.w(TAG, "cannot listen on $PORT", it) }
                .getOrNull()?.use { server ->
                    Log.i(TAG, "serving http://127.0.0.1:$PORT/tvbox.json")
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

    private fun decode(arg: String): String? = runCatching {
        String(android.util.Base64.decode(arg, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING), Charsets.UTF_8)
    }.getOrNull()

    private fun encode(value: String): String =
        // NO_WRAP 必须有：默认每 76 字符插一个换行，长地址会被截断
        android.util.Base64.encodeToString(
            value.toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )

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
                    master || t.substringBefore('?').endsWith(".m3u8") -> "http://127.0.0.1:9998" + toPlaylist(resolve(base, t))
                    else -> "http://127.0.0.1:9998" + toSegment(resolve(base, t))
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
            val id = Integer.toHexString((upstream + "#" + index).hashCode())
            val session = HlsArbiter.open(id, show, index, upstream)
            if (session.base.isEmpty()) return false
            app?.let { ctx -> if (session.tracks.size == 1) HlsArbiter.discover(ctx, session) { } }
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
                            "http://127.0.0.1:9998" + toPlaylist(url) +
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
