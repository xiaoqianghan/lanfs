package com.lanfs.meta

import com.lanfs.meta.TestImages.exifTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ImageMetaReaderTest {

    private var opens = 0

    private fun read(bytes: ByteArray): ImageMeta = ImageMetaReader.read(bytes.size.toLong()) { offset ->
        opens++
        ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }

    private val may1 = LocalDateTime.of(2023, 5, 1, 10, 0, 0)

    @Test fun jpegWithExif() {
        for (little in listOf(true, false)) {
            val m = read(TestImages.jpeg(40, 30, exifTags(taken = "2023:05:01 10:00:00"), little))
            assertEquals(ImageMeta(taken = may1, width = 40, height = 30), m)
            assertEquals("2023-05-01T10:00:00", m.takenText())
        }
        assertEquals(1, opens / 2) // one open per file: everything is in the first block
    }

    @Test fun jpegWithTimeZone() {
        val m = read(TestImages.jpeg(40, 30, exifTags(taken = "2023:05:01 23:30:00", offset = "+08:00")))
        assertEquals(ZoneOffset.ofHours(8), m.takenOffset)
        assertEquals("2023-05-01T23:30:00+08:00", m.takenText())
        // The offset wins over the zone used for offset-less times.
        assertEquals(java.time.Instant.parse("2023-05-01T15:30:00Z").toEpochMilli(), m.takenMillis(ZoneId.of("America/New_York")))
    }

    @Test fun offsetLessTimeIsReadInTheGivenZone() {
        val m = read(TestImages.jpeg(4, 3, exifTags(taken = "2023:05:01 10:00:00")))
        assertEquals(java.time.Instant.parse("2023-05-01T02:00:00Z").toEpochMilli(), m.takenMillis(ZoneId.of("Asia/Shanghai")))
    }

    @Test fun jpegWithoutExifStillHasItsSize() {
        // WeChat strips EXIF; the size comes from the JPEG frame header.
        assertEquals(ImageMeta(width = 40, height = 30), read(TestImages.jpeg(40, 30)))
        // EXIF without DateTimeOriginal, or with a placeholder date.
        assertEquals(ImageMeta(width = 40, height = 30), read(TestImages.jpeg(40, 30, exifTags())))
        assertNull(read(TestImages.jpeg(4, 3, exifTags(taken = "0000:00:00 00:00:00"))).taken)
        assertNull(read(TestImages.jpeg(4, 3, exifTags(taken = "    :  :     :  :  "))).taken)
        // A bad offset is dropped, the time kept.
        val m = read(TestImages.jpeg(4, 3, exifTags(taken = "2023:05:01 10:00:00", offset = "  :  ")))
        assertEquals(may1, m.taken)
        assertNull(m.takenOffset)
    }

    @Test fun orientationSixSwapsWidthAndHeight() {
        val m = read(TestImages.jpeg(400, 300, exifTags(taken = "2023:05:01 10:00:00", orientation = 6)))
        assertEquals(300, m.width)
        assertEquals(400, m.height)
        for (o in listOf(1, 2, 3, 4)) assertEquals(400, read(TestImages.jpeg(400, 300, exifTags(orientation = o))).width)
        for (o in listOf(5, 7, 8)) assertEquals(300, read(TestImages.jpeg(400, 300, exifTags(orientation = o))).width)
    }

    @Test fun dngUsesTheRawImageCropAndOrientation() {
        val m = read(TestImages.dng(4048, 3036, 4000, 3000, exifTags(taken = "2023:05:01 10:00:00", offset = "+08:00", orientation = 6)))
        assertEquals(ImageMeta(may1, ZoneOffset.ofHours(8), width = 3000, height = 4000), m)
    }

    @Test fun heicReadsIspeIrotAndTheExifItem() {
        val m = read(TestImages.heic(4032, 3024, quarterTurns = 1, exif = exifTags(taken = "2023:05:01 10:00:00", offset = "-05:00", orientation = 6)))
        // irot turns it; the EXIF orientation is not applied a second time.
        assertEquals(ImageMeta(may1, ZoneOffset.ofHours(-5), width = 3024, height = 4032), m)
        assertEquals(ImageMeta(width = 4032, height = 3024), read(TestImages.heic(4032, 3024, 0, exif = null)))
    }

    @Test fun heicExifFarIntoTheFileCostsOneMoreOpen() {
        opens = 0
        val m = read(TestImages.heic(4032, 3024, 0, exifTags(taken = "2023:05:01 10:00:00"), padding = 3_000_000))
        assertEquals(may1, m.taken)
        assertEquals(2, opens)
    }

    @Test fun pngAndWebp() {
        assertEquals(ImageMeta(width = 640, height = 480), read(TestImages.png(640, 480)))
        assertEquals(ImageMeta(may1, width = 480, height = 640), read(TestImages.png(640, 480, exifTags(taken = "2023:05:01 10:00:00", orientation = 8))))
        assertEquals(ImageMeta(may1, width = 1920, height = 1080), read(TestImages.webp(1920, 1080, exifTags(taken = "2023:05:01 10:00:00"))))
    }

    @Test fun unreadableContentIsEmptyNotAnError() {
        assertEquals(ImageMeta.EMPTY, read(ByteArray(0)))
        assertEquals(ImageMeta.EMPTY, read("not an image at all".toByteArray()))
        val jpeg = TestImages.jpeg(40, 30, exifTags(taken = "2023:05:01 10:00:00"))
        // Cut off inside the EXIF block: neither the time nor the frame header survives.
        assertEquals(ImageMeta.EMPTY, read(jpeg.copyOf(40)))
        // Garbage TIFF offsets inside an otherwise good JPEG: keep the size.
        val bad = jpeg.copyOf().also { it[2 + 4 + 6 + 4] = 0x7F; it[2 + 4 + 6 + 5] = 0x7F }
        assertEquals(ImageMeta(width = 40, height = 30), read(bad))
    }

    @Test(expected = IOException::class)
    fun ioErrorsPropagateSoTheyAreNotCached() {
        ImageMetaReader.read(100) { throw IOException("provider died") }
    }
}
