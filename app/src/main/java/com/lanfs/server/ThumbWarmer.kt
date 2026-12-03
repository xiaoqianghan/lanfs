package com.lanfs.server

import com.lanfs.meta.MediaKind
import com.lanfs.meta.MetaCache
import com.lanfs.server.WarmState.Running
import com.lanfs.server.WarmState.Stop
import com.lanfs.storage.Entry
import com.lanfs.storage.RelPath
import com.lanfs.storage.Storage
import com.lanfs.thumb.ThumbSize
import com.lanfs.thumb.Thumbnails
import java.util.concurrent.Executors

/** A [ThumbWarmer] job, as `/api/thumbs/warm` reports it. */
sealed interface WarmState {
    data object Idle : WarmState

    /** [total] is 0 while the folder is being scanned. */
    data class Running(val under: RelPath, val total: Int, val done: Int, val generated: Int, val failed: Int) : WarmState {
        fun finish(stop: Stop) = Finished(under, total, generated, failed, stop)
    }

    /** [generated] counts the images that had no thumbnail when the job reached them. */
    data class Finished(val under: RelPath, val total: Int, val generated: Int, val failed: Int, val stop: Stop) : WarmState

    /** Sent as `stop`, lower-cased. */
    enum class Stop { COMPLETE, CACHE_FULL, CANCELLED, SCAN_TRUNCATED }
}

/**
 * Makes the grid thumbnails for every image below a folder ahead of time, newest first,
 * one at a time on a background thread. Stops once the grid cache is as full as a trim
 * leaves it, so it never evicts its own thumbnails. Keeps no progress: a rerun scans
 * again and skips the images that already have a thumbnail.
 */
class ThumbWarmer(private val storage: Storage, private val thumbs: Thumbnails) {

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "thumb-warmer").apply { isDaemon = true } }

    /** A job writes this only while it still holds the value it wrote last. */
    @Volatile var state: WarmState = WarmState.Idle
        private set

    /** Starts a job for [under] and replaces a job for any other folder. A job for [under] keeps going. */
    @Synchronized
    fun start(under: RelPath): WarmState {
        (state as? Running)?.let { if (it.under == under) return it }
        val started = Running(under, total = 0, done = 0, generated = 0, failed = 0)
        state = started
        worker.execute { run(started) }
        return started
    }

    /** Ends the running job at once. The thumbnail in progress is still written. */
    @Synchronized
    fun cancel(): WarmState {
        (state as? Running)?.let { state = it.finish(Stop.CANCELLED) }
        return state
    }

    /** Cancels the job and lets the worker thread end. */
    fun close() {
        cancel()
        worker.shutdown()
    }

    /** Replaces [from] with [to], unless [start] or [cancel] has replaced [from] already. */
    @Synchronized
    private fun advance(from: Running, to: WarmState): Boolean {
        if (state !== from) return false
        state = to
        return true
    }

    private fun run(started: Running) {
        // Once the job is replaced, its walk sees no more folders and ends at once.
        val listing = object : Storage by storage {
            override fun list(path: RelPath) = if (state === started) storage.list(path) else null
        }
        // No time filter, so the walk reads no file content and this cache stays empty.
        val scan = Api(listing, MetaCache(listing, file = null))
            .walk(SearchQuery(under = started.under, isDirectory = false, limit = Int.MAX_VALUE))
        val images = scan.results.filter { MediaKind.of(it) == MediaKind.IMAGE }.sortedByDescending { it.lastModified }
        var current = started.copy(total = images.size)
        if (!advance(started, current)) return
        for (entry in images) {
            val next = when {
                thumbs.has(entry, ThumbSize.Grid) -> current.copy(done = current.done + 1)
                thumbs.isFull(ThumbSize.Grid) -> {
                    advance(current, current.finish(Stop.CACHE_FULL))
                    return
                }
                generate(entry) -> current.copy(done = current.done + 1, generated = current.generated + 1)
                else -> current.copy(done = current.done + 1, failed = current.failed + 1)
            }
            if (!advance(current, next)) return
            current = next
        }
        advance(current, current.finish(if (scan.truncated) Stop.SCAN_TRUNCATED else Stop.COMPLETE))
    }

    /** A thumbnail that cannot be written counts as failed instead of ending the job. */
    private fun generate(entry: Entry): Boolean = try {
        thumbs.get(entry, ThumbSize.Grid) != null
    } catch (e: Exception) {
        false
    }
}
