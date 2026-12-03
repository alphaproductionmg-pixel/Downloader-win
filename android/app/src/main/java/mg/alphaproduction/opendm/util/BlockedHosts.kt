package mg.alphaproduction.opendm.util

import android.content.Context

/**
 * Domaines bloqués **définitivement** par l'utilisateur via le dialogue
 * « Lien extérieur » (Ouvrir / Bloquer définitivement).
 * Persisté dans SharedPreferences ; les fonctions pures (parse/matches)
 * sont testables en JVM.
 */
object BlockedHosts {
    private const val PREFS = "opendm"
    private const val KEY = "blocked_hosts"

    private val lock = Any()
    private var hosts: MutableSet<String>? = null

    /** À appeler une fois au démarrage de l'application. */
    fun init(context: Context) {
        synchronized(lock) {
            if (hosts != null) return
            val raw = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, "") ?: ""
            hosts = parse(raw)
        }
    }

    /** Analyse la liste persistée (séparateur virgule ou saut de ligne). */
    fun parse(raw: String): MutableSet<String> =
        raw.split(',', '\n')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toMutableSet()

    /** true si host correspond à un domaine bloqué (exact ou sous-domaine). */
    fun matches(host: String?, blocked: Set<String>): Boolean {
        if (host.isNullOrEmpty()) return false
        val h = host.lowercase()
        for (b in blocked) {
            if (h == b || h.endsWith(".$b")) return true
        }
        return false
    }

    /** true si ce domaine a été bloqué définitivement par l'utilisateur. */
    fun contains(host: String?): Boolean {
        synchronized(lock) {
            val set = hosts ?: return false
            return matches(host, set)
        }
    }

    /** Ajoute un domaine à la liste persistée. */
    fun add(context: Context, host: String) {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return
        synchronized(lock) {
            val set = hosts ?: mutableSetOf<String>().also { hosts = it }
            if (set.add(h)) {
                context.applicationContext
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY, set.sorted().joinToString(","))
                    .apply()
            }
        }
    }

    /** Débloque tous les domaines (réglages). */
    fun clear(context: Context) {
        synchronized(lock) {
            hosts = mutableSetOf()
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY)
                .apply()
        }
    }

    /** Nombre de domaines bloqués (diagnostic). */
    fun count(): Int = synchronized(lock) { hosts?.size ?: 0 }
}
