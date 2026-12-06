package app.orchard.tv.player

import android.content.Context

/**
 * 播放页的「记住我」：倍速与锁源偏好。
 *
 * 电视上看剧基本是连着看：这一集调成 1.5x，下一集没理由又跳回 1.0x；
 * 用户主动锁定某条源后，进出播放页/详情页也保持锁定状态。
 */
object PlayPrefs {
    private const val PREF = "aerial_play"
    private const val SPEED = "speed"
    private const val ASPECT = "aspect"
    private const val LOCK = "lock:"
    private const val INTRO = "intro:"
    private const val AUTO_SWITCH = "auto_switch"

    fun autoSwitchEnabled(context: Context): Boolean = prefs(context).getBoolean(AUTO_SWITCH, true)

    fun saveAutoSwitchEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(AUTO_SWITCH, enabled).apply()
    }

    fun speed(context: Context): Float = prefs(context).getFloat(SPEED, 1f)

    fun saveSpeed(context: Context, value: Float) {
        prefs(context).edit().putFloat(SPEED, value).apply()
    }

    fun aspectMode(context: Context): Int = prefs(context).getInt(ASPECT, 0)

    fun saveAspectMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(ASPECT, mode).apply()
    }

    fun introSkipMs(context: Context, show: String): Long {
        val key = app.orchard.tv.system.MacCms.squashName(show)
        if (key.isBlank()) return 0L
        return prefs(context).getLong(INTRO + key, 0L).coerceAtLeast(0L)
    }

    fun saveIntroSkipMs(context: Context, show: String, ms: Long) {
        val key = app.orchard.tv.system.MacCms.squashName(show)
        if (key.isBlank()) return
        val edit = prefs(context).edit()
        if (ms <= 0L) edit.remove(INTRO + key) else edit.putLong(INTRO + key, ms)
        edit.apply()
    }

    fun lockedSite(context: Context, show: String): String? {
        if (show.isBlank()) return null
        return prefs(context).getString(LOCK + show, null)?.takeIf { it.isNotBlank() }
    }

    fun saveLockedSite(context: Context, show: String, site: String?) {
        if (show.isBlank()) return
        val edit = prefs(context).edit()
        if (site.isNullOrBlank()) edit.remove(LOCK + show) else edit.putString(LOCK + show, site)
        edit.apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
