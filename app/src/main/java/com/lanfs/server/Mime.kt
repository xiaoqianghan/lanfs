package com.lanfs.server

object Mime {
    private val types = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic", "heif" to "image/heif",
        "avif" to "image/avif", "svg" to "image/svg+xml", "ico" to "image/x-icon", "dng" to "image/x-adobe-dng",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm", "mkv" to "video/x-matroska",
        "mov" to "video/quicktime", "3gp" to "video/3gpp", "avi" to "video/x-msvideo",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "ogg" to "audio/ogg",
        "opus" to "audio/opus", "wav" to "audio/wav", "flac" to "audio/flac", "amr" to "audio/amr",
        "txt" to "text/plain; charset=utf-8", "log" to "text/plain; charset=utf-8", "md" to "text/plain; charset=utf-8",
        "csv" to "text/csv; charset=utf-8", "json" to "application/json", "xml" to "application/xml",
        "html" to "text/html; charset=utf-8", "htm" to "text/html; charset=utf-8",
        "pdf" to "application/pdf", "zip" to "application/zip", "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar", "gz" to "application/gzip", "tar" to "application/x-tar",
        "apk" to "application/vnd.android.package-archive",
        "doc" to "application/msword", "xls" to "application/vnd.ms-excel", "ppt" to "application/vnd.ms-powerpoint",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    /** Formats the thumbnailer tries to decode (subject to the device's codecs). */
    private val thumbnailable = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase()
    }

    fun of(name: String): String = types[extension(name)] ?: "application/octet-stream"

    fun isImage(name: String): Boolean = extension(name) in thumbnailable
}
