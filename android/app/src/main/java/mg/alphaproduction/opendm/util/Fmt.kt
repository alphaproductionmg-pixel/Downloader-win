package mg.alphaproduction.opendm.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {

    fun bytes(n: Long): String {
        if (!n.isFinite() || n <= 0) return "0 o"
        var v = n.toDouble()
        val units = arrayOf("o", "Ko", "Mo", "Go", "To")
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return if (i == 0 || v >= 100) "${v.toLong()} ${units[i]}" else "%.1f %s".format(v, units[i])
    }

    fun speed(n: Long): String = if (n < 1) "0 o/s" else "${bytes(n)}/s"

    fun date(ts: Long): String {
        if (ts <= 0) return ""
        return SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).format(Date(ts))
    }

    fun eta(received: Long, total: Long, speed: Long): String? {
        if (total <= 0 || speed <= 0) return null
        val rest = total - received
        if (rest <= 0) return null
        val s = (rest / speed).toInt()
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60} min ${s % 60}s"
            else -> "${s / 3600} h ${(s % 3600) / 60} min"
        }
    }

    fun iconFor(name: String?): String {
        val ext = name?.substringAfterLast('.', "")?.lowercase() ?: ""
        return when (ext) {
            "mp4", "mkv", "webm", "avi", "mov", "flv", "mpg", "ts", "m4v" -> "🎬"
            "mp3", "flac", "wav", "ogg", "m4a", "aac", "opus" -> "🎵"
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso" -> "📦"
            "exe", "msi", "apk", "dmg", "deb", "rpm" -> "🖥️"
            "jpg", "jpeg", "png", "gif", "webp", "svg" -> "🖼️"
            "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt" -> "📄"
            else -> "📁"
        }
    }
}
