package com.lanfs.server

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Minimal HTTP/1.1 server: GET, HEAD, and POST without a request body; keep-alive; fixed-length responses.
 * Each connection is handled on a worker thread; [stop] closes the listening
 * socket and every open connection so the port is released immediately.
 */
class HttpServer(
    private val port: Int,
    private val handler: Handler,
    private val maxConnections: Int = 32,
    private val idleTimeoutMs: Int = 15_000,
) {
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    private val clients: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    /** Port actually bound (useful when constructed with port 0 in tests). */
    val localPort: Int get() = serverSocket?.localPort ?: -1

    /** Binds and starts accepting. Throws [java.net.BindException] if the port is taken. */
    @Synchronized
    fun start() {
        check(serverSocket == null) { "already started" }
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            ss.close()
            throw e
        }
        serverSocket = ss
        val pool = ThreadPoolExecutor(
            0, maxConnections, 30, TimeUnit.SECONDS, SynchronousQueue(),
        ) { r -> Thread(r, "http-worker").apply { isDaemon = true } }
        workers = pool
        acceptThread = Thread({ acceptLoop(ss, pool) }, "http-accept").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        val ss = serverSocket ?: return
        serverSocket = null
        try { ss.close() } catch (_: IOException) {}
        synchronized(clients) {
            clients.forEach { try { it.close() } catch (_: IOException) {} }
            clients.clear()
        }
        workers?.shutdownNow()
        workers = null
        acceptThread?.join(2000)
        acceptThread = null
    }

    private fun acceptLoop(ss: ServerSocket, pool: ThreadPoolExecutor) {
        while (!ss.isClosed) {
            val socket = try { ss.accept() } catch (e: IOException) { break }
            try {
                clients.add(socket)
                pool.execute { serve(socket) }
            } catch (e: Exception) {
                // Too many connections (or shutting down): refuse this one.
                clients.remove(socket)
                try { socket.close() } catch (_: IOException) {}
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = idleTimeoutMs
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
            while (!socket.isClosed) {
                val request = try {
                    readRequest(input) ?: break
                } catch (e: BadRequest) {
                    write(output, Response.text(e.status, e.message ?: "bad request"), head = false, keepAlive = false)
                    break
                }
                val keepAlive = !"close".equals(request.header("connection"), ignoreCase = true)
                val response = try {
                    if (request.method != "GET" && request.method != "HEAD" && request.method != "POST") {
                        Response.text(405, "method not allowed").header("Allow", "GET, HEAD, POST")
                    } else {
                        handler.handle(request)
                    }
                } catch (e: Exception) {
                    Response.text(500, "internal error: ${e.javaClass.simpleName}")
                }
                write(output, response, head = request.method == "HEAD", keepAlive = keepAlive)
                if (!keepAlive) break
            }
        } catch (_: SocketTimeoutException) {
        } catch (_: SocketException) {
        } catch (_: IOException) {
        } finally {
            clients.remove(socket)
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private class BadRequest(val status: Int, msg: String) : Exception(msg)

    /** Returns null on clean EOF before a new request starts. */
    private fun readRequest(input: InputStream): Request? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isEmpty()) return readRequest(input) // tolerate stray CRLF between requests
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/")) throw BadRequest(400, "malformed request line")
        val headers = HashMap<String, String>()
        var total = requestLine.length
        while (true) {
            val line = readLine(input) ?: throw BadRequest(400, "unexpected end of headers")
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEADER_BYTES || headers.size > 100) throw BadRequest(431, "headers too large")
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        if ("transfer-encoding" in headers) throw BadRequest(411, "request bodies are not supported")
        val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw BadRequest(400, "bad content-length") }
        if (length != null && length > 0) throw BadRequest(413, "request bodies are not supported")
        val target = parts[1]
        val q = target.indexOf('?')
        val rawPath = if (q < 0) target else target.substring(0, q)
        val path = try {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        } catch (e: IllegalArgumentException) {
            throw BadRequest(400, "bad path encoding")
        }
        return Request(parts[0], path, Http.parseQuery(if (q < 0) null else target.substring(q + 1)), headers)
    }

    /** Reads a CRLF (or LF) terminated ISO-8859-1 line; null on EOF before any byte. */
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else throw BadRequest(400, "truncated line")
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > MAX_HEADER_BYTES) throw BadRequest(431, "line too long")
        }
        return sb.toString()
    }

    private fun write(out: OutputStream, r: Response, head: Boolean, keepAlive: Boolean) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(Http.reason(r.status)).append("\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Content-Length: ").append(r.body.length).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (!head) {
            when (val body = r.body) {
                is Body.Bytes -> out.write(body.bytes)
                is Body.Stream -> body.open().use { copyExactly(it, out, body.length) }
                Body.Empty -> {}
            }
        }
        out.flush()
    }

    private fun copyExactly(input: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw IOException("file shorter than expected")
            out.write(buf, 0, n)
            left -= n
        }
    }

    companion object {
        private const val MAX_HEADER_BYTES = 16 * 1024
    }
}
