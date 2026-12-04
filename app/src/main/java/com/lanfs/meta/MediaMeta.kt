package com.lanfs.meta

import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * What the JSON API reports about an image or video. Any field is null when the file does not say.
 * [width] and [height] are as displayed, after the EXIF orientation, HEIF `irot` or video track matrix.
 */
data class MediaMeta(
    /** EXIF DateTimeOriginal (the camera's wall-clock time), or a video's creation time in UTC. */
    val taken: LocalDateTime? = null,
    /** EXIF OffsetTimeOriginal when the camera recorded it; UTC for videos. */
    val takenOffset: ZoneOffset? = null,
    val width: Int? = null,
    val height: Int? = null,
    /** Videos only. */
    val durationMs: Long? = null,
) {
    /** `2024-03-05T14:22:10+08:00`, or `2024-03-05T14:22:10` without an offset. */
    fun takenText(): String? = taken?.let { ISO_SECONDS.format(it) + (takenOffset?.id ?: "") }

    /** Epoch millis of [taken]; an offset-less time is read in [zone]. */
    fun takenMillis(zone: ZoneId): Long? = taken?.let {
        (takenOffset?.let { o -> it.atOffset(o).toInstant() } ?: it.atZone(zone).toInstant()).toEpochMilli()
    }

    companion object {
        val EMPTY = MediaMeta()
        private val ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    }
}

/**
 * Reads [MediaMeta] from JPEG, HEIF (HEIC/AVIF), DNG, PNG, WebP, GIF and BMP headers, and from
 * MP4, MOV and 3GP movie headers, without decoding pixels. Pure JVM so tests run it on real bytes,
 * and it reads only the blocks it needs (usually the first 64 KB; a movie whose `moov` follows
 * its media data costs one more), which matters when every open goes through SAF.
 */
object MediaMetaReader {

    /**
     * [open] returns the file from a byte offset. Throws [IOException] if the file cannot be
     * read (possibly transient); a file it can read but not understand gives [MediaMeta.EMPTY].
     */
    @Throws(IOException::class)
    fun read(size: Long, open: (offset: Long) -> InputStream): MediaMeta {
        val src = BlockReader(size, open)
        return orNull { parse(src) } ?: MediaMeta.EMPTY
    }

    /** Runs [block], treating a malformed or truncated structure as absent. */
    private inline fun <T> orNull(block: () -> T): T? = try {
        block()
    } catch (e: RuntimeException) {
        null
    }

    private fun parse(s: BlockReader): MediaMeta = when {
        s.size < 12 -> MediaMeta.EMPTY
        s.u16be(0) == 0xFFD8 -> jpeg(s)
        s.u32be(0) == 0x49492A00L || s.u32be(0) == 0x4D4D002AL -> tiffFile(s)
        s.u32be(4) == FTYP -> isoBmff(s)
        s.u32be(0) == 0x89504E47L -> png(s)
        s.u32be(0) == RIFF && s.u32be(8) == WEBP -> webp(s)
        s.u32be(0) == 0x47494638L -> sized(s.u16le(6), s.u16le(8)) // GIF8
        s.u16be(0) == 0x424D -> sized(s.i32le(18), Math.abs(s.i32le(22))) // BM
        else -> MediaMeta.EMPTY
    }

    // ---- JPEG: walk markers up to the first SOF; EXIF's APP1 comes before it. ----

