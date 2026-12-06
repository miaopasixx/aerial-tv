package app.orchard.tv.player

import android.content.Context
import android.util.Log
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * 手机输入：在电视所在局域网里开一个极小的网页，用**手机自己的中文输入法**打字，电视立刻搜。
 *
 * 为什么要这条路：这台电视预装的搜狗 TV 输入法只有英文键位和语音，没有中文拼音候选，
 * 遥控器上根本打不出「三体」；而开源输入法几乎都是给触屏设计的。
 * 手机上现成的输入法带词库和联想，是这里最好的中文输入法。电视厂商的「扫码输入」同思路。
 *
 * 安全：监听 0.0.0.0 意味着同一 Wi-Fi 下任何人（包括网页里的 fetch）都能访问，
 * 所以每个进程启动时生成一个随机 token 放进路径（`/s/<token>/…`），电视屏幕上显示带 token 的地址。
 * 猜不到路径就发不了词，也不用让用户记密码。token 每次启动都换。
 */
object PhoneInput {

    private const val TAG = "PhoneInput"
    private const val PORT = 9991

    @Volatile
    private var onWord: ((String) -> Unit)? = null
    @Volatile
    private var onConfig: ((String) -> Unit)? = null

    @Volatile
    private var started = false

    /** 每次进程启动随机一次，路径里认它。 */
    private val token: String = (1..10).map { "0123456789abcdef"[SecureRandom().nextInt(16)] }.joinToString("")

    fun setListener(onWord: ((String) -> Unit)?, onConfig: ((String) -> Unit)? = null) {
        this.onWord = onWord
        this.onConfig = onConfig
    }

    /** 电视在局域网里的地址，例如 http://192.168.3.5:9991/s/ab12cd34ef；拿不到就返回 null。 */
    fun url(context: Context): String? {
        val ip = lanIp() ?: return null
        return "http://$ip:$PORT/s/$token"
    }

    fun start(context: Context) {
        if (started) return
        started = true
        Thread({
            runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", PORT))
                }
            }.onFailure { Log.w(TAG, "cannot listen on $PORT", it) }
                .getOrNull()?.use { server ->
                    Log.i(TAG, "phone input listening on $PORT")
                    while (true) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: break
                        Thread({ serve(socket) }, "phone-input").start()
                    }
                }
        }, "phone-input-listen").apply { isDaemon = true }.start()
    }

    private fun lanIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun serve(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 5000
                val input = sock.getInputStream().bufferedReader()
                val request = input.readLine() ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                    val at = line.indexOf(':')
                    if (at > 0) headers[line.substring(0, at).trim().lowercase()] = line.substring(at + 1).trim()
                }
                val target = request.split(' ').getOrNull(1) ?: "/"
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")

                // 只接受带正确 token 的路径；其余一律 404（不暴露这是个输入口）
                val root = "/s/$token"
                if (!path.startsWith(root)) {
                    reply(sock, "404 Not Found", "text/plain; charset=utf-8", "404")
                    return
                }
                val action = path.removePrefix(root)

                var body = ""
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len in 1..8192) {
                    val buf = CharArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(buf, read, len - read)
                        if (n <= 0) break
                        read += n
                    }
                    body = String(buf, 0, read)
                }

                when (action) {
                    "/search" -> {
                        val word = arg(body.ifEmpty { query }, "w")
                        if (word.isNotBlank()) onWord?.invoke(word)
                        reply(sock, "200 OK", "text/plain; charset=utf-8", if (word.isBlank()) "空" else "已发送：$word")
                    }
                    "/config" -> {
                        val url = arg(body.ifEmpty { query }, "u")
                        if (url.isNotBlank()) onConfig?.invoke(url)
                        reply(
                            sock, "200 OK", "text/plain; charset=utf-8",
                            if (url.isBlank()) "空" else "已交给电视导入：$url",
                        )
                    }
                    "/q" -> {
                        val word = arg(query, "w")
                        if (word.isNotBlank()) onWord?.invoke(word)
                        reply(sock, "200 OK", "text/plain; charset=utf-8", if (word.isBlank()) "空" else "已发送：$word")
                    }
                    else -> reply(sock, "200 OK", "text/html; charset=utf-8", page(root))
                }
            }.onFailure { Log.w(TAG, "serve failed", it) }
        }
    }

    private fun arg(query: String, key: String): String = runCatching {
        query.split('&').firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
    }.getOrDefault("").trim()

    private fun reply(sock: Socket, status: String, type: String, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(body)
            flush()
        }
    }

    /** 手机上看到的页面：一个框、一个按钮，回车即发。字号偏大，单手也好按。 */
    private fun page(root: String) = """
<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<meta name="robots" content="noindex,nofollow">
<title>Aerial Play · 手机输入</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body { margin:0; min-height:100vh; display:flex; flex-direction:column; justify-content:center;
         gap:16px; padding:24px; font:16px/1.5 system-ui,-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
         background:linear-gradient(160deg,#2a1b33,#1b1533 45%,#10203a); color:#f4f1fb; }
  h1 { font-size:19px; margin:0; font-weight:700; }
  h2 { font-size:15px; margin:18px 0 0; font-weight:600; color:#cfc6e6; }
  p  { margin:0; color:#b9b1cf; font-size:14px; }
  form { display:flex; gap:10px; }
  input { flex:1; min-width:0; padding:16px; font-size:18px; border-radius:6px; border:1px solid #ffffff2e;
          background:#ffffff14; color:#fff; outline:none; }
  input:focus { border-color:#b79cff; box-shadow:0 0 0 3px #b79cff33; }
  button { padding:0 20px; font-size:17px; font-weight:700; border:0; border-radius:6px; color:#1a1030;
           background:linear-gradient(135deg,#ffd9a8,#e6b3ff); }
  #s { min-height:22px; font-size:14px; color:#8de2b0; }
  .hint { font-size:13px; color:#8b83a3; }
</style></head>
<body>
  <h1>Aerial Play · 手机输入</h1>
  <p>用手机输入法打片名，电视上会直接开始搜索。</p>
  <form id="f1" autocomplete="off">
    <input name="w" placeholder="例如：三体" autofocus enterkeyhint="search" required>
    <button type="submit">发送</button>
  </form>
  <div id="s"></div>

  <h2>导入片源配置</h2>
  <p>粘一个 TVBox 仓地址，电视会下载并启用里面的 CMS 站。</p>
  <form id="f2" autocomplete="off">
    <input name="u" placeholder="https://…/config.json" inputmode="url" enterkeyhint="done" required>
    <button type="submit">导入</button>
  </form>

  <div class="hint">这个页面不会保存你输入的内容；只对这台电视的路由有效。</div>
<script>
  const out = document.getElementById('s');
  async function post(path, body) {
    out.textContent = '发送中…';
    try {
      const r = await fetch(path, { method:'POST', body });
      out.textContent = (await r.text());
      return true;
    } catch (_) { out.textContent = '电视没有响应，确认在同一 Wi-Fi 下'; return false; }
  }
  document.getElementById('f1').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = e.target; const w = f.w.value.trim(); if (!w) return;
    if (await post('${root}/search', 'w=' + encodeURIComponent(w))) { f.w.value = ''; f.w.focus(); }
  });
  document.getElementById('f2').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = e.target; const u = f.u.value.trim(); if (!u) return;
    await post('${root}/config', 'u=' + encodeURIComponent(u));
  });
</script>
</body></html>
""".trimIndent()
}
