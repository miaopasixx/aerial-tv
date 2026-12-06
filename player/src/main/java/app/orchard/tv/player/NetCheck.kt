package app.orchard.tv.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

/**
 * 轻量联网检测：区分「电视断网」和「所有站都没搜到 / 源失效」。
 * 已在 AndroidManifest.xml 声明 ACCESS_NETWORK_STATE。
 */
object NetCheck {

    @Suppress("DEPRECATION")
    fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            val info = cm.activeNetworkInfo ?: return false
            info.isConnected
        }
    }.getOrDefault(true)
}
