package com.lanfs.server

import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder

class Request(
    val method: String,
    /** Decoded URL path, e.g. `/browse`. */
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower-cased. */
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

sealed class Body {
    abstract val length: Long

    class Bytes(val bytes: ByteArray) : Body() {
        override val length: Long get() = bytes.size.toLong()
    }

    /** Streamed from [open]; exactly [length] bytes are written. */
    class Stream(override val length: Long, val open: () -> InputStream) : Body()

    object Empty : Body() {
        override val length: Long get() = 0
    }
}

class Response(
    val status: Int,
    val body: Body = Body.Empty,
    val headers: MutableMap<String, String> = LinkedHashMap(),
) {
    fun header(name: String, value: String) = apply { headers[name] = value }

    companion object {
        fun text(status: Int, text: String) =
            Response(status, Body.Bytes(text.toByteArray())).header("Content-Type", "text/plain; charset=utf-8")

        fun html(html: String) =
            Response(200, Body.Bytes(html.toByteArray())).header("Content-Type", "text/html; charset=utf-8")

        fun json(status: Int, body: String) =
            Response(status, Body.Bytes(body.toByteArray()))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Cache-Control", "no-store")

        fun redirect(location: String) = Response(302).header("Location", location)
    }
}

fun interface Handler {
    fun handle(request: Request): Response
}

object Http {
    fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        206 -> "Partial Content"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        411 -> "Length Required"
        413 -> "Content Too Large"
        416 -> "Range Not Satisfiable"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val i = pair.indexOf('=')
            val k = if (i < 0) pair else pair.substring(0, i)
            val v = if (i < 0) "" else pair.substring(i + 1)
            try {
                out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (e: IllegalArgumentException) {
                // malformed %-escape: ignore this pair
            }
        }
        return out
    }

    /** Percent-encodes a query value (spaces as %20, not +). */
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** `Content-Disposition` value that survives non-ASCII file names. */
    fun contentDisposition(type: String, fileName: String): String {
        val ascii = fileName.map { if (it.code in 0x20..0x7e && it != '"' && it != '\\') it else '_' }.joinToString("")
        return "$type; filename=\"$ascii\"; filename*=UTF-8''${encode(fileName)}"
    }

    /**
     * Parses a single `bytes=` range against a resource of [size] bytes.
     * Returns the inclusive [start, end] range, null when the header is absent
     * or unsupported (serve the whole file), or [UNSATISFIABLE].
     */
    fun parseRange(header: String?, size: Long): LongRange? {
        if (header == null) return null
        val h = header.trim()
        if (!h.startsWith("bytes=")) return null
        val spec = h.substring(6).trim()
        if (spec.contains(',')) return null // multi-range: just send everything
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return try {
            when {
                a.isEmpty() && b.isEmpty() -> null
                a.isEmpty() -> { // suffix: last N bytes
                    val n = b.toLong()
                    if (n <= 0 || size == 0L) UNSATISFIABLE else maxOf(0, size - n)..(size - 1)
                }
                else -> {
                    val start = a.toLong()
                    val end = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1)
                    if (start >= size || start > end) UNSATISFIABLE else start..end
                }
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    val UNSATISFIABLE = LongRange(-1, -2)
}
