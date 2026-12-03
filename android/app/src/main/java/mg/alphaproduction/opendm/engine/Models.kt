package mg.alphaproduction.opendm.engine

/** État d'un téléchargement. */
enum class Status { QUEUED, ACTIVE, PAUSED, COMPLETED, ERROR, CANCELED }

/** Un segment du fichier (plage d'octets). */
class SegPlan(
    val index: Int,
    val start: Long,
    val end: Long,        // -1 = ouvert (taille inconnue)
    val open: Boolean
) {
    @Volatile
    var received: Long = 0

    fun length(): Long = if (open || end < 0) Long.MAX_VALUE else end - start + 1

    fun complete(): Boolean = open || received >= end - start + 1
}

/** Réglages persistés. */
data class Settings(
    var dir: String = "",
    var segments: Int = 8,
    var maxConcurrent: Int = 0,   // 0 = illimité
    var retries: Int = 5,
    var limitKbps: Int = 0,       // 0 = illimitée
    var notifications: Boolean = true,
    var clipboard: Boolean = true
)

/** Entrée d'historique (fichier terminé). */
data class HistoryItem(
    val id: String,
    val url: String,
    val filename: String?,
    val path: String?,
    val size: Long,
    val at: Long
)

/** Seau de jetons : limitation de vitesse globale. */
class TokenBucket {
    @Volatile
    var rateBps: Long = 0   // 0 = illimité

    private var tokens = 0.0
    private var last = System.currentTimeMillis()
    private val lock = Any()

    fun consume(n: Long) {
        val rate = rateBps
        if (rate <= 0 || n <= 0) return
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val elapsed = (now - last) / 1000.0
            if (elapsed > 0) {
                tokens = minOf(rate.toDouble(), tokens + elapsed * rate)
                last = now
            }
            if (tokens >= n) {
                tokens -= n
                return
            }
            val deficit = n - tokens
            val waitMs = maxOf(5L, ((deficit / rate) * 1000).toLong())
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            val after = (System.currentTimeMillis() - waitMs) / 1000.0
            tokens = minOf(rate.toDouble(), tokens + after * rate) - n
        }
    }
}
