package com.lanfs.storage

import java.io.IOException
import java.io.InputStream

/** One entry in a directory listing. [path] is relative to the storage root. */
data class Entry(
    val path: RelPath,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
)

/**
 * Read-only view of a directory tree. Every path passed in has already been
 * validated by [RelPath.parse], so implementations never see `..` segments.
 */
interface Storage {
    /** Display name of the root, shown in the web UI. */
    val rootLabel: String

    /** Metadata for [path], or null if it does not exist. */
    fun stat(path: RelPath): Entry?

    /** Children of the directory at [path], or null if it is not a readable directory. */
    fun list(path: RelPath): List<Entry>?

    /** Opens the file at [path] positioned at byte [offset]. */
    @Throws(IOException::class)
    fun open(path: RelPath, offset: Long = 0): InputStream
}
