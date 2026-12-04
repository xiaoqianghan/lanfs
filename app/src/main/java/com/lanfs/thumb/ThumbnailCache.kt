package com.lanfs.thumb

import com.lanfs.meta.MediaKind
import com.lanfs.storage.Entry
import com.lanfs.storage.Storage
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

/** A file to make a thumbnail of: what it is, its length in bytes, and its content from any byte offset. */
class MediaSource(val kind: MediaKind, val size: Long, val open: (offset: Long) -> InputStream)

/** Turns an image or video into encoded thumbnail bytes (JPEG), or null if it cannot be decoded. */
fun interface ThumbnailGenerator {
    /** [source] may be opened any number of times, at any offset. [quality] is JPEG 0–100. */
    fun generate(source: MediaSource, maxEdge: Int, quality: Int): ByteArray?
}

/**
 * Disk cache in front of a [ThumbnailGenerator], for one size. Built by [Thumbnails]. Keys include size and mtime so
 * an edited photo or video gets a fresh thumbnail. Generation is limited to a few at a
 * time so a grid of 500 photos doesn't decode 500 bitmaps at once.
 */
internal class ThumbnailCache(
    private val storage: Storage,
    private val dir: File,
    private val generator: ThumbnailGenerator,
    private val maxEdge: Int,
    private val quality: Int,
    concurrency: Int,
    private val maxCacheBytes: Long,
) {
    private val permits = Semaphore(concurrency)
    private val locks = ConcurrentHashMap<String, Any>()
    private val failed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Bytes on disk. Counted on first use rather than at server start, which runs on the main thread. */
    private val used by lazy { AtomicLong(dir.listFiles()?.sumOf { it.length() } ?: 0) }

    /** What [trim] leaves behind. */
    private val lowWater = maxCacheBytes * 3 / 4

    /** True once the cache holds as much as [trim] leaves behind, so filling it further ends in evictions. */
    val isFull: Boolean get() = used.get() >= lowWater

    init { dir.mkdirs() }

    fun has(entry: Entry): Boolean = File(dir, "${key(entry)}.jpg").isFile

    /** Returns the cached thumbnail file for [entry], a file of [kind], generating it if needed. */
    fun get(entry: Entry, kind: MediaKind): File? {
        val key = key(entry)
        val file = File(dir, "$key.jpg")
        if (file.isFile) return file
        if (key in failed) return null
        val lock = locks.computeIfAbsent(key) { Any() }
        try {
            synchronized(lock) {
                if (file.isFile) return file // another request made it while we waited
                permits.acquire()
                try {
                    val bytes = try {
                        generator.generate(MediaSource(kind, entry.size) { storage.open(entry.path, it) }, maxEdge, quality)
                    } catch (e: Exception) {
                        // Possibly transient (e.g. a SAF provider hiccup): don't remember it.
                        return null
                    } catch (e: OutOfMemoryError) {
                        null
                    }
                    if (bytes == null) {
                        failed.add(key)
                        return null
                    }
                    val tmp = File(dir, "$key.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file)) { tmp.delete(); return null }
                } finally {
                    permits.release()
                }
            }
        } finally {
            locks.remove(key)
        }
        if (used.addAndGet(file.length()) > maxCacheBytes) trim()
        return file
    }

    /** Deletes oldest thumbnails once the cache exceeds [maxCacheBytes], down to [lowWater]. */
    @Synchronized
    private fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= lowWater) break
            total -= f.length()
            f.delete()
        }
        used.set(total)
    }

    private fun key(e: Entry): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update("${e.path}|${e.size}|${e.lastModified}|$maxEdge".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
