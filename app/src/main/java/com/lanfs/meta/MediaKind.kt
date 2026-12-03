package com.lanfs.meta

import com.lanfs.storage.Entry

/**
 * The files LanFS treats as media: it reads their capture time and size, and makes thumbnails
 * of them. The one place that maps an extension to a kind; everything else asks [of].
 */
enum class MediaKind(val extensions: Set<String>) {
    IMAGE(setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "dng")),
    VIDEO(setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv"));

    companion object {
        private val byExtension = entries.flatMap { kind -> kind.extensions.map { it to kind } }.toMap()

        /** The kind of [entry], or null for folders and other files. */
        fun of(entry: Entry): MediaKind? = if (entry.isDirectory) null else byExtension[extension(entry.name)]

        /** Lower-case, without the dot; empty when [name] has none. */
        fun extension(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot <= 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase()
        }
    }
}
