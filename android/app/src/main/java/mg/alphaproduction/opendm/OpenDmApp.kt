package mg.alphaproduction.opendm

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.util.BlockedHosts

class OpenDmApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createChannels()
        BlockedHosts.init(this)
        Manager.get(this)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                Manager.CH_DOWNLOADS,
                getString(R.string.notif_channel_downloads),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(
                Manager.CH_DONE,
                getString(R.string.notif_channel_done),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }
}
