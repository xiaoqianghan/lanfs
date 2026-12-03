package com.lanfs.meta

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Builds image files byte by byte, the way cameras and phones lay them out. */
object TestImages {

    /** One TIFF tag. [children] makes it a pointer to sub-IFDs (ExifIFD, SubIFDs). */
    class Tag(
        val id: Int,
        val type: Int = LONG,
        val values: List<Long> = emptyList(),
        val ascii: String? = null,
        val children: List<List<Tag>>? = null,
    )

    const val SHORT = 3
    const val LONG = 4

    fun short(id: Int, vararg v: Int) = Tag(id, SHORT, v.map { it.toLong() })
    fun long(id: Int, vararg v: Int) = Tag(id, LONG, v.map { it.toLong() })
    fun ascii(id: Int, s: String) = Tag(id, 2, ascii = s)

    /** EXIF tags as a phone camera writes them. Null arguments are left out. */
    fun exifTags(taken: String? = null, offset: String? = null, orientation: Int? = null): List<Tag> {
        val exif = listOfNotNull(
            taken?.let { ascii(0x9003, it) },
            offset?.let { ascii(0x9011, it) },
        )
        return listOfNotNull(
            ascii(0x010F, "TestCam"),
            orientation?.let { short(0x0112, it) },
            Tag(0x8769, children = listOf(exif)),
        )
    }

    /** A TIFF structure: header, IFD0, then every sub-IFD and out-of-line value after it. */
    fun tiff(ifd0: List<Tag>, little: Boolean = true): ByteArray {
        val out = Buf(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        out.bytes(if (little) "II".toByteArray() else "MM".toByteArray())
        out.u16(42)
        out.u32(8)
        writeIfd(out, ifd0)
        return out.toByteArray()
    }

    private fun writeIfd(out: Buf, tags: List<Tag>): Int {
        val start = out.size
        val sorted = tags.sortedBy { it.id }
        out.u16(sorted.size)
        repeat(sorted.size * 12 + 4) { out.byte(0) }
        sorted.forEachIndexed { i, t ->
            val entry = start + 2 + i * 12
            val values: ByteArray
            val count: Int
            if (t.ascii != null) {
                values = t.ascii.toByteArray(Charsets.US_ASCII) + 0.toByte()
                count = values.size
            } else {
                val nums = t.children?.map { writeIfd(out, it).toLong() } ?: t.values
                val b = Buf(out.order)
                nums.forEach { if (t.type == SHORT) b.u16(it.toInt()) else b.u32(it.toInt()) }
                values = b.toByteArray()
                count = nums.size
            }
            out.put16(entry, t.id)
            out.put16(entry + 2, t.ascii?.let { 2 } ?: t.type)
            out.put32(entry + 4, count)
            if (values.size <= 4) {
                values.forEachIndexed { k, v -> out.put8(entry + 8 + k, v.toInt()) }
            } else {
                out.put32(entry + 8, out.size)
                out.bytes(values)
                if (out.size % 2 == 1) out.byte(0)
            }
        }
        return start
    }

    /**
     * A 40×30 baseline JPEG encoded by macOS `sips`, with its EXIF and APP13 segments removed
     * (as WeChat leaves photos): SOI, JFIF APP0, SOF0, DHT, DQT, DRI, SOS, scan data, EOI.
     */
    private val BASE_JPEG: ByteArray = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAASABIAAD/wAARCAAeACgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL" +
            "/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0" +
            "NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5" +
            "usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL" +
            "/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygp" +
            "KjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3" +
            "uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9sAQwAPDw8PDw8aDw8aJBoaGiQxJCQkJDE+MTExMTE+" +
            "Sz4+Pj4+PktLS0tLS0tLWlpaWlpaaWlpaWl2dnZ2dnZ2dnZ2/9sAQwESExMeHB40HBw0e1RFVHt7e3t7e3t7e3t7e3t7e3t7" +
            "e3t7e3t7e3t7e3t7e3t7e3t7e3t7e3t7e3t7e3t7e3t7/90ABAAD/9oADAMBAAIRAxEAPwDj1hqdYaurDU6w16EqpjRrFNYa" +
            "sLDVxYasLDWEqp61GsUlhqTya0FhqTyaxdU9GNbQ/9CusNTrDVxYxU6xiplVPCo1iosNWFhq2sYqwsYrCVU9WjWKaw1J5NX1" +
            "jFSeWKxdU9KNbQ//2Q==",
    )

    /**
     * A real JPEG whose frame header says [width]×[height] (the pixels stay 40×30; nothing
     * here decodes them), with an EXIF APP1 right after SOI when [exif] is given.
     */
    fun jpeg(width: Int, height: Int, exif: List<Tag>? = null, little: Boolean = true): ByteArray {
        val encoded = BASE_JPEG.copyOf()
        val sof = (2 until encoded.size - 1).first { encoded[it] == 0xFF.toByte() && encoded[it + 1] == 0xC0.toByte() }
        be16(height).copyInto(encoded, sof + 5)
        be16(width).copyInto(encoded, sof + 7)
        if (exif == null) return encoded
        val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff(exif, little)
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload
        return encoded.copyOfRange(0, 2) + app1 + encoded.copyOfRange(2, encoded.size)
    }

