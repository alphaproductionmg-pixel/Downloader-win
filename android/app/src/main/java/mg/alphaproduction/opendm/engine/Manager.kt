package mg.alphaproduction.opendm.engine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.service.DownloadService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Gestionnaire global : file de téléchargements (concurrence illimitée ou
 * plafonnée), persistance, historique, réglages, notifications, vitesse.
 */
class Manager private constructor(private val app: Context) {

    companion object {
        const val CH_DOWNLOADS = "downloads"
        const val CH_DONE = "done"

        @Volatile
        private var instance: Manager? = null

        fun get(context: Context): Manager {
            return instance ?: synchronized(this) {
                instance ?: Manager(context.applicationContext).also { instance = it }
            }
        }
    }

    val tasks = CopyOnWriteArrayList<DownloadTask>()
    val history = CopyOnWriteArrayList<HistoryItem>()
    val settings = Settings()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "opendm-io").apply { isDaemon = true }
    }
    private val stateFile = File(app.filesDir, "opendm-state.json")
    private val reserved = HashSet<String>()
    private val limiter = TokenBucket()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var savePending = false
    private val hasUrlIndex = HashSet<String>()

    // Déclaré avant init : l'ordre d'initialisation des propriétés compte.
    private val tickRunnable = object : Runnable {
        override fun run() {
            var anyActive = false
            for (t in tasks) {
                if (t.status == Status.ACTIVE) {
                    t.tickSpeed()
                    anyActive = true
                }
            }
            if (anyActive) notifyUi()
            mainHandler.postDelayed(this, 500)
        }
    }

    init {
        load()
        mainHandler.post { maybeStart() }
        mainHandler.postDelayed(tickRunnable, 500)
    }

    // ------------------------------------------------------------ écoute UI

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyUi() {
        mainHandler.post {
            for (l in listeners) {
                try {
                    l()
                } catch (_: Exception) {
                }
            }
        }
    }

    // ------------------------------------------------------------- réglages

    fun updateSettings(partial: Settings.() -> Unit) {
        settings.apply(partial)
        limiter.rateBps = settings.limitKbps.toLong() * 1024
        scheduleSave()
        notifyUi()
    }

    // -------------------------------------------------------------- ajout

    fun hasUrl(url: String): Boolean = hasUrlIndex.contains(url)

    fun add(urlIn: String, filenameIn: String? = null): DownloadTask? {
        val url = Files.normalizeUrl(urlIn) ?: if (Files.looksLikeUrl(urlIn)) urlIn.trim() else null
            ?: throw IllegalArgumentException("URL invalide — elle doit commencer par http:// ou https://")
        val dir = settings.dir.ifBlank {
            (app.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                ?: app.filesDir).absolutePath
        }
        val task = DownloadTask(
            id = UUID.randomUUID().toString().replace("-", "").take(16),
            url = url,
            dirPath = dir,
            filenameIn = filenameIn?.let { Files.sanitize(it) },
            segmentsWanted = settings.segments.coerceIn(1, 32),
            retriesLimit = settings.retries.coerceIn(0, 50)
        )
        task.limiter = { limiter.consume(it) }
        task.onStateChange = { t -> mainHandler.post { onTaskState(t) } }

        tasks.add(task)
        hasUrlIndex.add(url)
        trimTasks()
        maybeStart()
        scheduleSave()
        notifyUi()
        return task
    }

    private fun onTaskState(t: DownloadTask) {
        when (t.status) {
            Status.COMPLETED -> {
                pushHistory(t)
                if (settings.notifications) notifyDone(t)
                DownloadService.notifyState(app)
            }
            Status.ERROR -> {
                if (settings.notifications) notifyFail(t)
                DownloadService.notifyState(app)
            }
            Status.PAUSED, Status.CANCELED -> DownloadService.notifyState(app)
            else -> Unit
        }
        if (t.status == Status.QUEUED || t.status == Status.ACTIVE || t.status == Status.PAUSED) {
            hasUrlIndex.add(t.url)
        } else {
            hasUrlIndex.remove(t.url)
        }
        maybeStart()
        scheduleSave()
        notifyUi()
    }

    private fun trimTasks() {
        val completed = tasks.filter { it.status == Status.COMPLETED }
        if (completed.size > 500) {
            val excess = completed.size - 500
            completed.take(excess).forEach { t ->
                tasks.remove(t)
                pushHistory(t, force = true)
            }
        }
    }

    // ------------------------------------------------------- file d'attente

    private fun activeCount(): Int = tasks.count { it.status == Status.ACTIVE }

    fun maybeStart() {
        val max = settings.maxConcurrent
        var active = activeCount()
        for (t in tasks) {
            if (max > 0 && active >= max) break
            if (t.status != Status.QUEUED) continue
            t.start()
            active++
        }
        if (tasks.any { it.status == Status.ACTIVE || it.status == Status.QUEUED }) {
            DownloadService.start(app)
        }
    }

    // ------------------------------------------------------------- actions

    fun pause(id: String) {
        tasks.find { it.id == id }?.pause()
        scheduleSave()
        notifyUi()
    }

    fun resume(id: String) {
        val t = tasks.find { it.id == id } ?: return
        if (t.status == Status.PAUSED || t.status == Status.ERROR || t.status == Status.CANCELED) {
            t.status = Status.QUEUED
            t.error = null
            t.fire()
            maybeStart()
        }
    }

    fun cancel(id: String) {
        tasks.find { it.id == id }?.cancel()
        scheduleSave()
        notifyUi()
    }

    fun remove(id: String) {
        val t = tasks.find { it.id == id } ?: return
        if (t.status == Status.ACTIVE) t.cancel()
        // suppression du partiel : sur Linux/Android, unlink pendant écriture
        // est sûr (l'inode vit jusqu'à la fermeture du descripteur).
        try {
            File(t.dirPath, ".${t.filename}.$id.part").delete()
        } catch (_: Exception) {
        }
        tasks.remove(t)
        hasUrlIndex.remove(t.url)
        scheduleSave()
        notifyUi()
    }

    fun pauseAll() {
        tasks.forEach { it.pause() }
        scheduleSave()
        notifyUi()
    }

    fun resumeAll() {
        tasks.forEach {
            if (it.status == Status.PAUSED || it.status == Status.ERROR) {
                it.status = Status.QUEUED
                it.error = null
                it.fire()
            }
        }
        maybeStart()
    }

    fun clearTerminal() {
        tasks.filter { it.status == Status.COMPLETED || it.status == Status.CANCELED }.forEach { t ->
            pushHistory(t, force = true)
            tasks.remove(t)
        }
        scheduleSave()
        notifyUi()
    }

    fun clearHistory() {
        history.clear()
        scheduleSave()
        notifyUi()
    }

    private fun pushHistory(t: DownloadTask, force: Boolean = false) {
        if (!force && t.completedAt == null) return
        if (history.any { it.id == t.id && it.at == t.completedAt }) return
        history.add(
            HistoryItem(
                id = t.id,
                url = t.url,
                filename = t.filename,
                path = t.finalPath,
                size = if (t.total > 0) t.total else t.received,
                at = t.completedAt ?: System.currentTimeMillis()
            )
        )
        while (history.size > 500) history.removeAt(0)
    }

    // --------------------------------------------------------------- vitesse

    fun globalSpeed(): Long = tasks.filter { it.status == Status.ACTIVE }.sumOf { it.speed }

    // ---------------------------------------------------------- notifications

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CH_DOWNLOADS,
                app.getString(R.string.notif_channel_downloads),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CH_DONE,
                app.getString(R.string.notif_channel_done),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private fun notifyDone(t: DownloadTask) {
        ensureChannels()
        try {
            NotificationManagerCompat.from(app).notify(
                t.id.hashCode(),
                NotificationCompat.Builder(app, CH_DONE)
                    .setSmallIcon(R.drawable.ic_stat_download)
                    .setContentTitle(app.getString(R.string.notif_done_title))
                    .setContentText(t.filename ?: t.url)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: SecurityException) {
        }
    }

    private fun notifyFail(t: DownloadTask) {
        ensureChannels()
        try {
            NotificationManagerCompat.from(app).notify(
                t.id.hashCode(),
                NotificationCompat.Builder(app, CH_DONE)
                    .setSmallIcon(R.drawable.ic_stat_download)
                    .setContentTitle(app.getString(R.string.notif_fail_title))
                    .setContentText("${t.filename ?: t.url} — ${t.error ?: "erreur"}")
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: SecurityException) {
        }
    }

    // ---------------------------------------------------------- persistance

    private fun scheduleSave() {
        if (savePending) return
        savePending = true
        mainHandler.postDelayed({
            savePending = false
            ioExecutor.execute { saveNow() }
        }, 600)
    }

    private fun saveNow() {
        try {
            val o = JSONObject()
            o.put(
                "settings",
                JSONObject()
                    .put("dir", settings.dir)
                    .put("segments", settings.segments)
                    .put("maxConcurrent", settings.maxConcurrent)
                    .put("retries", settings.retries)
                    .put("limitKbps", settings.limitKbps)
                    .put("notifications", settings.notifications)
                    .put("clipboard", settings.clipboard)
            )
            val arr = JSONArray()
            for (t in tasks) {
                if (t.status == Status.COMPLETED) continue
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("url", t.url)
                        .put("dirPath", t.dirPath)
                        .put("filename", t.filename ?: JSONObject.NULL)
                        .put(
                            "status",
                            if (t.status == Status.ACTIVE) Status.PAUSED.name else t.status.name
                        )
                        .put("total", t.total)
                        .put("received", t.received)
                        .put("error", t.error ?: JSONObject.NULL)
                        .put("createdAt", t.createdAt)
                        .put("finalPath", t.finalPath ?: JSONObject.NULL)
                        .put("acceptsRanges", t.acceptsRanges)
                        .put("knownTotal", t.knownTotal)
                        .put(
                            "plans",
                            JSONArray().apply {
                                t.segPlans.forEach { p ->
                                    put(
                                        JSONObject()
                                            .put("index", p.index)
                                            .put("start", p.start)
                                            .put("end", p.end)
                                            .put("open", p.open)
                                            .put("received", p.received)
                                    )
                                }
                            }
                        )
                )
            }
            o.put("tasks", arr)
            val h = JSONArray()
            for (item in history) {
                h.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("url", item.url)
                        .put("filename", item.filename ?: JSONObject.NULL)
                        .put("path", item.path ?: JSONObject.NULL)
                        .put("size", item.size)
                        .put("at", item.at)
                )
            }
            o.put("history", h)
            stateFile.writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    private fun load() {
        try {
            if (!stateFile.exists()) return
            val o = JSONObject(stateFile.readText())
            o.optJSONObject("settings")?.let { s ->
                settings.dir = s.optString("dir", "")
                settings.segments = s.optInt("segments", 8).coerceIn(1, 32)
                settings.maxConcurrent = s.optInt("maxConcurrent", 0).coerceAtLeast(0)
                settings.retries = s.optInt("retries", 5).coerceIn(0, 50)
                settings.limitKbps = s.optInt("limitKbps", 0).coerceAtLeast(0)
                settings.notifications = s.optBoolean("notifications", true)
                settings.clipboard = s.optBoolean("clipboard", true)
            }
            limiter.rateBps = settings.limitKbps.toLong() * 1024
            if (settings.dir.isBlank()) {
                settings.dir = (app.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                    ?: app.filesDir).absolutePath
            }
            try {
                File(settings.dir).mkdirs()
            } catch (_: Exception) {
            }

            val arr = o.optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val statusName = t.optString("status", "QUEUED")
                val status = try {
                    Status.valueOf(statusName)
                } catch (_: Exception) {
                    Status.QUEUED
                }
                if (status == Status.COMPLETED) continue
                val task = DownloadTask(
                    id = t.optString("id"),
                    url = t.optString("url"),
                    dirPath = t.optString("dirPath"),
                    filenameIn = if (t.isNull("filename")) null else t.optString("filename"),
                    segmentsWanted = settings.segments,
                    retriesLimit = settings.retries,
                    createdAt = t.optLong("createdAt", System.currentTimeMillis())
                )
                if (task.url.isBlank()) continue
                task.status = if (status == Status.ACTIVE) Status.PAUSED else status
                task.total = t.optLong("total", 0)
                task.error = if (t.isNull("error")) null else t.optString("error")
                task.finalPath = if (t.isNull("finalPath")) null else t.optString("finalPath")
                task.acceptsRanges = t.optBoolean("acceptsRanges", false)
                task.knownTotal = t.optLong("knownTotal", 0)
                val plans = t.optJSONArray("plans")
                if (plans != null) {
                    for (j in 0 until plans.length()) {
                        val p = plans.optJSONObject(j) ?: continue
                        val seg = SegPlan(
                            p.optInt("index", j),
                            p.optLong("start", 0),
                            p.optLong("end", -1),
                            p.optBoolean("open", false)
                        )
                        seg.received = p.optLong("received", 0)
                        task.segPlans.add(seg)
                    }
                }
                task.restoreReceived(t.optLong("received", 0))
                task.limiter = { limiter.consume(it) }
                task.onStateChange = { tk -> mainHandler.post { onTaskState(tk) } }
                tasks.add(task)
                if (task.status == Status.QUEUED || task.status == Status.ACTIVE || task.status == Status.PAUSED) {
                    hasUrlIndex.add(task.url)
                }
                reserved.add(task.finalPath ?: "")
            }

            val h = o.optJSONArray("history") ?: JSONArray()
            for (i in 0 until h.length()) {
                val item = h.optJSONObject(i) ?: continue
                history.add(
                    HistoryItem(
                        id = item.optString("id"),
                        url = item.optString("url"),
                        filename = if (item.isNull("filename")) null else item.optString("filename"),
                        path = if (item.isNull("path")) null else item.optString("path"),
                        size = item.optLong("size", 0),
                        at = item.optLong("at", 0)
                    )
                )
            }
        } catch (_: Exception) {
        }
    }

}