    private fun jpeg(s: BlockReader): MediaMeta {
        var pos = 2L
        var exif: Tiff? = null
        repeat(MAX_SEGMENTS) {
            if (pos + 4 > s.size) return withTiff(exif, null, null)
            if (s.u8(pos) != 0xFF) return withTiff(exif, null, null)
            val marker = s.u8(pos + 1)
            if (marker == 0xFF) { pos++; return@repeat } // fill byte
            if (marker == 0x01 || marker in 0xD0..0xD7) { pos += 2; return@repeat }
            if (marker == 0xDA || marker == 0xD9) return withTiff(exif, null, null) // image data, no SOF seen
            val len = s.u16be(pos + 2)
            if (len < 2) return withTiff(exif, null, null)
            val body = pos + 4
            if (marker == 0xE1 && exif == null && len >= 14 && s.u32be(body) == 0x45786966L && s.u16be(body + 4) == 0) {
                exif = orNull { Tiff.at(s, body + 6) }
            }
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                return withTiff(exif, s.u16be(body + 3), s.u16be(body + 1))
            }
            pos += 2 + len
        }
        return withTiff(exif, null, null)
    }

    // ---- TIFF-based raw (DNG): IFD0 is usually a preview; the raw IFD has NewSubfileType 0. ----

    private fun tiffFile(s: BlockReader): MediaMeta {
        val tiff = Tiff.at(s, 0)
        val raw = (listOf(tiff.ifd0) + tiff.subIfds()).firstOrNull { (orNull { it.int(TAG_NEW_SUBFILE_TYPE) } ?: 0) == 0 } ?: tiff.ifd0
        val crop = raw.ints(TAG_DEFAULT_CROP_SIZE)
        val w = crop?.getOrNull(0) ?: raw.int(TAG_IMAGE_WIDTH)
        val h = crop?.getOrNull(1) ?: raw.int(TAG_IMAGE_LENGTH)
        return withTiff(tiff, w, h)
    }

    /** A movie when the top level has a `moov`, otherwise a HEIF image. */
    private fun isoBmff(s: BlockReader): MediaMeta {
        val top = boxes(s, 0, s.size)
        return top.firstOrNull { it.type == MOOV }?.let { movie(s, it) } ?: heif(s, top)
    }

    // ---- MP4 / MOV / 3GP: time and length from mvhd, size from the first video track's tkhd. ----

    /**
     * Walks `moov` by box sizes alone: recorders often write it after gigabytes of `mdat`, and
     * its sample tables (`stbl`) run to megabytes. Neither is read.
     */
    private fun movie(s: BlockReader, moov: Box): MediaMeta {
        val children = boxes(s, moov.body, moov.end)
        val header = children.firstOrNull { it.type == MVHD }?.let { orNull { movieHeader(s, it) } } ?: MediaMeta.EMPTY
        val size = orNull { children.filter { it.type == TRAK }.firstNotNullOfOrNull { videoSize(s, it) } }
        return header.copy(width = size?.first.positive(), height = size?.second.positive())
    }

    /** Creation time and length. mvhd counts seconds from 1904 in UTC; 0 (never set) and anything up to 1970 mean unknown. */
    private fun movieHeader(s: BlockReader, mvhd: Box): MediaMeta {
        val v1 = s.u8(mvhd.body) == 1
        val created = if (v1) s.u64be(mvhd.body + 4) else s.u32be(mvhd.body + 4)
        val timescale = s.u32be(mvhd.body + if (v1) 20 else 12)
        val duration = if (v1) s.u64be(mvhd.body + 24) else s.u32be(mvhd.body + 16).takeIf { it != 0xFFFFFFFFL } ?: 0
        val since1970 = created - SECONDS_1904_TO_1970
        val taken = if (since1970 > 0) orNull { LocalDateTime.ofEpochSecond(since1970, 0, ZoneOffset.UTC) } else null
        return MediaMeta(
            taken = taken,
            takenOffset = taken?.let { ZoneOffset.UTC },
            // 0 when unknown, as in a fragmented MP4, whose length lives in its fragments.
            durationMs = if (duration > 0 && timescale > 0) duration / timescale * 1000 + duration % timescale * 1000 / timescale else null,
        )
    }

    /**
     * The displayed size of [trak] if its handler is `vide`: the tkhd's 16.16 width and height,
     * swapped when its matrix turns the picture a quarter (phones record portrait video that way).
     */
    private fun videoSize(s: BlockReader, trak: Box): Pair<Int, Int>? {
        val children = boxes(s, trak.body, trak.end)
        val mdia = children.firstOrNull { it.type == MDIA } ?: return null
        val hdlr = boxes(s, mdia.body, mdia.end).firstOrNull { it.type == HDLR } ?: return null
        if (s.u32be(hdlr.body + 8) != VIDE) return null
        val tkhd = children.firstOrNull { it.type == TKHD } ?: return null
        val matrix = tkhd.body + if (s.u8(tkhd.body) == 1) 52 else 40
        val a = s.u32be(matrix).toInt()
        val b = s.u32be(matrix + 4).toInt()
        val w = (s.u32be(matrix + 36) shr 16).toInt()
        val h = (s.u32be(matrix + 40) shr 16).toInt()
        return if (Math.abs(b) > Math.abs(a)) h to w else w to h
    }

    // ---- HEIF / AVIF: dimensions from the primary item's ispe + irot, EXIF from the Exif item. ----

    private fun heif(s: BlockReader, top: Sequence<Box>): MediaMeta {
        val meta = top.firstOrNull { it.type == META } ?: return MediaMeta.EMPTY
        val children = boxes(s, meta.body + 4, meta.end) // meta is a FullBox
        var primary = -1L
        val types = HashMap<Long, Long>()
        val locations = HashMap<Long, LongArray>() // item -> [offset, length]
        val properties = ArrayList<Box>()
        val associations = HashMap<Long, List<Int>>()
        for (b in children) when (b.type) {
            PITM -> primary = if (s.u8(b.body) == 0) s.u16be(b.body + 4).toLong() else s.u32be(b.body + 4)
            IINF -> {
                val v = s.u8(b.body)
                val first = b.body + 4 + if (v == 0) 2 else 4
                for (infe in boxes(s, first, b.end)) {
                    if (infe.type != INFE) continue
                    val iv = s.u8(infe.body)
                    if (iv < 2) continue
                    val id = if (iv == 2) s.u16be(infe.body + 4).toLong() else s.u32be(infe.body + 4)
                    types[id] = s.u32be(infe.body + 4 + (if (iv == 2) 2 else 4) + 2)
                }
            }
            ILOC -> readIloc(s, b, locations)
            IPRP -> for (p in boxes(s, b.body, b.end)) when (p.type) {
                IPCO -> properties += boxes(s, p.body, p.end)
                IPMA -> readIpma(s, p, associations)
            }
        }
        var w: Int? = null
        var h: Int? = null
        var quarterTurns = 0
        for (index in associations[primary].orEmpty()) {
            val p = properties.getOrNull(index - 1) ?: continue
            when (p.type) {
                ISPE -> { w = s.u32be(p.body + 4).toInt(); h = s.u32be(p.body + 8).toInt() }
                IROT -> quarterTurns = s.u8(p.body) and 3
            }
        }
        if (quarterTurns % 2 == 1) { val t = w; w = h; h = t }

        val exifItem = types.entries.firstOrNull { it.value == EXIF }?.key
        val tiff = exifItem?.let { locations[it] }?.let { (offset, length) ->
            if (length < 8) null else orNull { Tiff.at(s, offset + 4 + s.u32be(offset)) }
        }
        // HEIF rotates with irot; its EXIF Orientation is informational, so it is not applied again.
        return MediaMeta(
            taken = orNull { tiff?.taken() },
            takenOffset = orNull { tiff?.offset() },
            width = w.positive(),
            height = h.positive(),
        )
    }

    private fun readIloc(s: BlockReader, b: Box, out: MutableMap<Long, LongArray>) {
        val v = s.u8(b.body)
        var p = b.body + 4
        val sizes = s.u16be(p); p += 2
        val offsetSize = sizes shr 12
        val lengthSize = (sizes shr 8) and 0xF
        val baseSize = (sizes shr 4) and 0xF
        val indexSize = if (v == 1 || v == 2) sizes and 0xF else 0
        val count = if (v < 2) s.u16be(p).toLong().also { p += 2 } else s.u32be(p).also { p += 4 }
        for (i in 0 until minOf(count, 10_000)) {
            val id = if (v < 2) s.u16be(p).toLong().also { p += 2 } else s.u32be(p).also { p += 4 }
            val method = if (v == 1 || v == 2) (s.u16be(p) and 0xF).also { p += 2 } else 0
            p += 2 // data_reference_index
            val base = s.uint(p, baseSize); p += baseSize
            val extents = s.u16be(p); p += 2
            for (e in 0 until extents) {
                p += indexSize
                val off = s.uint(p, offsetSize); p += offsetSize
                val len = s.uint(p, lengthSize); p += lengthSize
                // Only single-extent items stored in the file itself (method 0) are read.
                if (e == 0 && extents == 1 && method == 0) out[id] = longArrayOf(base + off, len)
            }
        }
    }

    private fun readIpma(s: BlockReader, b: Box, out: MutableMap<Long, List<Int>>) {
        val v = s.u8(b.body)
        val wide = s.u8(b.body + 3) and 1 == 1
        var p = b.body + 4
        val count = s.u32be(p); p += 4
        for (i in 0 until minOf(count, 10_000)) {
            val id = if (v < 1) s.u16be(p).toLong().also { p += 2 } else s.u32be(p).also { p += 4 }
            val n = s.u8(p); p++
            out[id] = List(n) {
                if (wide) (s.u16be(p) and 0x7FFF).also { p += 2 } else (s.u8(p) and 0x7F).also { p++ }
            }
        }
    }

    private class Box(val type: Long, val body: Long, val end: Long)

    /**
     * The boxes from [start] to [end], read lazily: each header is read only when the caller gets
     * that far, so stopping at the box it wants never touches the blocks past it.
     */
    private fun boxes(s: BlockReader, start: Long, end: Long): Sequence<Box> = sequence {
        var p = start
        var count = 0
        while (p + 8 <= end && count++ < MAX_BOXES) {
            var size = s.u32be(p)
            val type = s.u32be(p + 4)
            var header = 8L
            if (size == 1L) { size = s.u64be(p + 8); header = 16 }
            if (size == 0L) size = end - p
            if (size < header || size > end - p) break
            yield(Box(type, p + header, p + size))
            p += size
        }
    }

    // ---- PNG: IHDR, plus an eXIf chunk if it comes before the image data. ----

    private fun png(s: BlockReader): MediaMeta {
        val w = s.u32be(16).toInt()
        val h = s.u32be(20).toInt()
        var p = 8L
        repeat(MAX_SEGMENTS) {
            if (p + 8 > s.size) return withTiff(null, w, h)
            val len = s.u32be(p)
            when (s.u32be(p + 4)) {
                EXIF_PNG -> return withTiff(orNull { Tiff.at(s, p + 8) }, w, h)
                IDAT, IEND -> return withTiff(null, w, h)
            }
            p += 12 + len
        }
        return withTiff(null, w, h)
    }

    // ---- WebP: canvas size from VP8X / VP8 / VP8L, EXIF from its chunk. ----

    private fun webp(s: BlockReader): MediaMeta {
        var w: Int? = null
        var h: Int? = null
        var exif: Tiff? = null
        var p = 12L
        val end = minOf(s.size, 8 + s.u32le(4))
        repeat(MAX_SEGMENTS) {
            if (p + 8 > end) return withTiff(exif, w, h)
            val len = s.u32le(p + 4)
            val body = p + 8
            when (s.u32be(p)) {
                VP8X -> { w = s.u24le(body + 4) + 1; h = s.u24le(body + 7) + 1 }
                VP8 -> if (w == null) { w = s.u16le(body + 6) and 0x3FFF; h = s.u16le(body + 8) and 0x3FFF }
                VP8L -> if (w == null) {
                    val bits = s.u32le(body + 1)
                    w = (bits and 0x3FFF).toInt() + 1; h = ((bits shr 14) and 0x3FFF).toInt() + 1
                }
                EXIF_WEBP -> {
                    // Some writers keep JPEG's "Exif\0\0" prefix.
                    val start = if (s.u32be(body) == 0x45786966L) body + 6 else body
                    exif = orNull { Tiff.at(s, start) }
                }
            }
            p = body + len + (len and 1)
        }
        return withTiff(exif, w, h)
    }

    // ---- shared ----

    private fun sized(w: Int, h: Int) = MediaMeta(width = w.positive(), height = h.positive())

    /** Combines pixel dimensions with what the EXIF says, swapping them for orientations 5–8. */
    private fun withTiff(tiff: Tiff?, w: Int?, h: Int?): MediaMeta {
        val turned = (orNull { tiff?.ifd0?.int(TAG_ORIENTATION) } ?: 1) in 5..8
        return MediaMeta(
            taken = orNull { tiff?.taken() },
            takenOffset = orNull { tiff?.offset() },
            width = (if (turned) h else w).positive(),
            height = (if (turned) w else h).positive(),
        )
    }

    private fun Int?.positive() = this?.takeIf { it > 0 }

    /** A TIFF structure (EXIF block or DNG file) starting at [base]. Offsets inside are relative to it. */
    private class Tiff(val s: BlockReader, val base: Long, val little: Boolean) {
        val ifd0 = Ifd(this, base + u32(base + 4))

        fun u16(p: Long) = if (little) s.u16le(p) else s.u16be(p)
        fun u32(p: Long) = if (little) s.u32le(p) else s.u32be(p)

        private val exifIfd: Ifd? by lazy { ifd0.int(TAG_EXIF_IFD)?.let { Ifd(this, base + it) } }

        fun subIfds(): List<Ifd> = ifd0.ints(TAG_SUB_IFDS).orEmpty().take(8).map { Ifd(this, base + it) }

        fun taken(): LocalDateTime? = exifIfd?.ascii(TAG_DATE_TIME_ORIGINAL)?.let { parseExifTime(it) }

        fun offset(): ZoneOffset? = exifIfd?.ascii(TAG_OFFSET_TIME_ORIGINAL)?.let {
            try { ZoneOffset.of(it.trim()) } catch (e: java.time.DateTimeException) { null }
        }

        companion object {
            fun at(s: BlockReader, base: Long): Tiff = when (s.u16be(base)) {
                0x4949 -> Tiff(s, base, little = true)
                0x4D4D -> Tiff(s, base, little = false)
                else -> throw Malformed()
            }
        }
    }

    private class Ifd(val t: Tiff, val start: Long) {
        private val count = t.u16(start).coerceAtMost(1000)

        /** Returns the entry position for [tag], or -1. */
        private fun find(tag: Int): Long {
            for (i in 0 until count) {
                val p = start + 2 + i * 12L
                if (t.u16(p) == tag) return p
            }
            return -1
        }

        fun int(tag: Int): Int? = ints(tag)?.firstOrNull()

        /** SHORT, LONG and RATIONAL (rounded) values; up to 16. */
        fun ints(tag: Int): List<Int>? {
            val p = find(tag).takeIf { it >= 0 } ?: return null
            val type = t.u16(p + 2)
            val n = t.u32(p + 4).coerceAtMost(16).toInt()
            val unit = when (type) { 3 -> 2; 4, 9, 13 -> 4; 5 -> 8; else -> return null }
            val data = if (unit * n <= 4) p + 8 else t.base + t.u32(p + 8)
            return List(n) { i ->
                val q = data + i * unit
                when (type) {
                    3 -> t.u16(q)
                    5 -> { val d = t.u32(q + 4); if (d == 0L) 0 else (t.u32(q) / d).toInt() }
                    else -> t.u32(q).toInt()
                }
            }
        }

        fun ascii(tag: Int): String? {
            val p = find(tag).takeIf { it >= 0 } ?: return null
            if (t.u16(p + 2) != 2) return null
            val n = t.u32(p + 4).coerceAtMost(64).toInt()
            val data = if (n <= 4) p + 8 else t.base + t.u32(p + 8)
            val bytes = t.s.bytes(data, n)
            val len = bytes.indexOf(0).let { if (it < 0) n else it }
            return String(bytes, 0, len, Charsets.US_ASCII)
        }
    }

    private val EXIF_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

    /** `2024:03:05 14:22:10`; blanks and `0000:00:00 00:00:00` mean unknown. */
    internal fun parseExifTime(s: String): LocalDateTime? = try {
        LocalDateTime.parse(s.trim().take(19), EXIF_TIME)
    } catch (e: DateTimeParseException) {
        null
    }

    private const val SECONDS_1904_TO_1970 = 2_082_844_800L
    private const val MAX_SEGMENTS = 512
    private const val MAX_BOXES = 4096

    private const val TAG_NEW_SUBFILE_TYPE = 0x00FE
    private const val TAG_IMAGE_WIDTH = 0x0100
    private const val TAG_IMAGE_LENGTH = 0x0101
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_SUB_IFDS = 0x014A
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_DATE_TIME_ORIGINAL = 0x9003
    private const val TAG_OFFSET_TIME_ORIGINAL = 0x9011
    private const val TAG_DEFAULT_CROP_SIZE = 0xC620

    private fun fourCC(s: String) = s.fold(0L) { acc, c -> (acc shl 8) or c.code.toLong() }
    private val FTYP = fourCC("ftyp")
    private val MOOV = fourCC("moov")
    private val MVHD = fourCC("mvhd")
    private val TRAK = fourCC("trak")
    private val TKHD = fourCC("tkhd")
    private val MDIA = fourCC("mdia")
    private val HDLR = fourCC("hdlr")
    private val VIDE = fourCC("vide")
    private val META = fourCC("meta")
    private val PITM = fourCC("pitm")
    private val IINF = fourCC("iinf")
    private val INFE = fourCC("infe")
    private val ILOC = fourCC("iloc")
    private val IPRP = fourCC("iprp")
    private val IPCO = fourCC("ipco")
    private val IPMA = fourCC("ipma")
    private val ISPE = fourCC("ispe")
    private val IROT = fourCC("irot")
    private val EXIF = fourCC("Exif")
    private val EXIF_PNG = fourCC("eXIf")
    private val EXIF_WEBP = fourCC("EXIF")
    private val IDAT = fourCC("IDAT")
    private val IEND = fourCC("IEND")
    private val RIFF = fourCC("RIFF")
    private val WEBP = fourCC("WEBP")
    private val VP8X = fourCC("VP8X")
    private val VP8 = fourCC("VP8 ")
    private val VP8L = fourCC("VP8L")
}

