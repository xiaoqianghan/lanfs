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
import java.time.Instant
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
    private val generator = ThumbnailGenerator { open, maxEdge, _ ->
        generated.incrementAndGet()
        val bytes = open().use { it.readBytes() }
        // flaky.jpg throws once, like a SAF provider hiccup.
        if (bytes.firstOrNull() == 7.toByte() && flakyCalls.getAndIncrement() == 0) throw IOException("provider died")
        if (bytes.size < 2) null else "thumb:$maxEdge:${bytes.size}".toByteArray()
    }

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

        server = LanServer(FileStorage(root, "内部存储"), tmp.newFolder("cache"), generator, port = 0)
        server.start()
    }

    @After fun tearDown() = server.stop()

    /** Replaces [server] with one whose grid thumbnails get [gridCacheBytes]; returns its cache folder. */
    private fun restartWithGridBudget(gridCacheBytes: Long): File {
        server.stop()
        val cache = tmp.newFolder()
        server = LanServer(FileStorage(root, "内部存储"), cache, generator, port = 0, gridCacheBytes)
        server.start()
        return cache
    }

    /** Adds Photos/p0.jpg … p{count-1}.jpg, each a minute newer than the last. Each fake thumbnail is 12 bytes. */
    private fun addPhotos(count: Int): List<String> = (0 until count).map { i ->
        val path = "Photos/p$i.jpg"
        val f = File(root, path)
        f.parentFile!!.mkdirs()
        f.writeBytes(ByteArray(10) { 1 })
        assertTrue(f.setLastModified(1_600_000_000_000 + i * 60_000L))
        path
    }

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
        // Serve one request on it first, so the server has surely accepted it.
        val idle = Socket("127.0.0.1", port)
        idle.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
        val reply = StringBuilder()
        while (!reply.endsWith("\r\n\r\nok")) reply.append(idle.getInputStream().read().also { check(it >= 0) }.toChar())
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

    @Test fun thumbnailCacheStaysWithinItsBudget() {
        val cache = restartWithGridBudget(50)
        for (p in addPhotos(10)) assertEquals(200, get("/thumb?path=$p").code)
        val bytes = cache.walk().filter { it.isFile }.sumOf { it.length() }
        assertTrue("$bytes bytes cached", bytes in 1..50)
    }

    // ---- JSON API ----

    /** Every file and folder in the fixture, in search order. */
    private val allPaths = listOf(
        "DCIM", "DCIM/Camera", "DCIM/Camera/broken.png", "DCIM/Camera/flaky.jpg", "DCIM/Camera/IMG_1.jpg",
        "DCIM/Camera/RAW_1.dng", "文档", "文档/说明 1.txt", "<script>.txt", "big.bin",
    )

    private fun json(path: String, method: String = "GET"): Pair<Int, Map<*, *>> {
        val r = get(path, method = method)
        assertEquals(path, "application/json; charset=utf-8", r.headers["content-type"])
        assertEquals(path, "no-store", r.headers["cache-control"])
        return r.code to (JsonReader(r.text).read() as Map<*, *>)
    }

    private fun objects(body: Map<*, *>, key: String) = (body[key] as List<*>).map { it as Map<*, *> }

    private fun search(query: String): List<String> {
        val (code, body) = json("/api/search?$query")
        assertEquals(query, 200, code)
        return objects(body, "results").map { it["path"] as String }
    }

    /** Asserts the JSON error shape and returns its message. */
    private fun apiError(path: String, status: Int, error: String, method: String = "GET"): String {
        val (code, body) = json(path, method)
        assertEquals(path, status, code)
        assertEquals(path, error, body["error"])
        return body["message"] as String
    }

    private fun touch(path: String, instant: String) =
        assertTrue(File(root, path).setLastModified(Instant.parse(instant).toEpochMilli()))

    @Test fun apiListsFoldersAsJson() {
        File(root, "say \"hi\".txt").writeText("q")
        val (code, top) = json("/api/list")
        assertEquals(200, code)
        assertEquals("", top["path"])
        val entries = objects(top, "entries")
        assertEquals(listOf("DCIM", "文档", "<script>.txt", "big.bin", "say \"hi\".txt"), entries.map { it["name"] })

        val dcim = entries[0]
        assertEquals("dir", dcim["type"])
        assertFalse(dcim.containsKey("size") || dcim.containsKey("mime") || dcim.containsKey("raw"))
        assertEquals("/raw?path=%3Cscript%3E.txt", entries[2]["raw"])
        assertEquals(bigBytes.size.toLong(), entries[3]["size"])
        assertEquals("application/octet-stream", entries[3]["mime"])
        assertEquals("q", get(entries[4]["raw"] as String).text)

        touch("文档/说明 1.txt", "2020-01-01T08:30:00.789Z")
        val (_, doc) = json("/api/list?path=" + Http.encode("文档"))
        assertEquals("文档", doc["path"])
        val note = objects(doc, "entries").single()
        assertEquals("文档/说明 1.txt", note["path"])
        assertEquals("file", note["type"])
        assertEquals("你好，LanFS".toByteArray().size.toLong(), note["size"])
        assertEquals("2020-01-01T08:30:00Z", note["modified"])
        assertEquals("text/plain; charset=utf-8", note["mime"])
        assertEquals("你好，LanFS", get(note["raw"] as String).text)
    }

    @Test fun apiListErrorsAreJson() {
        for (p in listOf("..", "../outside.txt", "DCIM/../../outside.txt", "%2E%2E/outside.txt", "..%5Coutside.txt")) {
            apiError("/api/list?path=$p", 403, "forbidden_path")
        }
        apiError("/api/list?path=nope", 404, "not_found")
        apiError("/api/list?path=big.bin", 400, "not_a_directory")
        assertTrue(apiError("/api/list?dir=DCIM", 400, "bad_request").contains("dir"))
        assertTrue(apiError("/api/lsit", 404, "not_found").contains("/llms.txt"))
    }

    @Test fun searchMatchesEveryWordOfTheName() {
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("q=img"))
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("q=JPG%20%201"))
        assertEquals(listOf("文档/说明 1.txt"), search("q=" + Http.encode("说明")))
        assertEquals(allPaths, search("q=%20"))
    }

    @Test fun searchFiltersByExtensionAndType() {
        assertEquals(listOf("DCIM/Camera/flaky.jpg", "DCIM/Camera/IMG_1.jpg", "DCIM/Camera/RAW_1.dng"), search("ext=jpg,DNG"))
        assertEquals(listOf("文档/说明 1.txt", "<script>.txt"), search("ext=.txt"))
        assertEquals(listOf("DCIM", "DCIM/Camera", "文档"), search("type=dir"))
        assertEquals(allPaths - listOf("DCIM", "DCIM/Camera", "文档"), search("type=file"))
    }

    @Test fun searchUnderAFolder() {
        assertEquals(listOf("DCIM/Camera"), search("under=DCIM&type=dir"))
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("under=DCIM%2FCamera&q=img"))
        apiError("/api/search?under=..%2Foutside.txt", 403, "forbidden_path")
        apiError("/api/search?under=nope", 404, "not_found")
        apiError("/api/search?under=big.bin", 400, "not_a_directory")
    }

    @Test fun searchFiltersByModifiedTime() {
        touch("DCIM/Camera/IMG_1.jpg", "2020-01-01T08:30:00Z")
        touch("DCIM/Camera/RAW_1.dng", "2019-06-15T12:00:00Z")
        // Every other entry was written during setUp.
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("after=2020-01-01&before=2020-01-02"))
        assertEquals(listOf("DCIM/Camera/RAW_1.dng"), search("before=2020-01-01"))
        // after is inclusive, before is exclusive.
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("after=2020-01-01T08:30:00Z&before=2020-01-01T08:30:01Z"))
        assertEquals(listOf("DCIM/Camera/RAW_1.dng"), search("before=2020-01-01T08:30:00Z"))
        assertEquals(listOf("DCIM/Camera/IMG_1.jpg"), search("after=2020-01-01T16:30:00%2B08:00&before=2020-01-02"))
    }

    @Test fun searchFiltersBySizeAndNeverReturnsFolders() {
        assertEquals(listOf("big.bin"), search("min_size=1000"))
        assertEquals(listOf("DCIM/Camera/broken.png", "DCIM/Camera/flaky.jpg", "<script>.txt"), search("max_size=2"))
        assertEquals(listOf("DCIM/Camera/flaky.jpg", "DCIM/Camera/IMG_1.jpg", "DCIM/Camera/RAW_1.dng"), search("min_size=2&max_size=3"))
    }

    @Test fun searchPagesThroughEveryResultOnce() {
        val (_, everything) = json("/api/search")
        assertEquals(allPaths, objects(everything, "results").map { it["path"] })
        assertEquals(null, everything["next_cursor"])
        assertEquals(allPaths.size.toLong(), everything["scanned"])
        assertEquals(false, everything["truncated"])

        val seen = ArrayList<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val (code, page) = json("/api/search?limit=3" + (cursor?.let { "&cursor=$it" } ?: ""))
            assertEquals(200, code)
            seen += objects(page, "results").map { it["path"] as String }
            cursor = page["next_cursor"] as String?
            pages++
        } while (cursor != null)
        assertEquals(allPaths, seen)
        assertEquals(4, pages)

        // A last page that is exactly full has no cursor to an empty page.
        val (_, last) = json("/api/search?limit=5&cursor=5")
        assertEquals(allPaths.drop(5), objects(last, "results").map { it["path"] })
        assertEquals(null, last["next_cursor"])
    }

    @Test fun searchStopsAtTheScanBudget() {
        val storage = FileStorage(root)
        val stopped = Api.walk(storage, SearchQuery(), budget = 4)
        assertEquals(allPaths.take(4), stopped.results.map { it.path.toString() })
        assertTrue(stopped.truncated)
        assertEquals(null, stopped.nextCursor)

        val exact = Api.walk(storage, SearchQuery(), budget = allPaths.size)
        assertFalse(exact.truncated)
        assertEquals(allPaths, exact.results.map { it.path.toString() })
    }

    @Test fun searchRejectsBadParameters() {
        val cases = listOf(
            "limit=0" to "limit", "limit=1001" to "limit", "limit=ten" to "limit",
            "cursor=-1" to "cursor", "cursor=abc" to "cursor", "type=folder" to "type",
            "after=yesterday" to "after", "before=2026-13-01" to "before",
            "after=2020-01-01T16:30:00+08:00" to "after", // unencoded + decodes to a space
            "min_size=-1" to "min_size", "max_size=1k" to "max_size",
            "name=IMG" to "name", "%01=x" to "\u0001",
        )
        for ((query, param) in cases) {
            val message = apiError("/api/search?$query", 400, "bad_request")
            assertTrue("$query: $message", message.contains(param))
        }
    }

    @Test fun llmsTxtDocumentsTheApi() {
        val r = get("/llms.txt")
        assertEquals(200, r.code)
        assertEquals("text/plain; charset=utf-8", r.headers["content-type"])
        val doc = r.text
        val expected = listOf("/api/list", "/api/search", "/raw", "/thumb", "next_cursor", "truncated") + SearchQuery.PARAMS.map { "`$it`" }
        for (word in expected) assertTrue("llms.txt should mention $word", doc.contains(word))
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
        val post = get("/browse", method = "POST")
        assertEquals(405, post.code)
        assertEquals("GET, HEAD", post.headers["allow"])
        assertTrue(apiError("/api/list", 405, "method_not_allowed", method = "POST").contains("GET"))
        assertEquals(405, get("/raw?path=big.bin", method = "PUT").code)
        Socket("127.0.0.1", server.localPort).use { s ->
            s.getOutputStream().write("NONSENSE\r\n\r\n".toByteArray())
            val resp = String(s.getInputStream().readBytes())
            assertTrue(resp, resp.startsWith("HTTP/1.1 400"))
        }
    }

    @Test fun rejectsRequestBodies() {
        fun statusLine(headers: String) = Socket("127.0.0.1", server.localPort).use { s ->
            s.getOutputStream().write("POST /browse HTTP/1.1\r\nHost: x\r\n${headers}Connection: close\r\n\r\n".toByteArray())
            String(s.getInputStream().readBytes()).substringBefore("\r\n")
        }
        assertEquals("HTTP/1.1 413 Content Too Large", statusLine("Content-Length: 5\r\n"))
        assertEquals("HTTP/1.1 411 Length Required", statusLine("Transfer-Encoding: chunked\r\n"))
        assertEquals("HTTP/1.1 400 Bad Request", statusLine("Content-Length: -1\r\n"))
        // An empty body passes, and the route answers.
        assertEquals("HTTP/1.1 405 Method Not Allowed", statusLine("Content-Length: 0\r\n"))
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

/** Strict JSON reader for the tests, so every API assertion also proves the body parses. */
private class JsonReader(private val s: String) {
    private var i = 0

    fun read(): Any? = value().also {
        skipSpace()
        check(i == s.length) { "trailing data at $i: $s" }
    }

    private fun skipSpace() {
        while (i < s.length && s[i] in " \t\r\n") i++
    }

    private fun expect(c: Char) {
        skipSpace()
        check(i < s.length && s[i] == c) { "expected '$c' at $i: $s" }
        i++
    }

    private fun value(): Any? {
        skipSpace()
        return when (s[i]) {
            '{' -> LinkedHashMap<String, Any?>().also { m ->
                items('}') {
                    skipSpace()
                    val key = string()
                    expect(':')
                    m[key] = value()
                }
            }
            '[' -> ArrayList<Any?>().also { list -> items(']') { list += value() } }
            '"' -> string()
            else -> {
                val start = i
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '-')) i++
                when (val word = s.substring(start, i)) {
                    "true" -> true
                    "false" -> false
                    "null" -> null
                    else -> word.toLongOrNull() ?: error("bad value '$word' at $start: $s")
                }
            }
        }
    }

    /** Reads comma-separated items from the opening bracket at [i] through [close]. */
    private inline fun items(close: Char, readItem: () -> Unit) {
        i++
        skipSpace()
        if (s[i] == close) {
            i++
            return
        }
        while (true) {
            readItem()
            skipSpace()
            val c = s[i++]
            if (c == close) return
            check(c == ',') { "expected ',' or '$close' at ${i - 1}: $s" }
        }
    }

    private fun string(): String {
        check(s[i] == '"') { "expected string at $i: $s" }
        i++
        val out = StringBuilder()
        while (true) {
            val c = s[i++]
            when {
                c == '"' -> return out.toString()
                c < ' ' -> error("raw control character at ${i - 1}: $s")
                c != '\\' -> out.append(c)
                else -> when (val e = s[i++]) {
                    '"', '\\', '/' -> out.append(e)
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000c')
                    'u' -> out.append(s.substring(i, i + 4).toInt(16).toChar()).also { i += 4 }
                    else -> error("bad escape \\$e at ${i - 1}: $s")
                }
            }
        }
    }
}
