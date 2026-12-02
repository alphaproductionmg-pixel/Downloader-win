package mg.alphaproduction.opendm.engine

import java.io.File
import java.net.URL

/** Noms de fichiers, URLs, extensions — utilitaires purs (testables en JVM). */
object Files {

    private val BAD = Regex("[<>:\"/\\\\|?*\\x00-\\x1f]")

    private val DOWNLOADABLE = setOf(
        "mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "mpg", "mpeg", "m4v", "ts", "3gp",
        "mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "wma", "opus",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "iso", "cab",
        "exe", "msi", "msix", "appx", "apk", "dmg", "deb", "rpm", "appimage", "bin", "run",
        "pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt", "rtf",
        "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "tif", "tiff", "heic",
        "torrent", "tmp"
    )

    private val MIME_EXT = mapOf(
        "video/mp4" to "mp4", "video/x-matroska" to "mkv", "video/webm" to "webm",
        "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/flac" to "flac",
        "audio/wav" to "wav", "audio/ogg" to "ogg", "audio/mp4" to "m4a",
        "application/zip" to "zip", "application/x-rar-compressed" to "rar",
        "application/vnd.rar" to "rar", "application/x-7z-compressed" to "7z",
        "application/gzip" to "gz", "application/x-tar" to "tar",
        "application/pdf" to "pdf", "application/epub+zip" to "epub",
        "application/octet-stream" to "",
        "image/jpeg" to "jpg", "image/png" to "png",
        "application/vnd.android.package-archive" to "apk"
    )

    fun sanitize(name: String?, fallback: String = "fichier"): String {
        if (name.isNullOrBlank()) return fallback
        var n = name.replace(BAD, "_")
            .replace(Regex("[\\u202a-\\u202e\\u2066-\\u2069]"), "")
            .trim()
            .trimStart('.')
            .trim()
        if (n.isEmpty() || n == "." || n == "..") n = fallback
        if (n.length > 180) {
            val dot = n.lastIndexOf('.')
            val ext = if (dot > 0) n.substring(dot).take(12) else ""
            n = n.take(180 - ext.length) + ext
        }
        return n
    }

    fun fromDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        Regex("filename\\*\\s*=\\s*[A-Za-z0-9!#$%&+^_`{}~-]+''([^;]+)").find(header)?.let { m ->
            try {
                return java.net.URLDecoder.decode(m.groupValues[1].trim().trim('"'), "UTF-8")
            } catch (_: Exception) { /* ignore */ }
        }
        Regex("filename\\s*=\\s*\"([^\"]+)\"").find(header)?.let { return it.groupValues[1] }
        Regex("filename\\s*=\\s*([^;]+)").find(header)?.let {
            return it.groupValues[1].trim().trim('"')
        }
        return null
    }

    fun fromUrl(url: String): String? {
        return try {
            val path = URL(url).path
            val base = path.substringAfterLast('/')
            if (base.isEmpty()) return null
            val name = try { java.net.URLDecoder.decode(base, "UTF-8") } catch (_: Exception) { base }
            if (!Regex("\\.[A-Za-z0-9]{1,8}$").containsMatchIn(name)) null else name
        } catch (_: Exception) {
            null
        }
    }

    fun fromMime(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        val type = contentType.substringBefore(';').trim().lowercase()
        MIME_EXT[type]?.let { ext -> if (ext.isNotEmpty()) return "fichier.$ext" }
        return null
    }

    fun nextFree(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var i = 0
        while (candidate.exists()) {
            i++
            if (i > 9999) break
            candidate = File(dir, "$base ($i)$ext")
        }
        return candidate
    }

    fun extOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(dot + 1).lowercase() else ""
    }

    fun hasDownloadableExt(url: String): Boolean {
        return try {
            val path = URL(url).path
            val base = path.substringAfterLast('/').lowercase()
            val dot = base.lastIndexOf('.')
            dot > 0 && DOWNLOADABLE.contains(base.substring(dot + 1))
        } catch (_: Exception) {
            false
        }
    }

    fun looksLikeUrl(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val t = text.trim()
        if (t.any { it.isWhitespace() }) return false
        return try {
            val u = URL(t)
            u.protocol == "http" || u.protocol == "https"
        } catch (_: Exception) {
            false
        }
    }

    fun normalizeUrl(text: String?): String? {
        val t = text?.trim() ?: return null
        if (t.isEmpty()) return null
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(t)) return null
        if (Regex("^[\\w.-]+\\.[a-z]{2,}(/|$)", RegexOption.IGNORE_CASE).containsMatchIn(t)) {
            return "https://$t"
        }
        return null
    }

    fun mimeOf(path: String): String {
        return when (extOf(path)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "rar", "7z", "tar", "gz" -> "application/octet-stream"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "apk" -> "application/vnd.android.package-archive"
            "txt" -> "text/plain"
            "html", "htm" -> "text/html"
            else -> "application/octet-stream"
        }
    }
}