/** The file says something impossible (an offset past its end, a bad byte order mark). */
internal class Malformed : RuntimeException()

/**
 * Random access over [open] in 64 KB blocks, each opened at most once. The first block is read
 * eagerly; a header that points further away (a HEIC's Exif item in `mdat`, a movie's `moov`
 * after its `mdat`) costs one more open.
 */
internal class BlockReader(val size: Long, private val open: (Long) -> InputStream) {
    private val blocks = HashMap<Long, ByteArray>()
    var opens = 0
        private set

    private fun block(index: Long): ByteArray = blocks.getOrPut(index) {
        if (blocks.size >= MAX_BLOCKS) throw Malformed()
        val start = index * BLOCK
        val len = minOf(BLOCK.toLong(), size - start).toInt()
        opens++
        val buf = ByteArray(len)
        open(start).use { input ->
            var n = 0
            while (n < len) {
                val r = input.read(buf, n, len - n)
                if (r < 0) break
                n += r
            }
            if (n < len) return@getOrPut buf.copyOf(n)
        }
        buf
    }

    fun u8(p: Long): Int {
        if (p < 0 || p >= size) throw Malformed()
        val b = block(p / BLOCK)
        val i = (p % BLOCK).toInt()
        if (i >= b.size) throw Malformed()
        return b[i].toInt() and 0xFF
    }

    fun bytes(p: Long, n: Int) = ByteArray(n) { u8(p + it).toByte() }
    fun u16be(p: Long) = (u8(p) shl 8) or u8(p + 1)
    fun u16le(p: Long) = u8(p) or (u8(p + 1) shl 8)
    fun u24le(p: Long) = u8(p) or (u8(p + 1) shl 8) or (u8(p + 2) shl 16)
    fun u32be(p: Long) = (u16be(p).toLong() shl 16) or u16be(p + 2).toLong()
    fun u32le(p: Long) = u16le(p).toLong() or (u16le(p + 2).toLong() shl 16)
    fun i32le(p: Long) = u32le(p).toInt()
    fun u64be(p: Long) = (u32be(p) shl 32) or u32be(p + 4)

    /** Big-endian unsigned of 0, 4 or 8 bytes (ISO BMFF field sizes). */
    fun uint(p: Long, bytes: Int): Long = when (bytes) {
        0 -> 0
        4 -> u32be(p)
        8 -> u64be(p)
        else -> throw Malformed()
    }

    companion object {
        const val BLOCK = 64 * 1024
        /** A header needing more than this many blocks is not one we understand. */
        const val MAX_BLOCKS = 8
    }
}
