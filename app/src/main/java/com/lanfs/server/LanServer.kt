package com.lanfs.server

import com.lanfs.meta.MetaCache
import com.lanfs.storage.Storage
import com.lanfs.thumb.ThumbSize
import com.lanfs.thumb.ThumbnailGenerator
import com.lanfs.thumb.Thumbnails
import java.io.File
import java.time.ZoneId

/**
 * The whole LAN file server: [storage] served over HTTP on [port], with
 * thumbnail caches under [cacheDir] and a [ThumbWarmer] to fill them, and a
 * photo-metadata cache beside them. Pure JVM,
 * so tests run exactly the assembly the app runs; Android concerns (locks,
 * notification) stay in the service.
 *
 * Pass port 0 to bind a free port and read it back from [localPort].
 * [gridCacheBytes] lets tests shrink the grid thumbnail budget. [zone] is the
 * phone's time zone, for EXIF times recorded without an offset.
 */
class LanServer(
    storage: Storage,
    cacheDir: File,
    generator: ThumbnailGenerator,
    port: Int,
    gridCacheBytes: Long = ThumbSize.Grid.cacheBytes,
    zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val thumbs = Thumbnails(storage, cacheDir, generator, gridCacheBytes)
    private val warmer = ThumbWarmer(storage, thumbs)
    private val meta = MetaCache(storage, File(cacheDir, "meta/images.bin"))
    private val http = HttpServer(port, FileRoutes(storage, thumbs, warmer, Api(storage, meta, zone)))

    val isRunning: Boolean get() = http.isRunning
    val localPort: Int get() = http.localPort

    /** Binds and starts serving. Throws [java.net.BindException] if the port is taken. */
    fun start() = http.start()

    /** Closes the port and every open connection immediately, cancels thumbnail pre-generation, and saves the metadata cache. */
    fun stop() {
        http.stop()
        warmer.close()
        meta.shutdown()
    }
}
