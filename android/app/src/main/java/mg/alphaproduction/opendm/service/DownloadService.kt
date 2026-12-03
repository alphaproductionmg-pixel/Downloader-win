package mg.alphaproduction.opendm.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.engine.Status

/**
 * Service de premier plan : maintient la notification de progression
 * tant que des téléchargements tournent, puis s'arrête tout seul.
 */
class DownloadService : Service() {

    companion object {
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // canard : le service tourne déjà ou le système refuse
            }
        }

        /** Appelé quand l'état des tâches change (départ/fin). */
        fun notifyState(context: Context) {
            // le service se surveille lui-même dans sa boucle
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var idleTicks = 0

    private val loop = object : Runnable {
        override fun run() {
            val manager = Manager.get(applicationContext)
            val active = manager.tasks.count {
                it.status == Status.ACTIVE || it.status == Status.QUEUED
            }
            if (active > 0) {
                idleTicks = 0
                updateNotification(manager)
                handler.postDelayed(this, 1000)
            } else {
                idleTicks++
                if (idleTicks >= 3) {
                    stopForegroundCompat()
                    stopSelf()
                } else {
                    handler.postDelayed(this, 1000)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        handler.removeCallbacks(loop)
        handler.post(loop)
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notif = buildNotification(Manager.get(applicationContext))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this, NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun stopForegroundCompat() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotification(manager: Manager) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.notify(NOTIF_ID, buildNotification(manager))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(manager: Manager): android.app.Notification {
        val active = manager.tasks.filter { it.status == Status.ACTIVE }
        val queued = manager.tasks.count { it.status == Status.QUEUED }
        val totalBytes = active.sumOf { it.total }
        val doneBytes = active.sumOf { it.received }
        val speed = manager.globalSpeed()

        val title = if (active.isNotEmpty()) {
            "${active.size} téléchargement(s) en cours"
        } else {
            "$queued en attente"
        }
        val text = buildString {
            append(formatBytes(speed)).append("/s")
            if (totalBytes > 0) {
                append(" · ").append(formatBytes(doneBytes))
                append(" / ").append(formatBytes(totalBytes))
            }
        }

        val builder = NotificationCompat.Builder(this, Manager.CH_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (totalBytes > 0) {
            val pct = ((doneBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun formatBytes(n: Long): String {
        if (n <= 0) return "0 o"
        var v = n.toDouble()
        val units = arrayOf("o", "Ko", "Mo", "Go", "To")
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return if (i == 0 || v >= 100) "${v.toLong()} ${units[i]}" else "%.1f %s".format(v, units[i])
    }
}
