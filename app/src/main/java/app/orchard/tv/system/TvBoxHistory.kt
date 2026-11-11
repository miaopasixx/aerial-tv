package app.orchard.tv.system

import android.content.Context
import android.content.Intent
import android.util.Log
import app.orchard.tv.guard.HomeGuardService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * TVBox's own 历史 page, read through the accessibility service.
 *
 * The watch history lives in a database no other app may touch, but TVBox does show it on screen,
 * and the guard service can read (and click) that screen. So: 拉起到前台 → 点「历史」→ 读标题 →
 * 回桌面. Two or three seconds of TVBox on screen, and the answer is exact instead of guessed.
 *
 * Results are cached for a few minutes so opening the panel twice does not flap the screen twice.
 */
object TvBoxHistory {
    private const val TAG = "TvBoxHistory"
    private const val FILE = "tvbox_history.txt"
    private const val FRESH_MS = 10 * 60_000L

    private val PACKAGES = listOf(
        "com.github.tvbox.osc.tk", "com.tvbox.app.tv", "tv.box.bh",
        "com.google.android.tvv", "com.hisen.android.tw", "com.huawei.himovceie",
    )

    private fun file(context: Context) = File(context.getExternalFilesDir(null), FILE)

    /** Cached list, or null when it is missing or older than [FRESH_MS]. */
    fun cached(context: Context): List<String>? = runCatching {
        val f = file(context)
        if (!f.exists()) return null
        val lines = f.readText().split('\n')
        val at = lines.firstOrNull()?.trim()?.toLongOrNull() ?: return null
        if (System.currentTimeMillis() - at > FRESH_MS) return null
        lines.drop(1).map { it.trim() }.filter { it.isNotBlank() }
    }.getOrNull()

    fun save(context: Context, titles: List<String>) = runCatching {
        file(context).writeText(
            (listOf(System.currentTimeMillis().toString()) + titles).joinToString(System.lineSeparator())
        )
    }.isSuccess

    /** Bring TVBox up, read its history page, come back. Empty when the guard is not running. */
    suspend fun fetch(context: Context, limit: Int = 8): List<String> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val pkg = PACKAGES.firstOrNull { pm.getLaunchIntentForPackage(it) != null }
        if (pkg == null) return@withContext emptyList()
        val intent = pm.getLaunchIntentForPackage(pkg)?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ?: return@withContext emptyList()
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "cannot raise TVBox", it); return@withContext emptyList() }
        delay(1200)
        val titles = runCatching { HomeGuardService.readTvBoxHistory(limit) }
            .onFailure { Log.w(TAG, "history read failed", it) }
            .getOrDefault(emptyList())
        if (titles.isNotEmpty()) save(context, titles)
        Log.i(TAG, "history: $titles")
        titles
    }
}
