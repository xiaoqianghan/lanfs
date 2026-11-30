package com.lanfs.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.LinkedHashMap

/**
 * [Storage] over a Storage Access Framework tree the user picked
 * (ACTION_OPEN_DOCUMENT_TREE). Paths are resolved segment by segment from the
 * tree root, so nothing outside the granted tree is reachable.
 */
class SafStorage(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
    override val rootLabel: String,
) : Storage {

    private class Doc(val id: String, val name: String, val mime: String, val size: Long, val modified: Long) {
        val isDir get() = mime == Document.MIME_TYPE_DIR
    }

    private val rootId: String = DocumentsContract.getTreeDocumentId(treeUri)

    /** path -> document id. Directory walks over SAF are slow, so remember them. */
    private val idCache = object : LinkedHashMap<RelPath, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RelPath, String>?) = size > 4096
    }

    override fun stat(path: RelPath): Entry? = resolve(path)?.let { toEntry(path, it) }

    override fun list(path: RelPath): List<Entry>? {
        val doc = resolve(path) ?: return null
        if (!doc.isDir) return null
        return children(doc.id).mapNotNull { child ->
            val childPath = try { path.child(child.name) } catch (e: IllegalArgumentException) { return@mapNotNull null }
            synchronized(idCache) { idCache[childPath] = child.id }
            toEntry(childPath, child)
        }
    }

    override fun open(path: RelPath, offset: Long): InputStream {
        val doc = resolve(path) ?: throw FileNotFoundException(path.toString())
        if (doc.isDir) throw FileNotFoundException(path.toString())
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, doc.id)
        val pfd = resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(path.toString())
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        if (offset > 0) {
            try {
                input.channel.position(offset)
            } catch (e: IOException) {
                // Non-seekable descriptor (e.g. a pipe): fall back to skipping.
                var left = offset
                while (left > 0) {
                    val n = input.skip(left)
                    if (n <= 0) { input.close(); throw IOException("cannot seek to $offset") }
                    left -= n
                }
            }
        }
        return input
    }

    private fun resolve(path: RelPath): Doc? {
        if (path.isRoot) return query(rootId)
        synchronized(idCache) { idCache[path] }?.let { id ->
            val doc = query(id)
            if (doc != null && doc.name == path.name) return doc
            synchronized(idCache) { idCache.remove(path) }
        }
        // Walk from the deepest cached ancestor (or the root).
        var current = path.parent?.let { resolve(it) } ?: return null
        if (!current.isDir) return null
        current = children(current.id).firstOrNull { it.name == path.name } ?: return null
        synchronized(idCache) { idCache[path] = current.id }
        return current
    }

    private fun query(id: String): Doc? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
        return try {
            resolver.query(uri, COLUMNS, null, null, null)?.use { c ->
                if (c.moveToFirst()) readDoc(c) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun children(parentId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        return try {
            resolver.query(uri, COLUMNS, null, null, null)?.use { c ->
                val out = ArrayList<Doc>(c.count)
                while (c.moveToNext()) out.add(readDoc(c))
                out
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun readDoc(c: android.database.Cursor) = Doc(
        id = c.getString(0),
        name = c.getString(1) ?: "",
        mime = c.getString(2) ?: "application/octet-stream",
        size = if (c.isNull(3)) 0 else c.getLong(3),
        modified = if (c.isNull(4)) 0 else c.getLong(4),
    )

    private fun toEntry(path: RelPath, d: Doc) = Entry(
        path = path,
        name = if (path.isRoot) rootLabel else d.name,
        isDirectory = d.isDir,
        size = if (d.isDir) 0 else d.size,
        lastModified = d.modified,
    )

    companion object {
        private val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
    }
}
