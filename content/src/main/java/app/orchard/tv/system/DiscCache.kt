package app.orchard.tv.system

import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 磁盘滑窗缓存：播过的分片落在本地，卡了能立刻补上，重播就是零等待。
 *
 * 为什么是「滑窗」而不是「整集缓存」：一集 60 分钟、两三千个分片，整集缓存能吃掉几十 GB。
 * 只需要记住播放器**已经走到哪**，只留当前点之后的一小段。字节封顶 + 队首淘汰，
 * 顺序播放时留下的正好是还没播的，回退（往回拖进度条）也还热着。
 *
 * 缓存键是分片的绝对地址，所以跨源、跨会话都通用；换源后时间轴对齐靠 [HlsArbiter]，
 * 这里只保证「同一个字节不拉第二遍」。
 */
object DiscCache {
    private const val TAG = "DiscCache"

    /** 默认封顶 80 MB：够放几十分钟的一集，又不至于把电视存储吃光。 */
    @Volatile var limitBytes: Long = 80L * 1024 * 1024

    private val dir = ConcurrentHashMap<String, File>()     // 进程内复用同一个文件夹句柄
    private val order = ArrayDeque<String>()
    private val sizes = ConcurrentHashMap<String, Long>()
    private val inflight = ConcurrentHashMap<String, Boolean>()
    @Volatile private var total: Long = 0L

    fun root(context: android.content.Context): File =
        dir.getOrPut("root") {
            File(context.cacheDir, "hls").apply {
                if (!exists() && !mkdirs()) Log.w(TAG, "建不了缓存目录 $absolutePath")
            }
        }

    /** 这一片在不在本地。不读文件头，只信自己的账本。 */
    fun has(url: String): Boolean = sizes.containsKey(key(url))

    /**
     * 取一片：命中就返回本地文件，没有返回 null（由调用方去 [put]）。
     * 拿到的是「已经写完」的文件，因为 [put] 先写临时文件再改名。
     */
    fun get(url: String): File? = fileFor(url)?.takeIf { it.length() > 0L }

    fun put(url: String, bytes: ByteArray, context: android.content.Context) {
        if (bytes.isEmpty()) return
        // 这里主动建目录：get 没有 context 不能建，put 有。
        val target = File(root(context), key(url) + ".ts")
        val tmp = File(target.parentFile, target.name + ".part")
        runCatching {
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }.onFailure {
            Log.w(TAG, "put 写盘失败", it)
            runCatching { tmp.delete() }
            return
        }
        val old = sizes[key(url)]
        if (old != null) {
            total -= old
        } else {
            order.addLast(key(url))
        }
        sizes[key(url)] = bytes.size.toLong()
        total += bytes.size.toLong()
        trim(context)
    }

    /** 同一个地址只让一个下载进来，避免播放器和预取同时拉一遍。 */
    fun claim(url: String): Boolean = inflight.putIfAbsent(key(url), true) == null

    fun release(url: String) {
        inflight.remove(key(url))
    }

    /** 只清缓存，不动设置和会话。换片、退出时调。 */
    fun clear(context: android.content.Context) {
        root(context).listFiles()?.forEach { runCatching { it.delete() } }
        order.clear()
        sizes.clear()
        total = 0L
    }

    private fun fileFor(url: String): File? {
        // 没拿到 context 时 root 是空的：这种情况必须返回 null 让调用方走网络，
        // 而不是拼出一个 /dev/null/xxx.ts 的地址写盘失败。
        val root = dir["root"] ?: return null
        return File(root, key(url) + ".ts")
    }

    /**
     * 从队首删。删到总字节落到封顶以下，或者队列为空。
     * 顺序播放时队首就是最老的、已经播完的；所以删的正好是不再需要的。
     */
    private fun trim(context: android.content.Context) {
        if (total <= limitBytes) return
        val root = root(context)
        var guard = 0
        while (total > limitBytes && order.isNotEmpty() && guard < 10_000) {
            guard++
            val key = order.pollFirst() ?: break
            val size = sizes.remove(key) ?: continue
            val file = File(root, key + ".ts")
            if (runCatching { file.delete() }.getOrDefault(false) || !file.exists()) {
                total -= size
            } else {
                // 删不掉（被占用）就放回去，别让账本和磁盘对不上
                order.addLast(key)
                sizes[key] = size
                break
            }
        }
        if (total < 0) total = 0
        if (total > limitBytes) {
            Log.d(TAG, "cache ${total / 1024 / 1024}MB 超过封顶，但队首删不掉")
        }
    }

    /** 地址当文件名会超长且含非法字符：取 SHA-256 的前 32 位十六进制。 */
    private fun key(url: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray())
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun stats(): String = "${sizes.size} 片 · ${total / 1024 / 1024} MB"
}
