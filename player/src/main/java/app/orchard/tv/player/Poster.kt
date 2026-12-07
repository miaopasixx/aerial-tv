package app.orchard.tv.player

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 海报加载与内存保护。不引 Coil/Glide：需求只有「下载 → 降采样 → 贴上去」，
 * 一个 LruCache + 几条线程足够，还省下 1 MB 装机体积。
 *
 * 关键点：
 * 1. 防错位：每次 bind 把 url 写进 `view.tag`，任务启动前与回到主线程时双重核对 tag；
 * 2. 内存保护：接入 `HomeActivity.onTrimMemory`，并优先 `RGB_565` 降采样，减半内存占用；
 * 3. 带宽礼仪：保持 2 线程 + 短超时，播片期间不与 Media3 抢占电视网卡；
 * 4. 磁盘缓存：下载过的原图落 `cacheDir/posters`，重进 App 或内存被裁掉后不再重下；
 * 5. 预取：列表往下滚之前先把后几张图拉进缓存，滚动时直接贴，不再一张张等；
 * 6. 同图并发只下一次，失败 30 秒内不反复重试（电视网卡被重置时不会越滚越慢）。
 */
object Poster {
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.94"
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val DISK_LIMIT = 96L * 1024 * 1024
    // 单图 8 秒内不重试、整站 15 秒内跳过。原来的 30 秒 / 60 秒太长：图床偶发一次超时，
    // 用户会盯着满屏占位图等一分钟，以为应用坏了。
    private const val FAIL_TTL_MS = 8_000L
    private const val HOST_BACKOFF_MS = 15_000L

    /**
     * 按字节算的 LruCache。
     *
     * 一个频道页 25 张 2:3 竖版海报约 8 MB，精选页几排货架约 12 MB——24 MB 只装得下两个页签。
     * 转到第三个页签时前面的图已被挤掉，回来又是一片「正在加载」的占位图，
     * 在电视上就是「切一下就黑，等一会儿才好」。现在按进程堆上限的四分之一取
     * （192 MB 的机器上是 48 MB，装得下四个页签），老机器回落到 24 MB。
     */
    private val cacheMaxBytes = (Runtime.getRuntime().maxMemory() / 4)
        .coerceIn(24L * 1024 * 1024, 64L * 1024 * 1024)
        .toInt()

