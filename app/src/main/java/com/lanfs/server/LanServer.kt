package com.lanfs.server

import com.lanfs.storage.Storage
import com.lanfs.thumb.ThumbSize
import com.lanfs.thumb.ThumbnailGenerator
import com.lanfs.thumb.Thumbnails
import java.io.File

/**
 * The whole LAN file server: [storage] served over HTTP on [port], with
 * thumbnail caches under [cacheDir] and a [ThumbWarmer] to fill them. Pure JVM,
 * so tests run exactly the assembly the app runs; Android concerns (locks,
 * notification) stay in the service.
 *
 * Pass port 0 to bind a free port and read it back from [localPort].
 * [gridCacheBytes] lets tests shrink the grid thumbnail budget.
 */
class LanServer(
    storage: Storage,
    cacheDir: File,
    generator: ThumbnailGenerator,
    port: Int,
    gridCacheBytes: Long = ThumbSize.Grid.cacheBytes,
) {
    private val thumbs = Thumbnails(storage, cacheDir, generator, gridCacheBytes)
    private val warmer = ThumbWarmer(storage, thumbs)
    private val http = HttpServer(port, FileRoutes(storage, thumbs, warmer))

    val isRunning: Boolean get() = http.isRunning
    val localPort: Int get() = http.localPort

    /** Binds and starts serving. Throws [java.net.BindException] if the port is taken. */
    fun start() = http.start()

    /** Closes the port and every open connection immediately, and cancels thumbnail pre-generation. */
    fun stop() {
        http.stop()
        warmer.close()
    }
}