    /**
     * A DNG laid out like a phone's: IFD0 is a small preview (NewSubfileType 1) holding the
     * orientation and EXIF; the raw image is a SubIFD whose DefaultCropSize is the output size.
     */
    fun dng(rawWidth: Int, rawHeight: Int, cropWidth: Int, cropHeight: Int, exif: List<Tag>): ByteArray {
        val raw = listOf(
            long(0x00FE, 0), long(0x0100, rawWidth), long(0x0101, rawHeight),
            long(0xC620, cropWidth, cropHeight),
        )
        val ifd0 = exif + listOf(
            long(0x00FE, 1), long(0x0100, 256), long(0x0101, 171),
            Tag(0x014A, children = listOf(raw)),
        )
        return tiff(ifd0, little = true) + ByteArray(1000)
    }

    /**
     * A HEIC with a primary item of [width]×[height] (ispe), rotated by [quarterTurns] (irot),
     * and an Exif item whose bytes sit in `mdat` after [padding] bytes of image data.
     */
    fun heic(width: Int, height: Int, quarterTurns: Int, exif: List<Tag>?, padding: Int = 0): ByteArray {
        val exifData = exif?.let { byteArrayOf(0, 0, 0, 6) + "Exif".toByteArray() + byteArrayOf(0, 0) + tiff(it, little = false) }
        fun box(type: String, vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { a, b -> a + b }
            return be32(body.size + 8) + type.toByteArray() + body
        }
        fun full(type: String, version: Int, flags: Int, vararg parts: ByteArray) =
            box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()), *parts)
        fun infe(id: Int, type: String) = full("infe", 2, 0, be16(id), be16(0), type.toByteArray(), byteArrayOf(0))

        val ftyp = box("ftyp", "heic".toByteArray(), be32(0), "mif1heic".toByteArray())
        val items = listOfNotNull(infe(1, "hvc1"), exifData?.let { infe(2, "Exif") })
        val ipco = box(
            "ipco",
            full("ispe", 0, 0, be32(width), be32(height)),
            box("irot", byteArrayOf(quarterTurns.toByte())),
        )
        val ipma = full("ipma", 0, 0, be32(1), be16(1), byteArrayOf(2, 0x81.toByte(), 0x02))
        fun meta(exifOffset: Int) = full(
            "meta", 0, 0,
            full("hdlr", 0, 0, be32(0), "pict".toByteArray(), ByteArray(12), byteArrayOf(0)),
            full("pitm", 0, 0, be16(1)),
            full("iinf", 0, 0, be16(items.size), *items.toTypedArray()),
            // iloc v0: offset_size 4, length_size 4, base_offset_size 0.
            full(
                "iloc", 0, 0, byteArrayOf(0x44, 0x00), be16(if (exifData == null) 0 else 1),
                *(if (exifData == null) emptyArray() else arrayOf(be16(2), be16(0), be16(1), be32(exifOffset), be32(exifData.size))),
            ),
            box("iprp", ipco, ipma),
        )
        val head = ftyp.size + meta(0).size
        val exifOffset = head + 8 + padding
        val mdat = box("mdat", ByteArray(padding), exifData ?: ByteArray(0))
        return ftyp + meta(exifOffset) + mdat
    }

    fun png(width: Int, height: Int, exif: List<Tag>? = null): ByteArray {
        fun chunk(type: String, data: ByteArray) = be32(data.size) + type.toByteArray() + data + be32(0)
        val ihdr = be32(width) + be32(height) + byteArrayOf(8, 2, 0, 0, 0)
        return byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) +
            chunk("IHDR", ihdr) + (exif?.let { chunk("eXIf", tiff(it)) } ?: ByteArray(0)) +
            chunk("IDAT", ByteArray(10)) + chunk("IEND", ByteArray(0))
    }

    /** An extended WebP (VP8X) with an EXIF chunk. */
    fun webp(width: Int, height: Int, exif: List<Tag>): ByteArray {
        fun chunk(type: String, data: ByteArray) = type.toByteArray() + le32(data.size) + data + (if (data.size % 2 == 1) byteArrayOf(0) else ByteArray(0))
        val vp8x = byteArrayOf(0x08, 0, 0, 0) + le24(width - 1) + le24(height - 1)
        val body = "WEBP".toByteArray() + chunk("VP8X", vp8x) + chunk("VP8L", ByteArray(20)) + chunk("EXIF", tiff(exif))
        return "RIFF".toByteArray() + le32(body.size) + body
    }

    private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun le24(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte())

    private class Buf(val order: ByteOrder) {
        private var data = ByteArray(256)
        var size = 0
            private set

        fun byte(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v.toByte()
        }
        fun bytes(b: ByteArray) = b.forEach { byte(it.toInt()) }
        fun u16(v: Int) = bytes(ByteBuffer.allocate(2).order(order).putShort(v.toShort()).array())
        fun u32(v: Int) = bytes(ByteBuffer.allocate(4).order(order).putInt(v).array())
        fun put8(at: Int, v: Int) { data[at] = v.toByte() }
        fun put16(at: Int, v: Int) = ByteBuffer.allocate(2).order(order).putShort(v.toShort()).array().forEachIndexed { i, b -> data[at + i] = b }
        fun put32(at: Int, v: Int) = ByteBuffer.allocate(4).order(order).putInt(v).array().forEachIndexed { i, b -> data[at + i] = b }
        fun toByteArray() = data.copyOf(size)
    }
}
