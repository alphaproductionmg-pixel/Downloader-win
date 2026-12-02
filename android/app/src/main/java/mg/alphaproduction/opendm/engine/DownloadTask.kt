package mg.alphaproduction.opendm.engine

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Une tâche de téléchargement : multi-segments si le serveur le supporte,
 * reprise après pause/coupure, retries avec backoff, repli mono-connexion.
 * JVM pur (aucune dépendance Android) — testable en unitaire.
 */
class DownloadTask(
    val id: String,
    val url: String,
    val dirPath: String,
    filenameIn: String?,
    val segmentsWanted: Int,
    val retriesLimit: Int,
    val createdAt: Long = System.currentTimeMillis()
) {

    companion object {
        private const val MIN_SEG = 1024L * 1024L
        private const val RANGE_UNSUPPORTED = "RANGE_UNSUPPORTED"
    }

    // ---------------------------------------------------------- état public

    @Volatile var status: Status = Status.QUEUED
    @Volatile var error: String? = null
    @Volatile var filename: String? = filenameIn
    @Volatile var finalPath: String? = null
    @Volatile var completedAt: Long? = null
    @Volatile var speed: Long = 0
    @Volatile var total: Long = 0

    private val receivedA = AtomicLong(0)
    val received: Long get() = receivedA.get()

    var acceptsRanges: Boolean = false
    var knownTotal: Long = 0
    val segPlans = CopyOnWriteArrayList<SegPlan>()

    // ------------------------------------------------------------ runtime

    @Volatile private var paused = false
    @Volatile private var canceled = false
    @Volatile private var fellBack = false
    private val connections = CopyOnWriteArraySet<HttpURLConnection>()
    private var raf: RandomAccessFile? = null
    @Volatile private var partFile: File? = null

    @Volatile var limiter: ((Long) -> Unit)? = null
    @Volatile var onStateChange: ((DownloadTask) -> Unit)? = null

    private var lastR = 0L
    private var lastT = System.currentTimeMillis()
    @Volatile private var lastDataT = 0L

    val isTerminal: Boolean
        get() = status == Status.COMPLETED || status == Status.ERROR || status == Status.CANCELED

    fun fire() {
        onStateChange?.invoke(this)
    }

    /** Restauration de la progression depuis la persistance (chargement). */
    fun restoreReceived(value: Long) {
        receivedA.set(value)
        lastR = value
    }

    // ------------------------------------------------------------ contrôle

    fun pause() {
        if (status == Status.QUEUED) {
            status = Status.PAUSED
            error = null
            fire()
            return
        }
        if (status != Status.ACTIVE) return
        paused = true
        canceled = false
        killConnections()
    }

    fun cancel() {
        if (status == Status.QUEUED) {
            status = Status.CANCELED
            fire()
            return
        }
        if (status != Status.ACTIVE) return
        canceled = true
        paused = false
        killConnections()
    }

    private fun killConnections() {
        synchronized(connections) {
            for (c in connections) {
                try {
                    c.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopped(): Boolean = paused || canceled

    // ----------------------------------------------------------- exécution

    fun start() {
        synchronized(this) {
            if (status == Status.ACTIVE) return
            status = Status.ACTIVE
            error = null
            paused = false
            canceled = false
        }
        fellBack = false
        speed = 0
        lastR = received
        lastT = System.currentTimeMillis()
        lastDataT = lastT
        fire()

        Thread({
            try {
                probe()
                openFile()
                runWithFallback()
                if (paused) throw StopException()
                if (canceled) throw StopException()
                finish()
                status = Status.COMPLETED
                completedAt = System.currentTimeMillis()
                speed = 0
            } catch (t: Throwable) {
                speed = 0
                when {
                    paused -> {
                        status = Status.PAUSED
                        error = null
                    }
                    canceled -> {
                        status = Status.CANCELED
                        error = null
                    }
                    else -> {
                        status = Status.ERROR
                        error = t.message ?: t.toString()
                    }
                }
            } finally {
                cleanup()
                if (status == Status.CANCELED) {
                    try {
                        partFile?.delete()
                    } catch (_: Exception) {
                    }
                }
                fire()
            }
        }, "dl-$id").start()
    }

    private class StopException : Exception("stopped")

    private fun probe() {
        val meta = Fetcher.probe(url, connections)
        val newTotal = meta.total
        when {
            knownTotal > 0 && newTotal > 0 && newTotal != knownTotal -> {
                // le fichier a changé côté serveur → remise à zéro
                total = newTotal
                resetProgress()
            }
            knownTotal == 0L -> total = newTotal
            else -> total = knownTotal
        }
        acceptsRanges = meta.acceptsRanges && total > 0
        resolveNames(meta)
        planSegments()
    }

    private fun resolveNames(meta: Fetcher.Meta) {
        if (filename.isNullOrBlank()) {
            filename = Files.fromDisposition(meta.disposition)
                ?: Files.fromUrl(url)
                ?: Files.fromMime(meta.contentType)
                ?: "fichier"
        }
        filename = Files.sanitize(filename)
        val dir = File(dirPath)
        if (finalPath == null) {
            finalPath = Files.nextFree(dir, filename!!).absolutePath
        }
        if (partFile == null) {
            partFile = File(dir, ".${filename}.$id.part")
        }
    }

    private fun planSegments() {
        val existing = segPlans.toList()
        val sum = existing.sumOf { it.received }
        val valid = existing.isNotEmpty() &&
            knownTotal == total &&
            sum == received &&
            existing.all { it.open || it.received <= it.end - it.start + 1 }

        if (valid) return

        if (existing.isNotEmpty() && received != 0L) {
            // plan invalide : on repart proprement
            receivedA.set(0)
        }
        segPlans.clear()

        if (acceptsRanges && total >= MIN_SEG) {
            val maxCount = maxOf(1L, total / MIN_SEG)
            val count = maxOf(1L, min(segmentsWanted.toLong(), maxCount))
            val size = (total + count - 1) / count
            var s = 0L
            var i = 0
            while (s < total) {
                segPlans.add(SegPlan(i, s, minOf(s + size - 1, total - 1), open = false))
                s += size
                i++
            }
        } else {
            val seg = SegPlan(0, 0, if (total > 0) total - 1 else -1, open = total == 0L)
            seg.received = received
            segPlans.add(seg)
        }
        knownTotal = total
    }

    private fun resetProgress() {
        receivedA.set(0)
        segPlans.clear()
        knownTotal = 0
        try {
            raf?.setLength(0)
        } catch (_: Exception) {
        }
        planSegments()
    }

    private fun openFile() {
        val dir = File(dirPath)
        dir.mkdirs()
        if (partFile == null) {
            partFile = File(dir, ".${Files.sanitize(filename)}.$id.part")
        }
        val r = RandomAccessFile(partFile, "rw")
        val multi = segPlans.size > 1
        if (multi) {
            if (total > 0 && r.length() > total) r.setLength(total)
        } else if (r.length() != received) {
            r.setLength(maxOf(0L, received))
        }
        raf = r
    }

    private fun runWithFallback() {
        try {
            runSegments()
        } catch (e: Exception) {
            if (e.message == RANGE_UNSUPPORTED && !fellBack && !paused && !canceled) {
                fellBack = true
                acceptsRanges = false
                resetProgress()
                runSegments()
                return
            }
            throw e
        }
    }

    private fun runSegments() {
        val plans = segPlans.toList()
        if (plans.isEmpty()) throw Exception("Plan de segments vide")
        if (stopped()) return

        val latch = CountDownLatch(plans.size)
        val firstError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        for (seg in plans) {
            Thread {
                try {
                    segWorker(seg.index)
                } catch (t: Throwable) {
                    if (firstError.compareAndSet(null, t)) {
                        killConnections()
                    }
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        latch.await()
        firstError.get()?.let { throw it }
    }

    /**
     * Boucle d'essais d'un segment. Le segment est re-résolu à chaque
     * itération (le plan peut être reconstruit pendant l'exécution).
     */
    private fun segWorker(index: Int) {
        var attempts = 0
        while (true) {
            if (stopped()) return
            val seg = segPlans.getOrNull(index) ?: return
            try {
                fetchSeg(seg)
                if (stopped()) return
                if (seg.open) return
                if (seg.complete()) return
                // fin prématurée sans erreur
                attempts++
                if (attempts > retriesLimit) {
                    throw Exception("Transfert interrompu avant la fin du segment")
                }
                Thread.sleep(min(500L * attempts, 5000L))
            } catch (t: Throwable) {
                if (stopped()) return
                if (t.message == RANGE_UNSUPPORTED) throw t
                attempts++
                if (attempts > retriesLimit) throw t
                val base = min(800.0 * Math.pow(1.6, (attempts - 1).toDouble()), 15000.0).toLong()
                try {
                    Thread.sleep(base + (Math.random() * 300).toLong())
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ie
                }
            }
        }
    }

    private fun fetchSeg(seg: SegPlan) {
        val from = seg.start + seg.received
        val range: String? = when {
            !(seg.start == 0L && seg.open) ->
                if (seg.end >= 0) "bytes=$from-${seg.end}" else "bytes=$from-"
            else -> null
        }

        val conn = Fetcher.connect(url, "GET", range, connections)
        try {
            when (val code = conn.responseCode) {
                206 -> {
                    val cr = conn.getHeaderField("Content-Range") ?: ""
                    val start = Regex("bytes\\s+(\\d+)-").find(cr)
                        ?.groupValues?.get(1)?.toLongOrNull()
                    if (start != null && start != from) {
                        if (start == 0L && from > 0) {
                            if (segPlans.size == 1) {
                                seg.received = 0
                                resetProgress()
                                return
                            }
                            throw Exception(RANGE_UNSUPPORTED)
                        }
                        throw Exception("Content-Range inattendu du serveur")
                    }
                }
                200 -> {
                    if (segPlans.size > 1) throw Exception(RANGE_UNSUPPORTED)
                    if (seg.received > 0) {
                        // le serveur ignore la plage → remise à zéro puis nouvel essai
                        seg.received = 0
                        resetProgress()
                        return
                    }
                }
                416 -> throw Exception("HTTP 416 — plage non satisfaisable")
                in 400..599 -> throw Exception("Le serveur a répondu HTTP $code")
                else -> throw Exception("Réponse HTTP inattendue : $code")
            }

            val file = raf ?: throw Exception("Fichier non ouvert")
            var pos = seg.start + seg.received
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (stopped()) return
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    synchronized(file) {
                        file.seek(pos)
                        file.write(buf, 0, n)
                    }
                    pos += n
                    seg.received += n
                    receivedA.addAndGet(n.toLong())
                    lastDataT = System.currentTimeMillis()
                    limiter?.invoke(n.toLong())
                }
            }
        } finally {
            synchronized(connections) { connections.remove(conn) }
            conn.disconnect()
        }
    }

    private fun finish() {
        if (total > 0 && received < total) {
            throw Exception("Transfert incomplet ($received / $total octets)")
        }
        val r = raf
        raf = null
        try {
            r?.close()
        } catch (_: Exception) {
        }
        val part = partFile ?: throw Exception("Fichier temporaire introuvable")
        var target = File(finalPath ?: File(dirPath, Files.sanitize(filename)).absolutePath)
        if (target.exists()) {
            target = Files.nextFree(target.parentFile ?: File(dirPath), target.name)
        }
        if (!part.renameTo(target)) {
            throw Exception("Impossible de renommer le fichier final")
        }
        finalPath = target.absolutePath
        completedAt = System.currentTimeMillis()
    }

    private fun cleanup() {
        killConnections()
        synchronized(connections) { connections.clear() }
        val r = raf
        raf = null
        try {
            r?.close()
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------- vitesse

    /** Appelé périodiquement par le gestionnaire pour calculer la vitesse. */
    fun tickSpeed() {
        if (status != Status.ACTIVE) {
            speed = 0
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastDataT > 2500) {
            speed = 0
            lastR = received
            lastT = now
            return
        }
        val dt = (now - lastT) / 1000.0
        if (dt >= 0.4) {
            val inst = ((received - lastR) / dt).toLong()
            speed = if (speed > 0) (speed * 0.55 + inst * 0.45).toLong() else inst
            lastR = received
            lastT = now
        }
    }
}
