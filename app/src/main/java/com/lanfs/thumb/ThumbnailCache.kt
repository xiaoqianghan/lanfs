package com.lanfs.thumb

import com.lanfs.storage.Entry
import com.lanfs.storage.Storage
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/** Turns an image into encoded thumbnail bytes (JPEG), or null if it cannot be decoded. */
fun interface ThumbnailGenerator {
    /** [open] may be called more than once (bounds pass, EXIF pass, decode pass). */
    fun generate(open: () -> InputStream, maxEdge: Int): ByteArray?
}

/**
 * Disk cache in front of a [ThumbnailGenerator]. Keys include size and mtime so
 * an edited photo gets a fresh thumbnail. Generation is limited to a few at a
 * time so a grid of 500 photos doesn't decode 500 bitmaps at once.
 */
class ThumbnailCache(
    private val storage: Storage,
    private val dir: File,
    private val generator: ThumbnailGenerator,
    val maxEdge: Int = 320,
    concurrency: Int = 2,
    private val maxCacheBytes: Long = 256L * 1024 * 1024,
) {
    private val permits = Semaphore(concurrency)
    private val locks = ConcurrentHashMap<String, Any>()
    private val failed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val writes = AtomicInteger()

    init { dir.mkdirs() }

    /** Returns the cached thumbnail file for [entry], generating it if needed. */
    fun get(entry: Entry): File? {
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
                        generator.generate({ storage.open(entry.path) }, maxEdge)
                    } catch (e: Exception) {
                        null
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
        if (writes.incrementAndGet() % 200 == 0) trim()
        return file
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        failed.clear()
    }

    /** Deletes oldest thumbnails once the cache exceeds [maxCacheBytes]. */
    internal fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxCacheBytes * 3 / 4) break
            total -= f.length()
            f.delete()
        }
    }

    private fun key(e: Entry): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update("${e.path}|${e.size}|${e.lastModified}|$maxEdge".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
