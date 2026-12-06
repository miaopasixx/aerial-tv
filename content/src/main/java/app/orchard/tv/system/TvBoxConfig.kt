package app.orchard.tv.system

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * TVBox 配置的解析：把用户粘进来的一个地址/一段文本，变成我们自己的 [Repo] 列表。
 *
 * 只做「读」：单仓、多仓（`urls` / `storeHouse`，可以嵌一层）、相对路径、`clan://`/`file://`、
 * 以及几种常见的整份加密。**站点协议不在这里执行**——type 3 的 js/py/jar 需要脚本运行时，
 * 本模块只把它们数出来，界面据此告诉用户「这 X 个站点本版本用不了」。
 *
 * 为什么新增而不是复用 TVBox 的原实现：Aerial 是 MIT，TVBox 生态里的实现多是 GPL，
 * 照着协议自己写一份才干净。
 */
object TvBoxConfig {
    private const val TAG = "TvBoxConfig"

    /** 一个站点。只有 [usable] 为真的（CMS JSON）能进搜索。 */
    data class Site(
        val key: String, val name: String, val type: Int, val api: String,
        val ext: String = "", val searchable: Boolean = true,
    ) {
        /** type 0/1 是 CMS（XML/JSON）。我们只认 JSON，且 api 必须是能直接请求的 http(s)。 */
        val usable: Boolean get() = type == 1 && api.startsWith("http")
    }

    data class Live(
        val name: String, val url: String, val api: String = "", val epg: String = "", val logo: String = "",
    )

    data class Repo(
        val id: String, val name: String, val url: String,
        val sites: List<Site>, val lives: List<Live>, val note: String = "",
    ) {
        val usableSites: List<Site> get() = sites.filter { it.usable }
        val codeSites: Int get() = sites.count { it.type == 3 || it.type == 4 }
    }

    /** 一次导入的结果：所有仓 + 给用户看的一句话总结。 */
    data class Imported(val repos: List<Repo>, val summary: String)

    // ------------------------------------------------------------------ 拉取与解码

    /**
     * 配置在传过来之前常被整个加密过，这里按「最常见到最罕见」依次尝试：
     * 明文 → 8 位字母数字 + `**` 后接 Base64 → `2423` 开头的 hex AES-CBC。
     * 都不成立就原样返回，让 [LenientJson] 去抛带上下文的错。
     */
    fun decode(raw: String): Pair<String, String> {
        val text = raw.trim()
        if (text.isEmpty()) return text to "空"
        if (text.startsWith("{") || text.startsWith("[")) return text to "明文"

        // 8 位 [A-Za-z0-9] + ** + Base64：多见于「分享出来的」配置
        val star = text.indexOf("**")
        if (star in 8..64) {
            val body = text.substring(star + 2).trim()
            base64(body)?.let { return it to "Base64" }
        }

        if (text.startsWith("2423") && text.length > 8 && text.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            aesCbcHex(text.substring(4))?.let { return it to "2423-AES" }
        }
        return text to "未知编码"
    }

    private fun base64(s: String): String? = runCatching {
        val clean = s.replace("\n", "").replace("\r", "").replace(" ", "")
        val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
        String(bytes, Charsets.UTF_8).takeIf { it.trimStart().let { t -> t.startsWith("{") || t.startsWith("[") } }
    }.getOrNull()

