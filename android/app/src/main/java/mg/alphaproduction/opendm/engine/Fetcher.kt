package mg.alphaproduction.opendm.engine

import java.net.HttpURLConnection
import java.net.URL

/**
 * Requêtes HTTP(S) : sondage (taille / support des plages / nom du fichier)
 * et ouverture de connexions segmentées. JVM pur — testable sans Android.
 */
object Fetcher {

    const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36 OpenDM/1.0"

    const val RANGE_UNSUPPORTED = "RANGE_UNSUPPORTED"

    data class Meta(
        val total: Long,          // 0 = inconnu
        val acceptsRanges: Boolean,
        val contentType: String?,
        val disposition: String?
    )

    /**
     * Ouvre une connexion en suivant manuellement les redirections (max 10).
     * La connexion est enregistrée dans [registry] (permet la déconnexion
     * depuis pause()/cancel()).
     */
    fun connect(
        urlIn: String,
        method: String,
        range: String?,
        registry: MutableSet<HttpURLConnection>?
    ): HttpURLConnection {
        var url = urlIn
        var redirects = 10
        while (true) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 45_000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Accept", "*/*")
            if (range != null) conn.setRequestProperty("Range", range)
            conn.requestMethod = method
            registry?.let { synchronized(it) { it.add(conn) } }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                    ?: throw Exception("Redirection HTTP $code sans en-tête Location")
                registry?.let { synchronized(it) { it.remove(conn) } }
                conn.disconnect()
                url = URL(URL(url), loc).toString()
                redirects--
                if (redirects < 0) throw Exception("Trop de redirections")
                continue
            }
            return conn
        }
    }

    /** Interroge le serveur : taille, support Range, type et nom du fichier. */
    fun probe(url: String, registry: MutableSet<HttpURLConnection>): Meta {
        var len: Long? = null
        var ranges = false
        var ct: String? = null
        var cd: String? = null

        // 1) HEAD (rapide, parfois refusé)
        try {
            val c = connect(url, "HEAD", null, registry)
            if (c.responseCode in 200..299) {
                len = c.getHeaderField("Content-Length")?.toLongOrNull()
                ranges = (c.getHeaderField("Accept-Ranges") ?: "").contains("bytes", true)
                ct = c.getHeaderField("Content-Type")
                cd = c.getHeaderField("Content-Disposition")
            }
            c.disconnect()
        } catch (_: Exception) {
            // on retombe sur une requête avec plage
        }

        // 2) GET plage 0-0 (fiable)
        if (len == null || !ranges) {
            val c = connect(url, "GET", "bytes=0-0", registry)
            when (val code = c.responseCode) {
                206 -> {
                    val cr = c.getHeaderField("Content-Range") ?: ""
                    len = Regex("bytes\\s+\\d+-\\d+/(\\d+)").find(cr)
                        ?.groupValues?.get(1)?.toLongOrNull() ?: len
                    ranges = true
                }
                200 -> {
                    len = c.getHeaderField("Content-Length")?.toLongOrNull() ?: len
                    ranges = false
                }
                in 400..599 -> {
                    c.disconnect()
                    throw Exception("Le serveur a répondu HTTP $code")
                }
            }
            ct = ct ?: c.getHeaderField("Content-Type")
            cd = cd ?: c.getHeaderField("Content-Disposition")
            c.disconnect()
        }

        return Meta(len ?: 0L, ranges && (len ?: 0L) > 0, ct, cd)
    }
}
