package com.lanfs.thumb

import com.lanfs.storage.Entry
import com.lanfs.storage.Storage
import java.io.File

/** The renditions the web UI asks for. Disk budgets add up to the ~1.1GB the README promises. */
enum class ThumbSize(
    internal val maxEdge: Int,
    internal val quality: Int,
    internal val concurrency: Int,
    internal val cacheBytes: Long,
    internal val dirName: String,
) {
    /** Grid / list tile. */
    Grid(maxEdge = 320, quality = 80, concurrency = 2, cacheBytes = 1L shl 30, dirName = "thumbs"),

    /** Viewer stand-in for formats browsers cannot display (see [Thumbnails.needsPreview]). */
    Preview(maxEdge = 2048, quality = 88, concurrency = 1, cacheBytes = 96L shl 20, dirName = "previews"),
}

/**
 * Every thumbnail the server hands out. Owns which formats are thumbnailable,
 * which need a preview in the viewer, and one disk cache per [ThumbSize]
 * under [cacheDir]. [gridCacheBytes] overrides the [ThumbSize.Grid] budget.
 */
class Thumbnails(
    storage: Storage,
    cacheDir: File,
    generator: ThumbnailGenerator,
    gridCacheBytes: Long = ThumbSize.Grid.cacheBytes,
) {
    private val caches = ThumbSize.entries.associateWith {
        val budget = if (it == ThumbSize.Grid) gridCacheBytes else it.cacheBytes
        ThumbnailCache(storage, File(cacheDir, it.dirName), generator, it.maxEdge, it.quality, it.concurrency, budget)
    }

    /** JPEG file for [entry] at [size]; null for directories, non-images and undecodable files. */
    fun get(entry: Entry, size: ThumbSize): File? {
        if (entry.isDirectory || !isImage(entry.name)) return null
        return caches.getValue(size).get(entry)
    }

    /** Whether [entry] has a cached thumbnail at [size], without making one. */
    fun has(entry: Entry, size: ThumbSize): Boolean = caches.getValue(size).has(entry)

    /** Whether the [size] cache holds as much as its trims leave, so filling it further ends in evictions. */
    fun isFull(size: ThumbSize): Boolean = caches.getValue(size).isFull

    companion object {
        /** Formats the thumbnailer tries to decode (subject to the device's codecs). */
        private val thumbnailable = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "dng")

        /** Formats browsers cannot show; the viewer uses the [ThumbSize.Preview] JPEG instead. */
        private val previewOnly = setOf("heic", "heif", "dng")

        fun isImage(name: String): Boolean = extension(name) in thumbnailable
        fun needsPreview(name: String): Boolean = extension(name) in previewOnly

        private fun extension(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot <= 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase()
        }
    }
}
