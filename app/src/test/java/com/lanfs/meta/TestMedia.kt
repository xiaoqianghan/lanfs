package com.lanfs.meta

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.Base64

/** Builds image and video files byte by byte, the way cameras and phones lay them out. */
object TestMedia {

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

    /** One `trak`: [handler] is `vide` or `soun`; [degrees] sets the tkhd matrix; [sampleTableBytes] sizes its `stbl`. */
    class Track(val handler: String, val width: Int = 0, val height: Int = 0, val degrees: Int = 0, val sampleTableBytes: Int = 64)

    /** Seconds since 1904-01-01 UTC, the way mvhd counts. */
    fun since1904(utc: String): Long = Instant.parse(utc).epochSecond + 2_082_844_800L

    /**
     * An MP4 (a QuickTime MOV when [brand] is `qt  `) laid out as a recorder writes it: `ftyp`, then
     * an `mdat` with a 64-bit size and the `moov` after it; or the `moov` first when [faststart], as
     * `ffmpeg -movflags faststart` and most editors write it. The [mdatSize] bytes of media data are
     * zeros. [version] 1 writes mvhd and tkhd with 64-bit times.
     */
    fun movie(
        tracks: List<Track>,
        created: Long,
        timescale: Int = 600,
        duration: Long,
        version: Int = 0,
        mdatSize: Long = 1000,
        faststart: Boolean = false,
        brand: String = "isom",
    ): SparseFile {
        val quickTime = brand == "qt  "
        fun time(v: Long) = if (version == 1) be64(v) else be32(v.toInt())
        fun matrix(degrees: Int): ByteArray {
            val one = 0x10000
            val (a, b) = when (degrees) { 90 -> 0 to one; 180 -> -one to 0; 270 -> 0 to -one; else -> one to 0 }
            // a b u / c d v / x y w, where c = -b and d = a.
            return listOf(a, b, 0, -b, a, 0, 0, 0, 0x40000000).fold(ByteArray(0)) { acc, v -> acc + be32(v) }
        }
        val mvhd = full(
            "mvhd", version, 0,
            time(created), time(created), be32(timescale), time(duration),
            be32(0x10000), be16(0x100), ByteArray(10), matrix(0), ByteArray(24), be32(tracks.size + 1),
        )
        val traks = tracks.mapIndexed { i, t ->
            val video = t.handler == "vide"
            box(
                "trak",
                full(
                    "tkhd", version, 3,
                    time(created), time(created), be32(i + 1), be32(0), time(duration),
                    ByteArray(8), be16(0), be16(0), be16(if (video) 0 else 0x100), be16(0),
                    matrix(t.degrees), be32(t.width shl 16), be32(t.height shl 16),
                ),
                box(
                    "mdia",
                    full("mdhd", 0, 0, be32(0), be32(0), be32(timescale), be32(duration.toInt()), be16(0x55C4), be16(0)),
                    // QuickTime names the component type ("mhlr") where MP4 leaves pre_defined zero.
                    full("hdlr", 0, 0, if (quickTime) "mhlr".toByteArray() else be32(0), t.handler.toByteArray(), ByteArray(12), "Handler".toByteArray() + byteArrayOf(0)),
                    box(
                        "minf",
                        if (video) full("vmhd", 0, 1, ByteArray(8)) else full("smhd", 0, 0, ByteArray(4)),
                        box("stbl", ByteArray(t.sampleTableBytes)),
                    ),
                ),
            )
        }
        val moov = box("moov", mvhd, *traks.toTypedArray())
        val ftyp = box("ftyp", brand.toByteArray(), be32(0x200), brand.toByteArray(), if (quickTime) ByteArray(0) else "mp42".toByteArray())
        val wide = if (quickTime) box("wide") else ByteArray(0)
        return if (faststart) {
            val mdatHeader = be32((mdatSize + 8).toInt()) + "mdat".toByteArray()
            val head = ftyp + moov + mdatHeader
            SparseFile(head.size + mdatSize, listOf(0L to head))
        } else {
            val head = ftyp + wide + be32(1) + "mdat".toByteArray() + be64(16 + mdatSize)
            SparseFile(head.size + mdatSize + moov.size, listOf(0L to head, head.size + mdatSize to moov))
        }
    }

    /**
     * A file of [size] bytes, zero except for [parts] (each an offset and the bytes there), so a
     * test can lay out a 5 GB video. [opened] records the offset of every [open].
     */
    class SparseFile(val size: Long, private val parts: List<Pair<Long, ByteArray>>) {
        val opened = ArrayList<Long>()

        fun open(offset: Long): InputStream {
            opened += offset
            return object : InputStream() {
                private var p = offset
                override fun read(): Int = if (p >= size) -1 else byteAt(p++).toInt() and 0xFF
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (p >= size) return -1
                    val n = minOf(len.toLong(), size - p).toInt()
                    for (i in 0 until n) b[off + i] = byteAt(p + i)
                    p += n
                    return n
                }
            }
        }

        fun toByteArray(): ByteArray = open(0).use { it.readBytes() }.also { opened.clear() }

        private fun byteAt(p: Long): Byte {
            for ((start, bytes) in parts) if (p >= start && p - start < bytes.size) return bytes[(p - start).toInt()]
            return 0
        }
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

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return be32(body.size + 8) + type.toByteArray() + body
    }

    private fun full(type: String, version: Int, flags: Int, vararg parts: ByteArray) =
        box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()), *parts)

    private fun be64(v: Long) = be32((v ushr 32).toInt()) + be32(v.toInt())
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