    private val cache = object : LruCache<String, Bitmap>(cacheMaxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 占位图单独放一个小缓存。
     * 以前占位图和真海报挤在同一个 LruCache 里，滚动时几十张「片名首字」会把刚下好的海报挤掉，
     * 再滚回去又得重下一遍——看起来就是「图片一直加载不出来」。
     */
    private val fallbackCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 6 条线程：海报单张只有几十 KB，瓶颈是一个个握手往返而不是带宽（图床 RTT 约 200ms）。
     * 4 条时首屏一排便要等两轮握手；6 条正好一屏铺满，且首页只在不播片时显示，
     * 不会和播放抢网卡。再多就只是排队，收益变小。
     */
    private val pool = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "poster").apply { isDaemon = true }
    }

    /** 预取 2 条线程：不抢可见格子的队头，滚到哪儿都已经有图。 */
    private val prefetcher = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "poster-prefetch").apply { isDaemon = true }
    }

    private val inflight = ConcurrentHashMap<String, Boolean>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    /** 整个图床不可达时先跳过，别让几十张海报排队去撞同一面墙。 */
    private val hostBlockedUntil = ConcurrentHashMap<String, Long>()
    private val prefetchQueue = ConcurrentHashMap.newKeySet<String>()
    private val prefetchPending = AtomicInteger()

    @Volatile private var appContext: Context? = null
    @Volatile private var diskChecked = false
    @Volatile private var diskWrites = 0

    /** 响应系统内存回收与后台切换，及时裁剪海报缓存。 */
    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                cache.evictAll()
                fallbackCache.evictAll()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                cache.trimToSize(cache.maxSize() / 3)
                fallbackCache.trimToSize(fallbackCache.maxSize() / 3)
            }
        }
    }

    /** 进程启动时调一次：记录 cacheDir，并把上次留下的海报磁盘缓存按上限裁一遍。 */
    fun warm(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        if (diskChecked) return
        synchronized(this) {
            if (diskChecked) return
            diskChecked = true
            prefetcher.execute {
                trimDisk()
                prewarmRecent()
            }
        }
    }

    /** 「设置 → 清空缓存」时调用：连同磁盘海报一起清掉。 */
    fun clearDisk(context: Context) {
        runCatching { posterDir(context.applicationContext)?.deleteRecursively() }
        cache.evictAll()
        fallbackCache.evictAll()
        failedAt.clear()
    }

    /**
     * 把 [url] 的海报贴到 [view]。同一个 url 已经贴过就不重复下载；
     * [url] 为空时展示「片名首字」暗紫底图。
     *
     * [cornerPx] 是位图的圆角半径，默认取 `R.dimen.r_card`。卡片自己有内边距时传小一点
     * （外圆角减内边距），否则图片圆角和卡片圆角的曲率对不上。见 [clipRound]。
     */
    fun bind(
        view: ImageView,
        url: String,
        wantWidth: Int = 0,
        label: String = "",
        wantHeight: Int = 0,
        skeleton: Boolean = false,
        alts: List<String> = emptyList(),
        cornerPx: Float = -1f,
    ) {
        // XML 的 clipToOutline 在 Android 9 上无效，这里保证每张海报都被裁圆角。
        view.clipRound(cornerPx)
        // 主图 + 同一部片在其他采集站的封面。图床连不上、源站删图时往后换，
        // 而不是整部片永远停在占位字上。
        val chain = (listOf(url) + alts)
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (chain.isEmpty()) {
            view.tag = null
            view.setImageBitmap(placeholder(view, label, wantWidth, wantHeight, skeleton = skeleton))
            return
        }
        warm(view.context)
        val primary = chain[0]
        val hit = chain.firstNotNullOfOrNull { cache.get(memKey(it, wantWidth)) }
        if (hit != null) {
            view.tag = primary
            view.setImageBitmap(hit)
            return
        }
        // 同一个 View 已经显示着这张图（列表复用、或同一卡片重绑）就别再盖一层占位：
        // 盖上去的真图要等一轮 IO 才回来，看起来就是「图片一闪又没了」。
        val sameImage = view.tag == primary && view.drawable != null
        view.tag = primary
        if (!sameImage) {
            view.setImageBitmap(placeholder(view, label, wantWidth, wantHeight, dim = true, skeleton = skeleton))
        }
        // 目标像素宽度在主线程算好，后台线程不再碰 View 的尺寸。
        val target = wantWidth.coerceAtLeast(view.width)
        pool.execute {
            // 列表快速滑动复用时，旧视图早已换绑其他 URL，跳过无效下载。
            if (view.tag != primary) return@execute
            var bitmap: Bitmap? = null
            for (candidate in chain) {
                bitmap = load(candidate, target, memKey(candidate, target))
                if (bitmap != null) break
                // 主图挂了就换下一张，但别在已被复用掉的 View 上白烧带宽。
                if (view.tag != primary) return@execute
            }
            val got = bitmap
            view.post {
                if (view.tag == primary) {
                    if (got != null) {
                        // 真图从 0.25 淡入到 1：占位字换成真图如果是「啪」一下硬替，
                        // 一屏十张同时跳，看着就是没打磨过。淡入只多花 200ms，观感完全不同。
                        view.animate().cancel()
                        view.alpha = 0.25f
                        view.setImageBitmap(got)
                        view.animate().alpha(1f).setDuration(200).start()
                    } else {
                        view.setImageBitmap(placeholder(view, label, wantWidth, wantHeight, skeleton = skeleton))
                    }
                }
            }
        }
    }

    /**
     * 预取：只下载进缓存，不碰任何 View。绑定第 n 项时顺手预取 n+1、n+2，
     * 滚过去时就是内存命中。
     */
    fun prefetch(url: String, wantWidth: Int = 0) {
        if (url.isBlank() || cache.get(memKey(url, wantWidth)) != null) return
        if (prefetchPending.get() >= 12) return
        if (!prefetchQueue.add(url)) return
        prefetchPending.incrementAndGet()
        prefetcher.execute {
            try {
                val key = memKey(url, wantWidth)
                if (cache.get(key) == null) {
                    failedAt[url]?.let { at ->
                        if (System.currentTimeMillis() - at < FAIL_TTL_MS) return@execute
                    }
                    load(url, wantWidth, key)
                }
            } finally {
                prefetchQueue.remove(url)
                prefetchPending.decrementAndGet()
            }
        }
    }

    /**
     * 首屏预热：片库刚到手、卡片还没建出来时，先把第一排要用的图拉进缓存。
     *
     * 卡片是等 ScrollView 布局完才会 bind 的，那时才开始下载就要多等一轮握手；
     * 图床 RTT 约 200ms，一屏六张在 4 条线程下要两轮，用户先看到的就是一片占位字。
     * 这里提前抢跑，等卡片真贴上去时大概率已经内存命中。
     */
    fun warmRow(urls: List<String>, wantWidth: Int) {
        val warm = urls.asSequence()
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)
            .toList()
        for (url in warm) {
            val key = memKey(url, wantWidth)
            if (cache.get(key) != null) continue
            // 走主线程池而不是预取线程：首排这几张就是用户马上要看的，
            // 和随后卡片自己 bind 的优先级一样，不该排在后台队列里。
            pool.execute { load(url, wantWidth, key) }
        }
    }

    /** 内存 → 磁盘 → 网络。同 URL 只允许一条线程真正去下载，其余等结果。 */
    private fun load(rawUrl: String, wantWidth: Int, key: String): Bitmap? {
        val url = normalize(rawUrl)
        val cacheKey = if (url == rawUrl) key else memKey(url, wantWidth)
        cache.get(cacheKey)?.let { return it }

        readFromDisk(url, wantWidth, cacheKey)?.let {
            rememberRecent(url, wantWidth)
            return it
        }

        failedAt[url]?.let { at ->
            if (System.currentTimeMillis() - at < FAIL_TTL_MS) return null
        }

        if (!hostAllowed(url)) return null

        if (inflight.putIfAbsent(url, true) != null) {
            // 另一条线程正在拉同一张图：别重复烧带宽，等它落盘。
            // 注意必须同时看磁盘——同一张图在 Hero（大档）和货架卡（小档）是两个内存 key，
            // 光等自己的 key 永远等不到，结果首屏第一张要空等 6 秒才放弃。
            var waited = 0
            while (waited < 6000) {
                cache.get(cacheKey)?.let { return it }
                if (!inflight.containsKey(url)) break
                runCatching { Thread.sleep(50) }
                waited += 50
                if (waited % 200 == 0) {
                    readFromDisk(url, wantWidth, cacheKey)?.let {
                        rememberRecent(url, wantWidth)
                        return it
                    }
                }
            }
            return cache.get(cacheKey) ?: readFromDisk(url, wantWidth, cacheKey)
        }

        try {
            val bytes = download(url)
            if (bytes == null) {
                failedAt[url] = System.currentTimeMillis()
                return null
            }
            val bitmap = decode(bytes, wantWidth)
            if (bitmap == null) {
                // 图床返回的是 15 字节的错误文本之类：不落盘，也别每几秒再来一次。
                failedAt[url] = System.currentTimeMillis()
                hostOf(url)?.let { lastFailure[it] = "返回内容不是图片" }
                return null
            }
            failedAt.remove(url)
            writeToDisk(url, bytes)
            // 每落盘 60 张顺手裁一次。只在 warm 里裁的话，一直开着不重启会一路涨到几十 GB。
            if (written.incrementAndGet() % 60 == 0) prefetcher.execute { trimDisk() }
            rememberRecent(url, wantWidth)
            cache.put(cacheKey, bitmap)
            return bitmap
        } finally {
            inflight.remove(url)
        }
    }

    /**
     * 图床 → 最近一次失败原因。用户看到的是一张占位图，看不出是握手失败、超时、
     * 还是图床回的压根不是图片；设置页拿这张表直接说清楚。
     */
    private val lastFailure = ConcurrentHashMap<String, String>()

    fun failures(): Map<String, String> = lastFailure.toMap()

    fun clearFailures() {
        lastFailure.clear()
    }

    private fun describeFailure(e: Throwable?): String = when {
        e is javax.net.ssl.SSLException -> "TLS 握手被拒"
        e is java.net.SocketTimeoutException -> "连接超时"
        e is java.net.UnknownHostException -> "域名解析失败"
        e is java.net.ConnectException -> "连接被拒"
        e == null -> "无响应"
        else -> e.javaClass.simpleName
    }

    /** 磁盘缓存命中：直接解码，并把结果补回内存缓存。 */
    private fun readFromDisk(url: String, wantWidth: Int, key: String): Bitmap? {
        val file = posterFile(url) ?: return null
        if (!file.exists() || file.length() <= 0L) return null
        val bitmap = decodeFile(file, wantWidth)
        if (bitmap == null) {
            // 上次写到一半或内容坏了，删掉重下。
            runCatching { file.delete() }
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        cache.put(key, bitmap)
        return bitmap
    }

    /** 下载成功后原样落盘：下次图床慢/连不上时也能先把已看过的海报显示出来。 */
    private fun writeToDisk(url: String, bytes: ByteArray) {
        val file = posterFile(url) ?: return
        val tmp = File(file.parentFile, file.name + ".part")
        runCatching {
            tmp.writeBytes(bytes)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) Log.w("Poster", "海报落盘改名失败 ${file.name}")
        }.onFailure {
            Log.w("Poster", "海报落盘失败 (${it.javaClass.simpleName})")
            runCatching { tmp.delete() }
        }
        diskWrites++
        if (diskWrites % 16 == 0) trimDisk()
    }

    /**
     * 记下「这张图、这个尺寸档最近被用过」，落 recent.txt。
     * 下次启动时 prewarmRecent() 靠它先把上一屏的图解码回内存，
     * 首帧就是真图，而不是先铺一屏占位字再慢慢换。
     */
    private fun rememberRecent(url: String, wantWidth: Int) {
        val dir = posterDir() ?: return
        val f = File(dir, "recent.txt")
        runCatching {
            val lines = if (f.exists()) {
                f.readLines().filter { it.isNotBlank() }.toMutableList()
            } else {
                ArrayList()
            }
            val tag = "$wantWidth|$url"
            lines.removeAll { it == tag }
            lines.add(tag)
            while (lines.size > 40) lines.removeAt(0)
            f.writeText(lines.joinToString("\n"))
        }
    }

    /** 启动预热：把上次用过的图按原尺寸档解码回内存，跳过网络。最多 30 张。 */
    private fun prewarmRecent() {
        val dir = posterDir() ?: return
        val f = File(dir, "recent.txt")
        if (!f.exists()) return
        val lines = runCatching { f.readLines() }.getOrNull() ?: return
        var warmed = 0
        for (line in lines.asReversed()) {
            if (warmed >= 30) break
            val sep = line.indexOf('|')
            if (sep <= 0) continue
            val w = line.substring(0, sep).toIntOrNull() ?: continue
            val url = line.substring(sep + 1)
            if (url.isBlank()) continue
            val key = memKey(url, w)
            if (cache.get(key) != null) continue
            // Startup prewarming is disk-only: missing old images must not compete with the visible row.
            if (readFromDisk(url, w, key) != null) warmed++
        }
        if (warmed > 0) Log.i("Poster", "启动预读 $warmed 张海报")
    }

    private fun trimDisk() {
        val files = posterDir()?.listFiles()?.filter { it.isFile && it.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_LIMIT) return
        val keep = DISK_LIMIT * 3 / 4
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= keep) return@forEach
            val len = f.length()
            if (f.delete()) total -= len
        }
        Log.i("Poster", "海报磁盘缓存裁剪到 ${total / 1024 / 1024} MB")
    }

    /**
     * 「还没有封面」的占位图。两种模式：
     * - 默认：品牌紫底 + 片名首字（小卡片上，一个字就是最短的身份标识）
     * - skeleton：只画对角微光渐变，不写字。Hero 横幅面积大，一个字上去会像故障，
     *   一块有层次的冷光是「正在加载」的通用语汇。
     */
    private fun placeholder(
        view: ImageView,
        label: String,
        wantWidth: Int = 0,
        wantHeight: Int = 0,
        dim: Boolean = false,
        skeleton: Boolean = false,
    ): Bitmap? {
        val text = label.trim().firstOrNull()?.toString()
        if (text == null && !skeleton) return null
        val density = view.resources.displayMetrics.density
        val lpW = view.layoutParams?.width?.takeIf { it > 0 }
        val lpH = view.layoutParams?.height?.takeIf { it > 0 }
        val w = view.width.takeIf { it > 0 } ?: wantWidth.takeIf { it > 0 } ?: lpW ?: (150 * density).toInt()
        val h = view.height.takeIf { it > 0 } ?: wantHeight.takeIf { it > 0 } ?: lpH ?: (w * 1.5f).toInt()
        if (w <= 0 || h <= 0) return null
        val key = "ph:${if (skeleton) "sk" else if (dim) 1 else 0}:${text ?: ""}:${w}x$h"
        fallbackCache.get(key)?.let { return it }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        if (skeleton) {
            // 骨架底用 skeleton_base（比页面渐变亮三档的暖灰），微光 35%。
            // 以前用 poster_fallback（近黑 #221E1A）画骨架——电视上每张占位卡就是一个黑洞，
            // 加载期间整屏读起来是「黑」。三米外要看得出「这里有一张卡正在等图」。
            val base = view.context.getColor(R.color.skeleton_base)
            canvas.drawColor(base)
            val light = Color.argb(90, 255, 255, 255)
            val sheen = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(base, light, base),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), sheen)
            fallbackCache.put(key, bitmap)
            return bitmap
        }
        val base = view.context.getColor(R.color.poster_fallback)
        canvas.drawColor(base)
        // 字号曾经是 minOf(w, h) * 0.42f，一个汉字铺满半张海报，图片没到时看起来像坏了。
        // 收到 0.22 倍，靠上的小角标，读得出片名又不喧宾夺主。
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(if (dim) 90 else 150, 255, 255, 255)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
            textSize = minOf(w, h) * 0.22f
        }
        val baseline = h / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text ?: "", w / 2f, baseline, paint)
        fallbackCache.put(key, bitmap)
        return bitmap
    }

    private fun decode(bytes: ByteArray, wantWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) {
            Log.w("Poster", "Unsupported image response (${bytes.size} bytes)")
            return null
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, wantWidth)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun decodeFile(file: File, wantWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        if (bounds.outWidth <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, wantWidth)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, options) }.getOrNull()
    }

    private fun sampleSize(sourceWidth: Int, wantWidth: Int): Int {
        val target = if (wantWidth > 0) wantWidth else 320
        var sample = 1
        while (sourceWidth / (sample * 2) >= target) sample *= 2
        return sample
    }

    /**
     * 内存缓存键带尺寸档：同一张图在 Hero（约 920px）和海报墙（约 330px）各存一份，
     * 否则先贴了小图，Hero 再拿就是放大的糊图。
     */
    /**
     * 已知同源镜像：同一套图片存储挂在多个域名下，路径完全通用。
     *
     * `image.jinyingimage.com` 在部分宽带下 TCP 能连、TLS 却被重置（实测 curl 35 /
     * ConnectionResetError，电脑和电视一样），于是这一批封面永远出不来。
     * 同一张图在 `img.jisuimage.com` 上路径一字不差，取回来 OCR 过，就是对应的那张海报。
     * 这里只做域名替换，不引入任何第三方服务。
     */
    private val HOST_ALIASES = mapOf(
        "image.jinyingimage.com" to "img.jisuimage.com",
    )

    /** 补全协议相对地址，并把已知连不上的域名换成它的同源镜像。 */
    private fun normalize(raw: String): String {
        var u = raw.trim()
        if (u.startsWith("//")) u = "https:$u"
        val schemeEnd = u.indexOf("://")
        if (schemeEnd < 0) return u
        val rest = u.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        val hostPort = if (slash < 0) rest else rest.substring(0, slash)
        val host = hostPort.substringBefore(':')
        val alias = HOST_ALIASES[host] ?: return u
        val tail = if (slash < 0) "" else rest.substring(slash)
        return u.substring(0, schemeEnd + 3) + alias + hostPort.substringAfter(':', "").let { if (it.isEmpty()) "" else ":$it" } + tail
    }

    private fun memKey(url: String, wantWidth: Int): String {
        val bucket = when {
            wantWidth <= 420 -> 0
            wantWidth <= 840 -> 1
            else -> 2
        }
        return "$url#$bucket"
    }

    private fun download(url: String): ByteArray? {
        val host = hostOf(url)
        var last: Throwable? = null
        for (attempt in 0 until 2) {
            try {
                val bytes = readResponse(url)
                if (bytes != null && host != null) {
                    hostBlockedUntil.remove(host)
                    lastFailure.remove(host)
                }
                return bytes
            } catch (e: SecurityException) {
                last = e
                break
            } catch (e: IOException) {
                // 电视网卡偶尔会被系统重置一条长连接，退避 200ms 重试一次就够，别把排队都拖死。
                last = e
                if (attempt == 0) runCatching { Thread.sleep(200) }
            } catch (e: Exception) {
                last = e
                break
            }
        }
        // 连不上就认连不上：同一图床后面几十张直接走占位图，别再一张张等握手超时。
        if (host != null && last is IOException) {
            hostBlockedUntil[host] = System.currentTimeMillis() + HOST_BACKOFF_MS
            Log.w("Poster", "Image host unreachable (${host}), skip for ${HOST_BACKOFF_MS / 1000}s")
        }
        if (host != null) lastFailure[host] = describeFailure(last)
        Log.w("Poster", "Image download failed (${last?.javaClass?.simpleName}): ${last?.message}")
        return null
    }

    private fun hostOf(url: String): String? = runCatching { URL(url).host }.getOrNull()

    private fun hostAllowed(url: String): Boolean {
        val host = hostOf(url) ?: return true
        val until = hostBlockedUntil[host] ?: return true
        if (System.currentTimeMillis() >= until) {
            hostBlockedUntil.remove(host)
            return true
        }
        return false
    }

    private fun readResponse(url: String, withReferer: Boolean = true, depth: Int = 0): ByteArray? {
        // 地址里带空格/中文时 new URL() 会直接抛，先把最常见的坏字符补上。
        val safe = url.replace(" ", "%20")
        val conn = (URL(safe).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4500
            readTimeout = 6500
            // http→https 这类跨协议跳转 HttpURLConnection 不会自己跟，下面手动处理。
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "image/*,*/*;q=0.8")
            if (withReferer) {
                setRequestProperty(
                    "Referer",
                    safe.substringBefore('/', "https://") + "//" +
                        safe.substringAfter("://").substringBefore('/') + "/",
                )
            }
        }
        var reusable = false
        try {
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank() && depth < 3) {
                    val next = if (loc.startsWith("http")) loc else URL(URL(safe), loc).toString()
                    return readResponse(next, withReferer, depth + 1)
                }
                Log.w("Poster", "Image redirect without location: $code")
                return null
            }
            if (code == 403 || code == 401) {
                // 不少国内图床「带了 Referer 才拒绝」：去掉 Referer 再试一次。
                if (withReferer) return readResponse(url, withReferer = false, depth = depth)
            }
            if (code !in 200..299) {
                Log.w("Poster", "Image HTTP $code from ${conn.url.host}")
                return null
            }
            conn.inputStream.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                var total = 0
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) {
                        Log.w("Poster", "Image exceeds download limit from ${conn.url.host}")
                        return null
                    }
                    out.write(buf, 0, n)
                }
                reusable = true
                return out.toByteArray()
            }
        } finally {
            // 读完就不要 disconnect：把 socket 交回 keep-alive 池，
            // 同一图床的几十张海报就不用一张一次 TLS 握手。
            if (!reusable) runCatching { conn.disconnect() }
        }
    }

    private val written = AtomicInteger(0)

    @Volatile private var legacyMoved = false

    private fun posterDir(context: Context? = null): File? {
        val app = context ?: appContext ?: return null
        // 放 filesDir，不放 cacheDir。
        // cacheDir 是系统随时可以整个清掉的临时区：小米电视的「清理加速」、低存储时的
        // 系统回收都会把它清空。落在那里，表现就是每次开机海报全要重新下载一遍，
        // 用户看到的是「图片加载不出来」——其实缓存根本没活过一天。
        val dir = File(app.filesDir, "posters")
        if (!dir.exists() && !dir.mkdirs()) return null
        if (!legacyMoved) {
            legacyMoved = true
            // 老版本放在 cacheDir，搬过来，别让用户白白再等一轮下载。
            runCatching {
                val legacy = File(app.cacheDir, "posters")
                if (legacy.isDirectory) {
                    var moved = 0
                    legacy.listFiles()?.forEach { f ->
                        if (f.isFile && f.length() > 0) {
                            runCatching { if (f.renameTo(File(dir, f.name))) moved++ }
                        }
                    }
                    runCatching { legacy.deleteRecursively() }
                    if (moved > 0) Log.i("Poster", "迁移 $moved 张海报缓存到 filesDir")
                }
            }
        }
        return dir
    }

    private fun posterFile(url: String): File? {
        val dir = posterDir() ?: return null
        return File(dir, sha1(url) + ".img")
    }

    private fun sha1(text: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }
}
