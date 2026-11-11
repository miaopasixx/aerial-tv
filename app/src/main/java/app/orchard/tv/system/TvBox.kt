package app.orchard.tv.system

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * TVBox, as far as Aerial needs it.
 *
 * TVBox serves its own little web remote on 127.0.0.1:9978 from inside its process. Verified
 * against the APK actually installed on this TV (dex of `com.github.tvbox.osc.tk`):
 *
 *  - `POST /action` with `do=push` + `url=` opens the address as a "在线视频 · 手机·推送" entry
 *    and starts buffering it. That is the only external way in; there is no `/push/` route and
 *    no exported activity that takes a URL.
 *  - nothing answers until the process runs, so a hand-off has to start TVBox first, and the
 *    port opens a second or two *before* the activity stack settles: a push sent in that window
 *    can be answered `ok` and then swept away by TVBox's own home launch. Hence the wait for
 *    the port, the short pause after it, and the repeated pushes.
 */
object TvBox {
    private const val TAG = "TvBox"
    private const val BASE = "http://127.0.0.1:9978"
    private const val ACTION = "$BASE/action"

    /** TVBox as shipped on this TV; the other tiles are re-skinned builds of the same app. */
    private val PACKAGES = listOf(
        "com.github.tvbox.osc.tk",
        "com.tvbox.app.tv",
        "tv.box.bh",
        "com.google.android.tvv",
        "com.hisen.android.tw",
        "com.huawei.himovceie",
    )

    /** Why a hand-off did not happen, so the sheet can say something truthful. */
    enum class Failure { NONE, NOT_INSTALLED, LAUNCH_FAILED, PORT_TIMEOUT, REJECTED }

    data class Result(val ok: Boolean, val failure: Failure = Failure.NONE) {
        companion object {
            val OK = Result(true)
            fun no(f: Failure) = Result(false, f)
        }
    }

    private fun httpPost(fields: Map<String, String>): Boolean = runCatching {
        val body = fields.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
        val conn = (URL(ACTION).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 2500
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("User-Agent", "Aerial")
        }
        try {
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body) }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText().trim() }
            }.getOrNull()
            Log.d(TAG, "post $fields -> $code ${body ?: ""}")
            code in 200..299
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "post $fields failed: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrDefault(false)

    /** True once TVBox's remote is answering at all. */
    private fun alive(): Boolean = runCatching {
        val conn = (URL("$BASE/").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 1200
            readTimeout = 1500
        }
        try {
            conn.responseCode > 0
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d(TAG, "probe failed: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrDefault(false)

    private fun installedPackage(context: Context): String? {
        val pm = context.packageManager
        return PACKAGES.firstOrNull { pkg -> pm.getLaunchIntentForPackage(pkg) != null }
    }

    private fun launch(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "start $pkg failed", it) }
            .isSuccess
    }

    /** Start TVBox and wait until its remote listens; null when it never came up. */
    private suspend fun bringUp(context: Context): Failure? {
        val pkg = installedPackage(context) ?: return Failure.NOT_INSTALLED
        if (!launch(context, pkg)) return Failure.LAUNCH_FAILED
        var waited = 0L
        while (waited < 25_000L) {
            delay(400)
            waited += 400
            if (alive()) {
                // The port opens before the activity stack settles; a push this early can be lost.
                delay(2500)
                return null
            }
        }
        return Failure.PORT_TIMEOUT
    }

    /**
     * Hand [url] to TVBox. [title] is only used for the log -- TVBox names the entry itself.
     * Keeps pushing for a few seconds so a cold start cannot swallow the first attempt.
     */
    suspend fun push(context: Context?, url: String, title: String? = null): Result =
        withContext(Dispatchers.IO) {
            Log.i(TAG, "push ${title ?: ""} $url")
            val warm = alive()
            if (!warm) {
                if (context == null) return@withContext Result.no(Failure.PORT_TIMEOUT)
                bringUp(context)?.let { return@withContext Result.no(it) }
            }
            val attempts = if (warm) 2 else 3
            repeat(attempts) { i ->
                if (i > 0) delay(1800)
                if (httpPost(mapOf("do" to "push", "url" to url))) {
                    Log.i(TAG, "push accepted on attempt ${i + 1}")
                    return@withContext Result.OK
                }
            }
            Result.no(Failure.REJECTED)
        }

    /**
     * Open TVBox's own detail page for a vod it already knows: [sourceKey] is one of the sites in
     * its interface config, [vodId] that site's id.
     *
     * `do=mirror` is TVBox's own "open this" channel -- the same call its 推送 button makes when it
     * mirrors a show to another box. A broadcast to DetailReceiver does not work from here (a
     * backgrounded app cannot start activities), while this one is performed by TVBox itself, so it
     * lands reliably. What opens is the real detail page: title, plot, the whole episode list and
     * TVBox's own next-episode playback.
     */
    suspend fun openDetail(context: Context?, sourceKey: String, vodId: String): Result {
        if (sourceKey.isBlank() || vodId.isBlank()) return Result.no(Failure.REJECTED)
        return withContext(Dispatchers.IO) {
            if (!alive()) {
                if (context == null) return@withContext Result.no(Failure.PORT_TIMEOUT)
                bringUp(context)?.let { return@withContext Result.no(it) }
            }
            val fields = mapOf("do" to "mirror", "id" to vodId, "sourceKey" to sourceKey, "mirror" to "1")
            repeat(3) { i ->
                if (i > 0) delay(1200)
                if (httpPost(fields)) {
                    Log.i(TAG, "detail $sourceKey/$vodId accepted on attempt ${i + 1}")
                    return@withContext Result.OK
                }
            }
            Result.no(Failure.REJECTED)
        }
    }

    /** Ask TVBox to search [word]; its results page opens on the TV. */
    suspend fun search(context: Context?, word: String): Result =
        withContext(Dispatchers.IO) {
            val warm = alive()
            if (!warm) {
                if (context == null) return@withContext Result.no(Failure.PORT_TIMEOUT)
                bringUp(context)?.let { return@withContext Result.no(it) }
            }
            var sentAny = false
            repeat(2) { i ->
                if (i > 0) delay(1500)
                if (httpPost(mapOf("do" to "search", "word" to word))) return@withContext Result.OK
            }
            Result.no(Failure.REJECTED)
        }
}
