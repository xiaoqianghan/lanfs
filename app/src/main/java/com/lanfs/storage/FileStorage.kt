package com.lanfs.storage

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream

/** [Storage] over a plain directory (used with "all files access"). */
class FileStorage(root: File, override val rootLabel: String = root.name.ifEmpty { "/" }) : Storage {

    private val root: File = root.canonicalFile

    /**
     * Resolves [path] under the root. The canonical-path check is a second line of
     * defence after [RelPath.parse]: it also blocks symlinks pointing outside the root.
     */
    internal fun resolve(path: RelPath): File? {
        val f = if (path.isRoot) root else File(root, path.toString())
        val canonical = try { f.canonicalFile } catch (e: Exception) { return null }
        val inside = canonical == root || canonical.path.startsWith(root.path.trimEnd('/') + "/")
        return if (inside) f else null
    }

    override fun stat(path: RelPath): Entry? {
        val f = resolve(path) ?: return null
        if (!f.exists()) return null
        return entry(path, f)
    }

    override fun list(path: RelPath): List<Entry>? {
        val dir = resolve(path) ?: return null
        if (!dir.isDirectory) return null
        val children = dir.listFiles() ?: return null
        return children.mapNotNull { f ->
            val childPath = try { path.child(f.name) } catch (e: IllegalArgumentException) { return@mapNotNull null }
            entry(childPath, f)
        }
    }

    override fun open(path: RelPath, offset: Long): InputStream {
        val f = resolve(path) ?: throw FileNotFoundException(path.toString())
        if (!f.isFile) throw FileNotFoundException(path.toString())
        val input = FileInputStream(f)
        if (offset > 0) input.channel.position(offset)
        return input
    }

    private fun entry(path: RelPath, f: File) = Entry(
        path = path,
        name = if (path.isRoot) rootLabel else f.name,
        isDirectory = f.isDirectory,
        size = if (f.isDirectory) 0 else f.length(),
        lastModified = f.lastModified(),
    )
}
