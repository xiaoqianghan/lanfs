package com.lanfs.thumb

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import com.lanfs.meta.MediaKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Makes a JPEG of a picture, never larger than it is.
 *
 * Images: decodes with BitmapFactory (subsampled, so a 50 MP photo never loads at full
 * size) and applies the EXIF orientation. HEIC/HEIF/AVIF depend on the device's decoders
 * (HEIF needs Android 9+).
 *
 * Videos: MediaMetadataRetriever decodes the sync frame nearest 1 s (10% in, for clips
 * under 10 s), already turned by the track's rotation, so it is not rotated again here.
 */
class BitmapThumbnailer : ThumbnailGenerator {

    override fun generate(source: MediaSource, maxEdge: Int, quality: Int): ByteArray? {
        val bitmap = when (source.kind) {
            MediaKind.IMAGE -> image(source, maxEdge)
            MediaKind.VIDEO -> videoFrame(source, maxEdge)
        } ?: return null
        return ByteArrayOutputStream(32 * 1024).use { bos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            bitmap.recycle()
            bos.toByteArray()
        }
    }

    private fun image(source: MediaSource, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        source.open(0).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = source.open(0).use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

        val orientation = try {
            source.open(0).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val scale = minOf(1f, maxEdge.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = orientationMatrix(orientation).apply { preScale(scale, scale) }
        val out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (out !== decoded) decoded.recycle()
        return out
    }

    /** Null if the video cannot be decoded. Throws the read error if reading the file failed, so it is tried again. */
    private fun videoFrame(source: MediaSource, maxEdge: Int): Bitmap? {
        val data = StreamDataSource(source)
        val retriever = MediaMetadataRetriever()
        try {
            val frame = try {
                retriever.setDataSource(data)
                fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
                val length = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val atUs = if (length > 0) minOf(1_000_000, length * 100) else 1_000_000
                val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                if (Build.VERSION.SDK_INT >= 27) {
                    val longEdge = maxOf(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                    val edge = if (longEdge in 1 until maxEdge) longEdge.toInt() else maxEdge
                    retriever.getScaledFrameAtTime(atUs, option, edge, edge)
                } else {
                    retriever.getFrameAtTime(atUs, option)?.let { fit(it, maxEdge) }
                }
            } catch (e: RuntimeException) {
                null // setDataSource rejects files it cannot decode with IllegalArgumentException.
            }
            // The retriever reports a failed read as a file it cannot decode.
            if (frame == null) data.readError?.let { throw it }
            return frame
        } finally {
            try {
                retriever.release()
            } finally {
                data.close()
            }
        }
    }

    companion object {
        /** Largest power of two that keeps the decoded image at least [maxEdge] on its long side. */
        fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
            var sample = 1
            val longEdge = maxOf(width, height)
            while (longEdge / (sample * 2) >= maxEdge) sample *= 2
            return sample
        }

        fun orientationMatrix(orientation: Int) = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
        }

        /** Scales [bitmap] down to [maxEdge] on its long side; a smaller one is returned as is. */
        private fun fit(bitmap: Bitmap, maxEdge: Int): Bitmap {
            val scale = maxEdge.toFloat() / maxOf(bitmap.width, bitmap.height)
            if (scale >= 1f) return bitmap
            val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, w, h, true).also { if (it !== bitmap) bitmap.recycle() }
        }
    }
}

/**
 * Feeds MediaMetadataRetriever from a [MediaSource] through one open stream. Reads that move
 * forward a little skip along it; going back or far ahead reopens, since each open through SAF
 * is a call to the provider. [readError] keeps the last failed read, which the retriever itself
 * only reports as a file it cannot decode.
 */
private class StreamDataSource(private val source: MediaSource) : MediaDataSource() {
    private var input: InputStream? = null
    /** Offset of the next byte [input] returns. */
    private var position = 0L

    var readError: IOException? = null
        private set

    override fun getSize(): Long = source.size

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= source.size) return -1
        if (size == 0) return 0
        try {
            val n = streamAt(position).read(buffer, offset, minOf(size.toLong(), source.size - position).toInt())
            if (n > 0) this.position += n
            return n
        } catch (e: IOException) {
            readError = e
            throw e
        }
    }

    private fun streamAt(target: Long): InputStream {
        val current = input
        if (current != null && target >= position && target - position <= FAR && skip(current, target - position)) {
            position = target
            return current
        }
        current?.close()
        return source.open(target).also { input = it; position = target }
    }

    /** Skips [n] bytes, or returns false if the stream will not. */
    private fun skip(stream: InputStream, n: Long): Boolean {
        var left = n
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped <= 0) return false
            left -= skipped
        }
        return true
    }

    @Synchronized
    override fun close() {
        input?.close()
        input = null
    }

    private companion object {
        /** Further ahead than this, reopening beats skipping a stream that cannot seek. */
        const val FAR = 1L shl 20
    }
}
