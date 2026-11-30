package com.lanfs.thumb

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Decodes with BitmapFactory (subsampled, so a 50 MP photo never loads at full
 * size), applies the EXIF orientation, and encodes a JPEG.
 * HEIC/HEIF/AVIF depend on the device's decoders (HEIF needs Android 9+).
 */
class BitmapThumbnailer(private val quality: Int = 80) : ThumbnailGenerator {

    override fun generate(open: () -> InputStream, maxEdge: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = open().use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

        val orientation = try {
            open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val scale = minOf(1f, maxEdge.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = orientationMatrix(orientation).apply { preScale(scale, scale) }
        val out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (out !== decoded) decoded.recycle()

        return ByteArrayOutputStream(32 * 1024).use { bos ->
            out.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            out.recycle()
            bos.toByteArray()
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
    }
}
