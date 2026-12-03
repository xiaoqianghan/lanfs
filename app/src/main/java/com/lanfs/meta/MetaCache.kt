package com.lanfs.meta

import com.lanfs.storage.Entry
import com.lanfs.storage.Storage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * [ImageMeta] per file, cached in memory and in [file] so a second search reads no file
 * content. Like the thumbnail cache, a record is keyed by path and only reused while the
 * file's size and mtime still match, so an edited or replaced photo is read again.
 *
 * Records are 44 bytes on disk and ~100 in memory (primitives only; [ImageMeta] is built on read). Up to [capacity] are kept, least
 * recently used dropped first; the default covers one full search ([com.lanfs.server.Api.SCAN_BUDGET]),
 * because a smaller LRU would evict a large tree's first files before the next search reached them.
 */
class MetaCache(
    private val storage: Storage,
    private val file: File?,
    private val capacity: Int = 200_000,
    private val threads: Int = 4,
) {
    private class Record(
        val size: Long,
        val modified: Long,
        /** [ImageMeta.taken], wall-clock, as if it were UTC, in epoch seconds, or [NONE_LONG]. */
        val taken: Long,
        /** [ImageMeta.takenOffset] in seconds, or [NONE_INT]. */
        val offset: Int,
        /** 0 when unknown. */
        val width: Int,
        val height: Int,
    ) {
        constructor(size: Long, modified: Long, m: ImageMeta) : this(
            size, modified,
            m.taken?.toEpochSecond(ZoneOffset.UTC) ?: NONE_LONG,
            m.takenOffset?.totalSeconds ?: NONE_INT,
            m.width ?: 0, m.height ?: 0,
        )

        fun meta() = ImageMeta(
            taken = if (taken == NONE_LONG) null else LocalDateTime.ofEpochSecond(taken, 0, ZoneOffset.UTC),
            takenOffset = if (offset == NONE_INT) null else ZoneOffset.ofTotalSeconds(offset),
            width = width.takeIf { it > 0 },
            height = height.takeIf { it > 0 },
        )
    }

    /** Path hash -> record. 64-bit FNV-1a; a collision would also need equal size and mtime to matter. */
    private val records = object : LinkedHashMap<Long, Record>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Record>?) = size > capacity
    }
    private var loaded = file == null
    private var dirty = false
    /** Started on the first read, so a cache that only answers from memory owns no threads. */
    private val pool: ExecutorService by lazy {
        Executors.newFixedThreadPool(threads) { r -> Thread(r, "meta-reader").apply { isDaemon = true } }
    }
    @Volatile private var poolStarted = false

    /** Files whose content was read, for tests and timing. */
    val reads = AtomicLong()

    /** The cached metadata for [e], or null if it has not been read (or the file changed since). */
    fun cached(e: Entry): ImageMeta? = synchronized(records) {
        load()
        records[key(e)]?.takeIf { it.size == e.size && it.modified == e.lastModified }?.meta()
    }

    /**
     * Metadata for every entry in [entries], reading the uncached ones on [threads] threads.
     * A file that cannot be opened maps to [ImageMeta.EMPTY] and is not remembered, so the next
     * request tries it again (SAF providers fail transiently).
     */
    fun getAll(entries: Collection<Entry>): Map<Entry, ImageMeta> {
        val out = HashMap<Entry, ImageMeta>(entries.size * 2)
        val missing = ArrayList<Entry>()
        for (e in entries) cached(e)?.let { out[e] = it } ?: missing.add(e)
        if (missing.isEmpty()) return out
        poolStarted = true
        val futures = missing.map { e -> e to pool.submit(Callable { readFile(e) }) }
        for ((e, f) in futures) {
            val meta = try {
                f.get()
            } catch (ex: ExecutionException) {
                null
            }
            if (meta != null) {
                synchronized(records) {
                    records[key(e)] = Record(e.size, e.lastModified, meta)
                    dirty = true
                }
            }
            out[e] = meta ?: ImageMeta.EMPTY
        }
        return out
    }

    private fun readFile(e: Entry): ImageMeta? {
        reads.incrementAndGet()
        return try {
            ImageMetaReader.read(e.size) { offset -> storage.open(e.path, offset) }
        } catch (ex: IOException) {
            null
        } catch (ex: SecurityException) {
            null
        }
    }

    /** Writes the records to [file] if any were added since the last save. */
    fun save() {
        val f = file ?: return
        val snapshot = synchronized(records) {
            if (!dirty) return
            dirty = false
            records.entries.map { it.key to it.value }
        }
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered(64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(snapshot.size)
                for ((k, r) in snapshot) {
                    out.writeLong(k)
                    out.writeLong(r.size)
                    out.writeLong(r.modified)
                    out.writeLong(r.taken)
                    out.writeInt(r.offset)
                    out.writeInt(r.width)
                    out.writeInt(r.height)
                }
            }
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (e: IOException) {
            synchronized(records) { dirty = true }
        }
    }

    fun shutdown() {
        if (poolStarted) pool.shutdownNow()
        save()
    }

    /** Reads [file] once, on first use. A missing, stale-format or damaged file starts empty. */
    private fun load() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        if (!f.isFile) return
        try {
            DataInputStream(f.inputStream().buffered(64 * 1024)).use { input ->
                if (input.readInt() != MAGIC) return
                val n = input.readInt()
                repeat(minOf(n, capacity)) {
                    val k = input.readLong()
                    records[k] = Record(input.readLong(), input.readLong(), input.readLong(), input.readInt(), input.readInt(), input.readInt())
                }
            }
        } catch (e: Exception) {
            records.clear()
        }
    }

    private fun key(e: Entry): Long {
        var h = -0x340d631b7bdddcdbL // FNV offset basis
        for (c in e.path.toString()) {
            h = (h xor c.code.toLong()) * 0x100000001b3L
        }
        return h
    }

    private companion object {
        const val MAGIC = 0x4C4D4501 // "LME" v1
        const val NONE_LONG = Long.MIN_VALUE
        const val NONE_INT = Int.MIN_VALUE
    }
}
