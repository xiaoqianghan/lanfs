package com.lanfs.server

import com.lanfs.storage.Entry
import com.lanfs.storage.RelPath
import com.lanfs.storage.Storage
import com.lanfs.thumb.ThumbSize
import com.lanfs.thumb.Thumbnails
import java.io.FileInputStream

/**
 * Routes:
 *  - `GET /`                          → redirect to /browse
 *  - `GET /browse?path=&sort=&order=&view=` → HTML directory page
 *  - `GET /raw?path=[&dl=1]`          → file bytes (Range supported); dl=1 forces download
 *  - `GET /thumb?path=[&size=l]`      → JPEG thumbnail (EXIF-rotated, cached); size=l is a large preview
 *  - `GET /api/list`, `/api/search`, `/llms.txt` → JSON API for agents, see [Api]
 *  - `POST /api/thumbs/warm?under=`, `GET /api/thumbs/warm`, `POST /api/thumbs/cancel` → grid thumbnail pre-generation, see [ThumbWarmer]
 */
class FileRoutes(
    private val storage: Storage,
    private val thumbs: Thumbnails,
    private val warmer: ThumbWarmer,
) : Handler {

    override fun handle(request: Request): Response {
        if (request.method == "POST") return when (request.path) {
            "/api/thumbs/warm" -> Api.startWarm(storage, warmer, request.query)
            "/api/thumbs/cancel" -> Api.cancelWarm(warmer)
            else -> methodNotAllowed(request.path, "GET, HEAD")
        }
        return when (request.path) {
            "/" -> Response.redirect("/browse")
            "/browse" -> browse(request)
            "/raw" -> raw(request)
            "/thumb" -> thumb(request)
            "/api/list" -> Api.list(storage, request.query)
            "/api/search" -> Api.search(storage, request.query)
            "/api/thumbs/warm" -> Api.warmState(warmer)
            "/api/thumbs/cancel" -> methodNotAllowed(request.path, "POST")
            "/llms.txt" -> Api.llmsTxt()
            "/favicon.ico" -> Response(204)
            else -> if (request.path.startsWith("/api/")) Api.unknownEndpoint(request.path) else Response.text(404, "not found")
        }
    }

    private fun methodNotAllowed(path: String, allow: String): Response =
        if (path.startsWith("/api/")) Api.methodNotAllowed(path, allow)
        else Response.text(405, "method not allowed").header("Allow", allow)

    private fun parsePath(request: Request): RelPath? = RelPath.parse(request.query["path"])

    private fun browse(request: Request): Response {
        val path = parsePath(request) ?: return Response.text(403, "forbidden path")
        val entry = storage.stat(path) ?: return Response.text(404, "not found: $path")
        if (!entry.isDirectory) return Response.redirect("/raw?path=" + Http.encode(path.toString()))
        val children = storage.list(path) ?: return Response.text(403, "cannot read directory: $path")
        val options = BrowseOptions.from(request.query)
        return Response.html(HtmlPage.render(storage.rootLabel, path, sort(children, options), options))
            .header("Cache-Control", "no-store")
    }

    private fun raw(request: Request): Response {
        val path = parsePath(request) ?: return Response.text(403, "forbidden path")
        val entry = storage.stat(path) ?: return Response.text(404, "not found: $path")
        if (entry.isDirectory) return Response.redirect("/browse?path=" + Http.encode(path.toString()))

        val etag = "\"${entry.size.toString(16)}-${entry.lastModified.toString(16)}\""
        val download = request.query["dl"] == "1"
        val base = Response(200).apply {
            header("Content-Type", Mime.of(entry.name))
            header("Accept-Ranges", "bytes")
            header("ETag", etag)
            header("Cache-Control", "no-cache")
            header("Content-Disposition", Http.contentDisposition(if (download) "attachment" else "inline", entry.name))
            // Files are served from the same origin as the UI; never let one run script.
            header("Content-Security-Policy", "sandbox")
            header("X-Content-Type-Options", "nosniff")
        }
        if (request.header("if-none-match") == etag) return Response(304, headers = base.headers)

        val range = Http.parseRange(request.header("range"), entry.size)
        if (range === Http.UNSATISFIABLE) {
            return Response.text(416, "range not satisfiable").header("Content-Range", "bytes */${entry.size}")
        }
        if (range == null) {
            return Response(200, Body.Stream(entry.size) { storage.open(path) }, base.headers)
        }
        val length = range.last - range.first + 1
        return Response(206, Body.Stream(length) { storage.open(path, range.first) }, base.headers)
            .header("Content-Range", "bytes ${range.first}-${range.last}/${entry.size}")
    }

    private fun thumb(request: Request): Response {
        val path = parsePath(request) ?: return Response.text(403, "forbidden path")
        val size = if (request.query["size"] == "l") ThumbSize.Preview else ThumbSize.Grid
        val entry = storage.stat(path) ?: return Response.text(404, "not found")
        val file = thumbs.get(entry, size) ?: return Response.text(404, "no thumbnail")
        return Response(200, Body.Stream(file.length()) { FileInputStream(file) })
            .header("Content-Type", "image/jpeg")
            // The page adds &v=<mtime> to the URL, so a changed photo gets a new URL.
            .header("Cache-Control", "private, max-age=604800")
    }

    companion object {
        fun sort(entries: List<Entry>, o: BrowseOptions): List<Entry> {
            val byKey: Comparator<Entry> = when (o.sort) {
                "time" -> compareBy<Entry> { it.lastModified }.then(NaturalOrder.by { it.name })
                "size" -> compareBy<Entry> { it.size }.then(NaturalOrder.by { it.name })
                else -> NaturalOrder.by { it.name }
            }
            val ordered = if (o.desc) byKey.reversed() else byKey
            // Folders always first.
            return entries.sortedWith(compareBy<Entry> { !it.isDirectory }.then(ordered))
        }
    }
}

data class BrowseOptions(val sort: String, val desc: Boolean, val view: String) {
    companion object {
        fun from(q: Map<String, String>) = BrowseOptions(
            sort = q["sort"].takeIf { it == "time" || it == "size" } ?: "name",
            desc = q["order"] == "desc",
            view = if (q["view"] == "list") "list" else "grid",
        )
    }
}

/** "IMG_2.jpg" < "IMG_10.jpg", case-insensitive. */
object NaturalOrder : Comparator<String> {
    fun <T> by(key: (T) -> String): Comparator<T> = Comparator { a, b -> compare(key(a), key(b)) }

    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i; while (i < a.length && a[i].isDigit()) i++
                val sj = j; while (j < b.length && b[j].isDigit()) j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
