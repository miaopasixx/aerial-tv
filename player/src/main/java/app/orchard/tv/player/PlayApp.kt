package app.orchard.tv.player

import android.app.Application
import app.orchard.tv.system.ConfigServer

/**
 * 只是一件事：把本地取流服务拉起来。
 *
 * 端口和 Aerial 错开（Aerial 用 9998），所以两个包可以同时装在同一台电视上而不会抢 Socket。
 * 播放器自己不需要常驻进程：没有桌面、没有守卫、没有壁纸，退出就没。
 */
class PlayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ConfigServer.start(this, PORT)
    }

    companion object {
        /** 本地 HLS 转发端口。 */
        const val PORT = 9990
    }
}
