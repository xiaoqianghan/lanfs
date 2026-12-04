package com.lanfs.meta

import com.lanfs.meta.TestMedia.SparseFile
import com.lanfs.meta.TestMedia.Track
import com.lanfs.meta.TestMedia.exifTags
import com.lanfs.meta.TestMedia.movie
import com.lanfs.meta.TestMedia.since1904
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class MediaMetaReaderTest {

    private var opens = 0

    private fun read(bytes: ByteArray): MediaMeta = MediaMetaReader.read(bytes.size.toLong()) { offset ->
        opens++
        ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }

    private val may1 = LocalDateTime.of(2023, 5, 1, 10, 0, 0)

    @Test fun jpegWithExif() {
        for (little in listOf(true, false)) {
            val m = read(TestMedia.jpeg(40, 30, exifTags(taken = "2023:05:01 10:00:00"), little))
            assertEquals(MediaMeta(taken = may1, width = 40, height = 30), m)
            assertEquals("2023-05-01T10:00:00", m.takenText())
        }
        assertEquals(1, opens / 2) // one open per file: everything is in the first block
    }

    @Test fun jpegWithTimeZone() {
        val m = read(TestMedia.jpeg(40, 30, exifTags(taken = "2023:05:01 23:30:00", offset = "+08:00")))
        assertEquals(ZoneOffset.ofHours(8), m.takenOffset)
        assertEquals("2023-05-01T23:30:00+08:00", m.takenText())
        // The offset wins over the zone used for offset-less times.
        assertEquals(java.time.Instant.parse("2023-05-01T15:30:00Z").toEpochMilli(), m.takenMillis(ZoneId.of("America/New_York")))
    }

    @Test fun offsetLessTimeIsReadInTheGivenZone() {
        val m = read(TestMedia.jpeg(4, 3, exifTags(taken = "2023:05:01 10:00:00")))
        assertEquals(java.time.Instant.parse("2023-05-01T02:00:00Z").toEpochMilli(), m.takenMillis(ZoneId.of("Asia/Shanghai")))
    }

    @Test fun jpegWithoutExifStillHasItsSize() {
        // WeChat strips EXIF; the size comes from the JPEG frame header.
        assertEquals(MediaMeta(width = 40, height = 30), read(TestMedia.jpeg(40, 30)))
        // EXIF without DateTimeOriginal, or with a placeholder date.
        assertEquals(MediaMeta(width = 40, height = 30), read(TestMedia.jpeg(40, 30, exifTags())))
        assertNull(read(TestMedia.jpeg(4, 3, exifTags(taken = "0000:00:00 00:00:00"))).taken)
        assertNull(read(TestMedia.jpeg(4, 3, exifTags(taken = "    :  :     :  :  "))).taken)
        // A bad offset is dropped, the time kept.
        val m = read(TestMedia.jpeg(4, 3, exifTags(taken = "2023:05:01 10:00:00", offset = "  :  ")))
        assertEquals(may1, m.taken)
        assertNull(m.takenOffset)
    }

    @Test fun orientationSixSwapsWidthAndHeight() {
        val m = read(TestMedia.jpeg(400, 300, exifTags(taken = "2023:05:01 10:00:00", orientation = 6)))
        assertEquals(300, m.width)
        assertEquals(400, m.height)
        for (o in listOf(1, 2, 3, 4)) assertEquals(400, read(TestMedia.jpeg(400, 300, exifTags(orientation = o))).width)
        for (o in listOf(5, 7, 8)) assertEquals(300, read(TestMedia.jpeg(400, 300, exifTags(orientation = o))).width)
    }

    @Test fun dngUsesTheRawImageCropAndOrientation() {
        val m = read(TestMedia.dng(4048, 3036, 4000, 3000, exifTags(taken = "2023:05:01 10:00:00", offset = "+08:00", orientation = 6)))
        assertEquals(MediaMeta(may1, ZoneOffset.ofHours(8), width = 3000, height = 4000), m)
    }

    @Test fun heicReadsIspeIrotAndTheExifItem() {
        val m = read(TestMedia.heic(4032, 3024, quarterTurns = 1, exif = exifTags(taken = "2023:05:01 10:00:00", offset = "-05:00", orientation = 6)))
        // irot turns it; the EXIF orientation is not applied a second time.
        assertEquals(MediaMeta(may1, ZoneOffset.ofHours(-5), width = 3024, height = 4032), m)
        assertEquals(MediaMeta(width = 4032, height = 3024), read(TestMedia.heic(4032, 3024, 0, exif = null)))
    }

    @Test fun heicExifFarIntoTheFileCostsOneMoreOpen() {
        opens = 0
        val m = read(TestMedia.heic(4032, 3024, 0, exifTags(taken = "2023:05:01 10:00:00"), padding = 3_000_000))
        assertEquals(may1, m.taken)
        assertEquals(2, opens)
    }

    @Test fun pngAndWebp() {
        assertEquals(MediaMeta(width = 640, height = 480), read(TestMedia.png(640, 480)))
        assertEquals(MediaMeta(may1, width = 480, height = 640), read(TestMedia.png(640, 480, exifTags(taken = "2023:05:01 10:00:00", orientation = 8))))
        assertEquals(MediaMeta(may1, width = 1920, height = 1080), read(TestMedia.webp(1920, 1080, exifTags(taken = "2023:05:01 10:00:00"))))
    }

    private fun read(file: SparseFile): MediaMeta = MediaMetaReader.read(file.size, file::open)

    private val created = since1904("2024-03-05T06:22:10Z")
    private val recorded = LocalDateTime.of(2024, 3, 5, 6, 22, 10)
    private val camera = Track("vide", 1920, 1080)

    @Test fun movieAfterAHugeMdatIsReachedBySizesAlone() {
        // 5 GB of media data needs mdat's 64-bit size. 7407 ticks at 600 per second are 12.345 s.
        val file = movie(listOf(camera), created, timescale = 600, duration = 7407, mdatSize = 5L shl 30)
        val m = read(file)
        assertEquals(MediaMeta(recorded, ZoneOffset.UTC, 1920, 1080, durationMs = 12345), m)
        assertEquals("2024-03-05T06:22:10Z", m.takenText())
        // The first block, then the moov's: nothing in between is read.
        assertEquals(2, file.opened.size)
        assertTrue(file.opened.toString(), file.opened.none { it in 1 until (5L shl 30) })
    }

    @Test fun faststartMovieIsReadInOneOpen() {
        val file = movie(listOf(camera), created, duration = 7407, mdatSize = 50_000_000, faststart = true)
        assertEquals(MediaMeta(recorded, ZoneOffset.UTC, 1920, 1080, durationMs = 12345), read(file))
        assertEquals(1, file.opened.size)
    }

    @Test fun quarterTurnSwapsWidthAndHeight() {
        // Phones record portrait video as landscape frames plus a rotation matrix.
        for (degrees in listOf(90, 270)) {
            val m = read(movie(listOf(Track("vide", 1920, 1080, degrees)), created, duration = 600))
            assertEquals("$degrees", 1080 to 1920, m.width to m.height)
        }
        val upsideDown = read(movie(listOf(Track("vide", 1920, 1080, 180)), created, duration = 600))
        assertEquals(1920 to 1080, upsideDown.width to upsideDown.height)
    }

    @Test fun version1HeadersHave64BitTimes() {
        // A time after 2040 and a length over 2^32 ticks only fit version 1 boxes.
        val m = read(movie(listOf(Track("vide", 3840, 2160)), since1904("2050-01-02T03:04:05Z"), timescale = 90_000, duration = 36_000L * 90_000 + 45_000, version = 1))
        assertEquals(MediaMeta(LocalDateTime.of(2050, 1, 2, 3, 4, 5), ZoneOffset.UTC, 3840, 2160, durationMs = 36_000_500), m)
    }

    @Test fun unsetCreationTimeAndLengthAreNull() {
        // Recorders without a clock leave creation_time 0; a fragmented MP4 leaves mvhd's duration 0.
        assertEquals(MediaMeta(width = 1920, height = 1080), read(movie(listOf(camera), created = 0, duration = 0)))
        val before1970 = read(movie(listOf(camera), since1904("1969-12-31T23:59:59Z"), duration = 600))
        assertEquals(MediaMeta(width = 1920, height = 1080, durationMs = 1000), before1970)
    }

    @Test fun theFirstVideoTrackGivesTheSize() {
        // The audio track comes first, with a sample table that pushes the video track into a later block.
        val tracks = listOf(Track("soun", sampleTableBytes = 300_000), Track("vide", 1280, 720, degrees = 90))
        for (brand in listOf("isom", "qt  ")) {
            assertEquals(brand, MediaMeta(recorded, ZoneOffset.UTC, 720, 1280, durationMs = 1000), read(movie(tracks, created, duration = 600, brand = brand)))
        }
        // Audio only: no size.
        assertEquals(MediaMeta(recorded, ZoneOffset.UTC, durationMs = 1000), read(movie(listOf(Track("soun")), created, duration = 600)))
    }

    @Test fun unreadableContentIsEmptyNotAnError() {
        assertEquals(MediaMeta.EMPTY, read(ByteArray(0)))
        assertEquals(MediaMeta.EMPTY, read("not an image at all".toByteArray()))
        val jpeg = TestMedia.jpeg(40, 30, exifTags(taken = "2023:05:01 10:00:00"))
        // Cut off inside the EXIF block: neither the time nor the frame header survives.
        assertEquals(MediaMeta.EMPTY, read(jpeg.copyOf(40)))
        // Garbage TIFF offsets inside an otherwise good JPEG: keep the size.
        val bad = jpeg.copyOf().also { it[2 + 4 + 6 + 4] = 0x7F; it[2 + 4 + 6 + 5] = 0x7F }
        assertEquals(MediaMeta(width = 40, height = 30), read(bad))
    }

    @Test(expected = IOException::class)
    fun ioErrorsPropagateSoTheyAreNotCached() {
        MediaMetaReader.read(100) { throw IOException("provider died") }
    }
}
