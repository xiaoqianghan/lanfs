package com.lanfs.server

import com.lanfs.storage.FileStorage
import com.lanfs.thumb.ThumbnailGenerator
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Runs the real server on localhost against a temp directory. */
class ServerIntegrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var server: LanServer
    private val generated = AtomicInteger()
    private val flakyCalls = AtomicInteger()
    private val bigBytes = Random(42).nextBytes(5 * 1024 * 1024 + 123)

    private val base get() = "http://127.0.0.1:${server.localPort}"

    @Before fun setUp() {
        root = tmp.newFolder("root")
        File(root, "DCIM/Camera").mkdirs()
        File(root, "DCIM/Camera/IMG_1.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "DCIM/Camera/broken.png").writeBytes(byteArrayOf(9))
        File(root, "DCIM/Camera/RAW_1.dng").writeBytes(byteArrayOf(4, 5, 6))
        File(root, "DCIM/Camera/flaky.jpg").writeBytes(byteArrayOf(7, 7))
        File(root, "文档").mkdirs()
        File(root, "文档/说明 1.txt").writeText("你好，LanFS")
        File(root, "big.bin").writeBytes(bigBytes)
        File(root, "<script>.txt").writeText("x")
        tmp.newFile("outside.txt").writeText("secret")

        val storage = FileStorage(root, "内部存储")
        val generator = ThumbnailGenerator { open, maxEdge, _ ->
            generated.incrementAndGet()
            val bytes = open().use { it.readBytes() }
            // flaky.jpg throws once, like a SAF provider hiccup.
            if (bytes.firstOrNull() == 7.toByte() && flakyCalls.getAndIncrement() == 0) throw IOException("provider died")
            if (bytes.size < 2) null else "thumb:$maxEdge:${bytes.size}".toByteArray()
        }
        server = LanServer(storage, tmp.newFolder("cache"), generator, port = 0)
        server.start()
    }

    @After fun tearDown() = server.stop()

    private class Resp(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text get() = String(body)
    }

    private fun get(path: String, headers: Map<String, String> = emptyMap(), method: String = "GET"): Resp {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.requestMethod = method
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val code = c.responseCode
        val stream = if (code >= 400) c.errorStream else c.inputStream
        val body = stream?.use { it.readBytes() } ?: ByteArray(0)
        val h = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        return Resp(code, h, body)
    }

    // ---- lifecycle ----

    @Test fun stopReleasesPort() {
        val port = ServerSocket(0).use { it.localPort }
        val s = HttpServer(port, Handler { Response.text(200, "ok") })
        s.start()
        assertTrue(s.isRunning)
        Socket("127.0.0.1", port).close() // connectable
        // An idle keep-alive connection must not keep the port busy after stop().
        val idle = Socket("127.0.0.1", port)
        s.stop()
        assertFalse(s.isRunning)
        try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            fail("port still accepting after stop")
        } catch (expected: ConnectException) {
        }
        ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(port)) } // rebindable
        assertEquals(-1, idle.getInputStream().read()) // server side closed it
        idle.close()
        // And it can be started again.
        val again = HttpServer(port, Handler { Response.text(200, "ok") })
        again.start(); again.stop()
    }

    @Test fun portInUseByOtherServerThrowsBindException() {
        val other = HttpServer(server.localPort, Handler { Response.text(200, "x") })
        try {
            other.start()
            fail("expected BindException")
        } catch (expected: BindException) {
        }
        assertFalse(other.isRunning)
    }

    // ---- browsing ----

    @Test fun rootRedirectsToBrowse() {
        val r = get("/")
        assertEquals(302, r.code)
        assertEquals("/browse", r.headers["location"])
    }

    @Test fun browseRootListsEntries() {
        val r = get("/browse")
        assertEquals(200, r.code)
        assertTrue(r.headers["content-type"]!!.startsWith("text/html"))
        val html = r.text
        assertTrue(html.contains("DCIM"))
        assertTrue(html.contains("文档"))
        assertTrue(html.contains("big.bin"))
        assertTrue("names must be escaped", html.contains("&lt;script&gt;.txt"))
        assertFalse(html.contains("<script>.txt"))
        // Folders are listed before files.
        assertTrue(html.indexOf("DCIM") < html.indexOf("big.bin"))
    }

    @Test fun browseSubdirectoryShowsThumbnailsAndParent() {
        val html = get("/browse?path=DCIM%2FCamera").text
        assertTrue(html.contains("/thumb?path=DCIM%2FCamera%2FIMG_1.jpg"))
        assertTrue(html.contains("/raw?path=DCIM%2FCamera%2FIMG_1.jpg"))
        assertTrue(html.contains("上级目录"))
        assertTrue(html.contains("/browse?path=DCIM\""))
    }

    @Test fun browseUnicodePathAndListView() {
        val r = get("/browse?path=" + Http.encode("文档") + "&view=list&sort=size&order=desc")
        assertEquals(200, r.code)
        assertTrue(r.text.contains("说明 1.txt"))
        assertTrue(r.text.contains("<table"))
    }

    @Test fun browseMissingIs404AndFileRedirectsToRaw() {
        assertEquals(404, get("/browse?path=nope").code)
        val r = get("/browse?path=big.bin")
        assertEquals(302, r.code)
        assertEquals("/raw?path=big.bin", r.headers["location"])
    }

    // ---- path traversal ----

    @Test fun traversalIsBlocked() {
        for (p in listOf("..", "../outside.txt", "DCIM/../../outside.txt", "%2E%2E/outside.txt", "..%5Coutside.txt", "DCIM%2F..%2F..")) {
            for (route in listOf("/browse", "/raw", "/thumb")) {
                val r = get("$route?path=$p")
                assertEquals("$route?path=$p", 403, r.code)
                assertFalse(r.text.contains("secret"))
            }
        }
    }

    @Test fun absolutePathIsTreatedAsRelative() {
        // "/etc/passwd" must resolve under the root, not the filesystem root.
        assertEquals(404, get("/raw?path=%2Fetc%2Fpasswd").code)
    }

    // ---- raw / download ----

    @Test fun rawStreamsWholeFile() {
        val r = get("/raw?path=big.bin")
        assertEquals(200, r.code)
        assertEquals(bigBytes.size.toString(), r.headers["content-length"])
        assertEquals("bytes", r.headers["accept-ranges"])
        assertTrue(r.headers["content-disposition"]!!.startsWith("inline"))
        assertArrayEquals(bigBytes, r.body)
    }

    @Test fun rawContentTypeAndDownloadHeader() {
        val r = get("/raw?path=" + Http.encode("文档/说明 1.txt") + "&dl=1")
        assertEquals("text/plain; charset=utf-8", r.headers["content-type"])
        assertTrue(r.headers["content-disposition"]!!.startsWith("attachment"))
        assertTrue(r.headers["content-disposition"]!!.contains("filename*=UTF-8''%E8%AF%B4%E6%98%8E%201.txt"))
        assertEquals("你好，LanFS", r.text)
        assertEquals("image/jpeg", get("/raw?path=DCIM/Camera/IMG_1.jpg").headers["content-type"])
    }

    @Test fun rawRangeRequests() {
        val r = get("/raw?path=big.bin", mapOf("Range" to "bytes=100-199"))
        assertEquals(206, r.code)
        assertEquals("bytes 100-199/${bigBytes.size}", r.headers["content-range"])
        assertArrayEquals(bigBytes.copyOfRange(100, 200), r.body)

        val tail = get("/raw?path=big.bin", mapOf("Range" to "bytes=-10"))
        assertArrayEquals(bigBytes.copyOfRange(bigBytes.size - 10, bigBytes.size), tail.body)

        val bad = get("/raw?path=big.bin", mapOf("Range" to "bytes=${bigBytes.size}-"))
        assertEquals(416, bad.code)
        assertEquals("bytes */${bigBytes.size}", bad.headers["content-range"])
    }

    @Test fun rawEtagGives304() {
        val etag = get("/raw?path=big.bin", method = "HEAD").headers["etag"]!!
        assertEquals(304, get("/raw?path=big.bin", mapOf("If-None-Match" to etag)).code)
    }

    @Test fun headHasLengthButNoBody() {
        val r = get("/raw?path=big.bin", method = "HEAD")
        assertEquals(200, r.code)
        assertEquals(bigBytes.size.toString(), r.headers["content-length"])
        assertEquals(0, r.body.size)
    }

    @Test fun rawDirectoryRedirectsToBrowse() {
        assertEquals(302, get("/raw?path=DCIM").code)
    }

    // ---- thumbnails ----

    @Test fun thumbnailGeneratedOnceThenCached() {
        val first = get("/thumb?path=DCIM/Camera/IMG_1.jpg&v=1")
        assertEquals(200, first.code)
        assertEquals("image/jpeg", first.headers["content-type"])
        assertTrue(first.headers["cache-control"]!!.contains("max-age"))
        assertEquals("thumb:320:3", first.text)
        val second = get("/thumb?path=DCIM/Camera/IMG_1.jpg&v=1")
        assertEquals("thumb:320:3", second.text)
        assertEquals(1, generated.get())
    }

    @Test fun thumbnailCacheInvalidatedWhenFileChanges() {
        get("/thumb?path=DCIM/Camera/IMG_1.jpg")
        val f = File(root, "DCIM/Camera/IMG_1.jpg")
        f.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        f.setLastModified(f.lastModified() + 10_000)
        assertEquals("thumb:320:5", get("/thumb?path=DCIM/Camera/IMG_1.jpg").text)
        assertEquals(2, generated.get())
    }

    @Test fun thumbnailErrors() {
        assertEquals(404, get("/thumb?path=big.bin").code)          // not an image
        assertEquals(404, get("/thumb?path=DCIM").code)             // directory
        assertEquals(404, get("/thumb?path=DCIM/Camera/broken.png").code) // undecodable
        assertEquals(404, get("/thumb?path=DCIM/Camera/broken.png").code)
        assertEquals("failed decodes are remembered", 1, generated.get())
    }

    @Test fun previewIsLargeAndCachedSeparately() {
        assertEquals("thumb:320:3", get("/thumb?path=DCIM/Camera/IMG_1.jpg").text)
        assertEquals("thumb:2048:3", get("/thumb?path=DCIM/Camera/IMG_1.jpg&size=l").text)
        assertEquals("thumb:2048:3", get("/thumb?path=DCIM/Camera/IMG_1.jpg&size=l").text)
        assertEquals(2, generated.get())
    }

    @Test fun viewerUsesPreviewForFormatsBrowsersCannotShow() {
        val html = get("/browse?path=DCIM%2FCamera").text
        assertTrue(Regex("data-view=\"/thumb\\?path=DCIM%2FCamera%2FRAW_1\\.dng[^\"]*size=l\"").containsMatchIn(html))
        assertTrue(html.contains("data-view=\"/raw?path=DCIM%2FCamera%2FIMG_1.jpg\""))
        assertEquals("thumb:2048:3", get("/thumb?path=DCIM/Camera/RAW_1.dng&size=l").text)
    }

    @Test fun generatorExceptionsAreNotRemembered() {
        assertEquals(404, get("/thumb?path=DCIM/Camera/flaky.jpg").code)
        assertEquals(200, get("/thumb?path=DCIM/Camera/flaky.jpg").code)
    }

    // ---- protocol ----

    @Test fun keepAliveServesSequentialRequestsOnOneSocket() {
        Socket("127.0.0.1", server.localPort).use { s ->
            val out = s.getOutputStream()
            out.write("GET /raw?path=DCIM/Camera/IMG_1.jpg HTTP/1.1\r\nHost: x\r\n\r\nGET /missing HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val all = String(s.getInputStream().readBytes(), Charsets.ISO_8859_1)
            assertTrue(all, all.startsWith("HTTP/1.1 200 OK"))
            assertTrue(all, all.contains("HTTP/1.1 404 Not Found"))
        }
    }

    @Test fun rejectsOtherMethodsAndGarbage() {
        assertEquals(405, get("/browse", method = "POST").code)
        Socket("127.0.0.1", server.localPort).use { s ->
            s.getOutputStream().write("NONSENSE\r\n\r\n".toByteArray())
            val resp = String(s.getInputStream().readBytes())
            assertTrue(resp, resp.startsWith("HTTP/1.1 400"))
        }
    }

    @Test fun parallelDownloads() {
        val ok = AtomicInteger()
        val threads = (1..8).map {
            Thread { if (get("/raw?path=big.bin").body.contentEquals(bigBytes)) ok.incrementAndGet() }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }
        assertEquals(8, ok.get())
    }
}
