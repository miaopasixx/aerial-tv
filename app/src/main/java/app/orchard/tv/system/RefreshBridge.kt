package app.orchard.tv.system

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Talks to `speedagent.py`, the little keeper running on the owner's computer.
 *
 * Aerial cannot read TVBox's watch history by itself -- that database is private to TVBox, the
 * TV has no root and TVBox is not debuggable -- so the show name has to be fetched by a machine
 * that can reach the TV over adb. The two sides only share Aerial's own files folder:
 *
 *   refresh.request  (Aerial writes what it wants)
 *   refresh.status.json / speedtest.json  (the agent writes back)
 *
 * No ports, no addresses, nothing to configure. When the agent is not running the request just
 * sits there and the sheet falls back to measuring in the app.
 */
object RefreshBridge {
    private const val TAG = "RefreshBridge"

    data class Status(
        val at: Long,
        val busy: Boolean,
        val stage: String,
        val done: Int,
        val total: Int,
        val show: String,
        val updated: String,
        val error: String,
    )

    private fun dir(context: Context): File? = context.getExternalFilesDir(null)

    /** Ask for a refresh; returns the stamp the answer will carry. */
    fun request(context: Context, force: Boolean): Long {
        val at = System.currentTimeMillis()
        val body = JSONObject().put("at", at).put("force", force).toString()
        runCatching { File(dir(context), "refresh.request").writeText(body) }
            .onFailure { Log.w(TAG, "request failed", it) }
        return at
    }

    fun status(context: Context): Status? = runCatching {
        val file = File(dir(context), "refresh.status.json")
        if (!file.exists()) return null
        val o = JSONObject(file.readText())
        Status(
            at = o.optLong("at"),
            busy = o.optBoolean("busy"),
            stage = o.optString("stage"),
            done = o.optInt("done"),
            total = o.optInt("total"),
            show = o.optString("show"),
            updated = o.optString("updated"),
            error = o.optString("error"),
        )
    }.getOrNull()
}
