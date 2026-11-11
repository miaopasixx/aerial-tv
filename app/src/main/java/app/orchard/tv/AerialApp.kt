package app.orchard.tv

import android.app.Application
import app.orchard.tv.system.ConfigServer

/**
 * Started before any activity, so TVBox can fetch its interface config
 * (http://127.0.0.1:9998/tvbox.json) from the moment this launcher is up -- including the first
 * start after a reboot, which is exactly when TVBox is likely to be launched next.
 */
class AerialApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ConfigServer.start(this)
    }
}