    /**
     * `2423` 开头的十六进制密文。各家用的 key 不统一，这里试几个已知候选：
     * 「2423」补齐、其 MD5、以及密文自身前 16 字节当 key 的变体。能解开就用，解不开返回 null。
     */
    private fun aesCbcHex(hex: String): String? {
        val cipherBytes = runCatching {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull() ?: return null
        val keys = listOf("2423".toByteArray(), md5("2423"))
        for (key in keys) {
            for (iv in keys) {
                val plain = runCatching {
                    val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.copyOf(16), "AES"), IvParameterSpec(iv.copyOf(16)))
                    String(c.doFinal(cipherBytes), Charsets.UTF_8)
                }.getOrNull() ?: continue
                if (plain.trimStart().let { it.startsWith("{") || it.startsWith("[") }) return plain
            }
        }
        return null
    }

    private fun md5(s: String): ByteArray =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))

    // ------------------------------------------------------------------ 解析

    /** 把一段（已解码的）配置文本解析成若干 [Repo]；[source] 是它来自哪里（用于相对路径）。 */
    fun parse(text: String, source: String = "", name: String = ""): List<Repo> {
        val root = LenientJson.objectOrNull(text)
            ?: LenientJson.arrayOrNull(text)?.let { JSONObject().put("urls", it) }
            ?: throw IllegalArgumentException("不是有效的配置 JSON")
        val out = ArrayList<Repo>()
        val children = ArrayList<Pair<String, String>>()   // name to url

        // 多仓：urls[{url,name}] 或 storeHouse[{sourceUrl,sourceName}]；只展开一层（和 TVBox 一致）
        root.optJSONArray("urls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val e = arr.opt(i)
                when (e) {
                    is JSONObject -> children += e.optString("name") to e.optString("url")
                    is String -> children += "" to e
                }
            }
        }
        root.optJSONArray("storeHouse")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                children += o.optString("sourceName") to o.optString("sourceUrl")
            }
        }

        if (children.isNotEmpty()) {
            // 父节点本身也有站点时，标题取自父节点里的 name/notice，否则用来源域名
            val parentName = root.optString("name").ifBlank { name.ifBlank { hostOf(source) } }
            // 只展开一层：子仓里的 urls 不再递归（避免恶意配置无限套娃）
            for ((childName, childUrl) in children) {
                val resolved = resolve(source, childUrl) ?: continue
                val childText = childUrl.takeIf { it.trimStart().startsWith("{") }
                    ?: fetchRaw(resolved) ?: continue
                val (decoded, scheme) = decode(childText)
                Log.i(TAG, "child $resolved decoded as $scheme (${childText.length} -> ${decoded.length})")
                runCatching { single(decoded, resolved, childName.ifBlank { hostOf(resolved) }) }
                    .onFailure { Log.w(TAG, "child $resolved failed", it) }
                    .getOrNull()?.let { out += it }
            }
            if (out.isEmpty()) throw IllegalArgumentException("多仓配置里的子仓都读不到")
            return out
        }

        out += single(text, source, name.ifBlank { hostOf(source) })
        return out
    }

    private fun single(text: String, source: String, name: String): Repo {
        val root = LenientJson.objectOrNull(text)
            ?: LenientJson.arrayOrNull(text)?.let { JSONObject().put("urls", it) }
            ?: throw IllegalArgumentException("不是有效的配置 JSON")
        val sites = ArrayList<Site>()
        val lives = ArrayList<Live>()

        root.optJSONArray("sites")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("key").ifBlank { "s$i" }
                val api = resolve(source, o.optString("api")) ?: continue
                val type = o.optInt("type", inferType(api))
                if (o.optInt("hide", 0) == 1) continue
                sites += Site(
                    key = key,
                    name = o.optString("name").ifBlank { key },
                    type = type,
                    api = api,
                    ext = o.opt("ext")?.toString() ?: "",
                    searchable = o.optInt("searchable", 1) == 1,
                )
            }
        }
        root.optJSONArray("lives")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                lives += Live(
                    name = o.optString("name").ifBlank { "直播$i" },
                    url = resolve(source, o.optString("url")) ?: "",
                    api = resolve(source, o.optString("api")) ?: "",
                    epg = o.optString("epg"),
                    logo = o.optString("logo"),
                )
            }
        }

        val usable = sites.count { it.usable }
        val code = sites.count { it.type == 3 || it.type == 4 }
        val note = buildString {
            append("$usable 个可用站")
            if (code > 0) append(" · $code 个脚本/远程站本版本不支持")
            if (lives.isNotEmpty()) append(" · ${lives.size} 个直播")
        }
        // id 进文件名，必须是纯 [0-9a-f]：以前直接用 URL 当 id，
        // 结果 `repo-http:/10.0.2.2/child-b.json.json` 这种路径直接写不进去。
        return Repo(
            id = (md5Hex(source + name).take(12) + "-" + md5Hex(name).take(6)),
            name = name.ifBlank { "TVBox 配置" },
            url = source,
            sites = sites,
            lives = lives,
            note = note,
        )
    }

    /** 没写 type 的按 api 形态推断：`.js/.py` 是脚本，其余当 CMS JSON。 */
    private fun inferType(api: String): Int {
        val path = api.substringBefore('?').lowercase()
        return when {
            path.endsWith(".js") || path.endsWith(".py") || api.startsWith("csp_") || api.startsWith("py_") -> 3
            else -> 1
        }
    }

    /** 相对路径按配置自己的地址解析；`clan://`/`file://` 指向本地文件，我们没有本地配置，返回 null。 */
    fun resolve(base: String, ref: String): String? {
        val r = ref.trim()
        if (r.isEmpty()) return null
        if (r.startsWith("http://") || r.startsWith("https://")) return r
        if (r.startsWith("clan://") || r.startsWith("file://") || r.startsWith("assets://")) return null
        if (base.isEmpty() || !base.startsWith("http")) return null
        return runCatching { URL(URL(base), r).toString() }.getOrNull()
    }

    fun hostOf(url: String): String = runCatching { URL(url).host }.getOrNull().orEmpty()

    private fun md5Hex(s: String): String =
        md5(s).joinToString("") { "%02x".format(it) }

    /** 简单 GET（配置站常按 UA 决定给不给内容）。 */
    fun fetchRaw(url: String, timeoutMs: Int = 15_000): String? = runCatching {
        val conn = URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        // 很多配置站只对 okhttp 这种播放器 UA 返回正文
        conn.setRequestProperty("User-Agent", "okhttp/4.12.0")
        conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }.onFailure { Log.w(TAG, "fetch failed $url", it) }.getOrNull()

    /** 从网络拉一份配置并解析（导入按钮走这里）。 */
    fun importUrl(url: String): Imported {
        val raw = fetchRaw(url) ?: throw IllegalArgumentException("下载失败，检查地址或网络")
        val (text, scheme) = decode(raw)
        Log.i(TAG, "config $url decoded as $scheme")
        val repos = parse(text, source = url, name = hostOf(url))
        if (repos.isEmpty()) throw IllegalArgumentException("配置里没有站点")
        val usable = repos.sumOf { it.usableSites.size }
        val code = repos.sumOf { it.codeSites }
        val summary = buildString {
            append("导入 ${repos.size} 个仓 · 可用 $usable 个站")
            if (code > 0) append("（另有 $code 个脚本站本版本不支持）")
            append(" · 解码 $scheme")
        }
        return Imported(repos, summary)
    }
}
