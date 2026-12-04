package com.lanfs.server

import com.lanfs.meta.MetaCache
import com.lanfs.meta.TestMedia
import com.lanfs.meta.TestMedia.Track
import com.lanfs.meta.TestMedia.exifTags
import com.lanfs.meta.TestMedia.movie
import com.lanfs.meta.TestMedia.since1904
import com.lanfs.storage.FileStorage
import com.lanfs.storage.RelPath
import com.lanfs.storage.Storage
import com.lanfs.thumb.ThumbnailGenerator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** `taken`, `width`, `height`, `duration`, `thumb` and `time=taken` over folders of real-format photos and videos. */
class MediaApiTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Counts every time file content is opened, so tests can prove the cache was used. */
    private class CountingStorage(private val inner: Storage) : Storage by inner {
        val opens = AtomicInteger()
        override fun open(path: RelPath, offset: Long): InputStream {
            opens.incrementAndGet()
            return inner.open(path, offset)
        }
    }

    private lateinit var root: File
    private lateinit var cacheDir: File
    private lateinit var storage: CountingStorage
    private var server: LanServer? = null
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun start() {
        server?.stop()
        storage = CountingStorage(FileStorage(root))
        server = LanServer(storage, cacheDir, ThumbnailGenerator { _, _, _ -> null }, port = 0, zone = { zone }).also { it.start() }
    }

    private fun write(name: String, bytes: ByteArray, modified: String, folder: String = "Photos") {
        val f = File(root, "$folder/$name")
        f.parentFile!!.mkdirs()
        f.writeBytes(bytes)
        assertTrue(f.setLastModified(Instant.parse(modified).toEpochMilli()))
    }

    @Before fun setUp() {
        root = tmp.newFolder("root")
        cacheDir = tmp.newFolder("cache")
        File(root, "Photos").mkdirs()
        // Natural order: a, b, c, notes, raw, rot, wechat. Comments give each one's capture time in UTC.
        write("a.jpg", TestMedia.jpeg(40, 30, exifTags(taken = "2023:05:01 10:00:00")), "2025-01-01T00:00:00Z") // 02:00Z, via the phone's zone
        write("b.jpg", TestMedia.jpeg(40, 30, exifTags(taken = "2023:05:01 23:30:00", offset = "+08:00")), "2025-01-01T00:00:00Z") // 15:30Z
        write("c.heic", TestMedia.heic(4032, 3024, 1, exifTags(taken = "2023:05:02 09:00:00", offset = "+08:00")), "2023-05-01T05:00:00Z") // May 2
        write("notes.txt", "hi".toByteArray(), "2023-05-01T06:00:00Z")
        write("raw.dng", TestMedia.dng(4048, 3036, 4000, 3000, exifTags(taken = "2023:05:01 08:00:00")), "2025-01-01T00:00:00Z") // 00:00Z
        write("rot.jpg", TestMedia.jpeg(400, 300, exifTags(taken = "2024:01:01 00:00:00", orientation = 6)), "2023-05-01T03:00:00Z") // 2024
        write("wechat.jpg", TestMedia.jpeg(40, 30), "2023-05-01T12:00:00Z") // no EXIF: falls back to mtime
        start()
    }

    @After fun tearDown() { server?.stop() }

    private fun json(path: String): Map<*, *> {
        val c = URL("http://127.0.0.1:${server!!.localPort}$path").openConnection() as HttpURLConnection
        assertEquals(path, 200, c.responseCode)
        return JsonReader(c.inputStream.use { String(it.readBytes()) }).read() as Map<*, *>
    }

    private fun results(query: String) = (json("/api/search?$query")["results"] as List<*>).map { it as Map<*, *> }
    private fun list(folder: String) = (json("/api/list?path=$folder")["entries"] as List<*>).map { it as Map<*, *> }.associateBy { it["name"] as String }
    private fun names(query: String) = results(query).map { it["name"] }

    /** May 1 2023, Beijing time. */
    private val may1 = "under=Photos&after=2023-05-01T00:00:00%2B08:00&before=2023-05-02T00:00:00%2B08:00"

    @Test fun listAddsTakenAndDisplaySizeToImagesOnly() {
        val entries = list("Photos")
        fun check(name: String, taken: String?, width: Long?, height: Long?) {
            val e = entries.getValue(name)
            assertTrue(name, e.containsKey("taken") && e.containsKey("width") && e.containsKey("height"))
            assertEquals(name, listOf(taken, width, height), listOf(e["taken"], e["width"], e["height"]))
        }
        check("a.jpg", "2023-05-01T10:00:00", 40, 30)
        check("b.jpg", "2023-05-01T23:30:00+08:00", 40, 30)
        check("c.heic", "2023-05-02T09:00:00+08:00", 3024, 4032)
        check("raw.dng", "2023-05-01T08:00:00", 4000, 3000)
        check("rot.jpg", "2024-01-01T00:00:00", 300, 400)
        check("wechat.jpg", null, 40, 30)
        assertEquals("/thumb?path=Photos%2Fc.heic", entries.getValue("c.heic")["thumb"])
        assertFalse("only videos have a duration", entries.getValue("a.jpg").containsKey("duration"))
        val notes = entries.getValue("notes.txt")
        assertFalse(listOf("taken", "width", "height", "duration", "thumb").any { notes.containsKey(it) })
        val dirs = (json("/api/list")["entries"] as List<*>).map { it as Map<*, *> }
        assertFalse(dirs.single().containsKey("taken"))
    }

    @Test fun searchByTakenFallsBackToModifiedAndPages() {
        // By mtime, May 1 holds the HEIC, the note, the rotated photo and the WeChat image.
        assertEquals(listOf("c.heic", "notes.txt", "rot.jpg", "wechat.jpg"), names(may1))
        assertEquals(listOf("c.heic", "notes.txt", "rot.jpg", "wechat.jpg"), names("$may1&time=modified"))
        // By capture time: the EXIF dates win; the note and the WeChat image fall back to their mtime.
        assertEquals(listOf("a.jpg", "b.jpg", "notes.txt", "raw.dng", "wechat.jpg"), names("$may1&time=taken"))
        // A null `taken` tells the caller the match came from `modified`.
        assertEquals(listOf(null), results("$may1&time=taken&q=wechat").map { it["taken"] })

        val seen = ArrayList<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = json("/api/search?$may1&time=taken&ext=jpg,heic,dng&limit=2" + (cursor?.let { "&cursor=$it" } ?: ""))
            assertEquals("Asia/Shanghai", page["time_zone"])
            seen += (page["results"] as List<*>).map { (it as Map<*, *>)["name"] as String }
            cursor = page["next_cursor"] as String?
            pages++
        } while (cursor != null)
        assertEquals(listOf("a.jpg", "b.jpg", "raw.dng", "wechat.jpg"), seen)
        assertEquals(2, pages)
    }

    @Test fun secondSearchReadsNoFileContent() {
        // Filters that need no EXIF read nothing beyond the results shown.
        assertEquals(listOf("notes.txt"), names("under=Photos&ext=txt"))
        assertEquals(0, storage.opens.get())

        val expected = listOf("a.jpg", "b.jpg", "notes.txt", "raw.dng", "wechat.jpg")
        assertEquals(expected, names("$may1&time=taken"))
        assertEquals(6, storage.opens.get()) // each image once
        assertEquals(expected, names("$may1&time=taken"))
        assertEquals(json("/api/list?path=Photos").size, 2)
        assertEquals(6, storage.opens.get())

        // The cache survives a restart.
        start()
        assertEquals(expected, names("$may1&time=taken"))
        assertEquals(0, storage.opens.get())

        // An edited photo (new size and mtime) is read again, and only it.
        write("a.jpg", TestMedia.jpeg(40, 30, exifTags(taken = "2023:06:01 10:00:00", offset = "+08:00")), "2025-02-01T00:00:00Z")
        assertEquals(expected - "a.jpg", names("$may1&time=taken"))
        assertEquals(1, storage.opens.get())
    }

    @Test fun slowReadsReturnShortPagesThatResumeWhereTheyStopped() {
        val fs = FileStorage(root)
        // No time budget: every page reads one batch of two files, then stops.
        val api = Api(fs, MetaCache(fs, file = null), { zone }, metaTimeBudgetMs = 0, lookahead = 2)
        val all = ArrayList<String>()
        var offset = 0
        var pages = 0
        while (true) {
            val q = SearchQuery.parse(mapOf("under" to "Photos", "time" to "taken", "after" to "2023-05-01T00:00:00+08:00", "before" to "2023-05-02T00:00:00+08:00", "cursor" to "$offset"))
            val page = api.walk(q)
            assertFalse(page.truncated)
            all += page.results.map { it.name }
            pages++
            offset = page.nextCursor ?: break
        }
        assertEquals(listOf("a.jpg", "b.jpg", "notes.txt", "raw.dng", "wechat.jpg"), all)
        // The lookahead is two entries, not two images: [a b] [c notes] [raw rot] [wechat].
        assertEquals(4, pages)
    }

    @Test fun unreadableImagesHaveNullFields() {
        write("empty.jpg", ByteArray(0), "2023-05-01T12:00:00Z")
        write("fake.heic", "not really".toByteArray(), "2023-05-01T12:00:00Z")
        for (name in listOf("empty.jpg", "fake.heic")) {
            val e = results("under=Photos&q=$name").single()
            assertNull(e["taken"]); assertNull(e["width"]); assertNull(e["height"])
            assertTrue(e.containsKey("taken"))
        }
        // They still match a taken search by their mtime.
        assertTrue(names("$may1&time=taken").containsAll(listOf("empty.jpg", "fake.heic")))
    }

    // ---- videos ----

    /** In natural order: a WebM, a phone recording, and a screen capture with no creation time. */
    private fun writeVideos() {
        write("clip.webm", byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(100), "2025-01-01T00:00:00Z", "Videos")
        // Recorded in portrait at 17:00 May 1 Beijing time, its moov after the media data; copied here in 2025.
        val recording = movie(
            listOf(Track("soun"), Track("vide", 1920, 1080, degrees = 90)),
            since1904("2023-05-01T09:00:00Z"), timescale = 600, duration = 7407, mdatSize = 200_000,
        )
        write("portrait.mp4", recording.toByteArray(), "2025-01-01T00:00:00Z", "Videos")
        val screen = movie(listOf(Track("vide", 1280, 720)), created = 0, duration = 0, faststart = true, brand = "qt  ")
        write("screen.mov", screen.toByteArray(), "2023-05-01T12:00:00Z", "Videos") // 20:00 May 1 Beijing time
    }

    @Test fun videosHaveTheirTimeSizeLengthAndThumbnail() {
        writeVideos()
        val entries = list("Videos")
        fun check(name: String, taken: String?, width: Long?, height: Long?, duration: Double?, mime: String) {
            val fields = listOf("taken", "width", "height", "duration", "mime", "thumb")
            val e = entries.getValue(name)
            assertTrue(name, fields.all { e.containsKey(it) })
            assertEquals(name, listOf(taken, width, height, duration, mime, "/thumb?path=Videos%2F$name"), fields.map { e[it] })
        }
        check("portrait.mp4", "2023-05-01T09:00:00Z", 1080, 1920, 12.345, "video/mp4")
        check("screen.mov", null, 1280, 720, null, "video/quicktime")
        check("clip.webm", null, null, null, null, "video/webm")
    }

    @Test fun takenSearchFindsVideosByTheirCreationTime() {
        writeVideos()
        val may1Videos = may1.replace("under=Photos", "under=Videos")
        // By mtime, only the screen capture is from May 1.
        assertEquals(listOf("screen.mov"), names(may1Videos))
        // By capture time the recording matches too; the screen capture has none and keeps its mtime.
        assertEquals(listOf("portrait.mp4", "screen.mov"), names("$may1Videos&time=taken"))
        assertEquals(listOf("2023-05-01T09:00:00Z", null), results("$may1Videos&time=taken").map { it["taken"] })
    }

    @Test fun videoMetadataSurvivesARestart() {
        writeVideos()
        val before = json("/api/list?path=Videos")
        assertTrue(storage.opens.get() > 0)
        start()
        assertEquals(before, json("/api/list?path=Videos"))
        assertEquals(0, storage.opens.get())
    }
}
