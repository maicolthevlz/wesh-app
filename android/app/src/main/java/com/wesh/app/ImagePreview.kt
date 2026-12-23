package com.wesh.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Turns a received photo into a JPEG that fits [edge] pixels on its longer side, upright, for showing
 * it inside the chat. Decoding is subsampled so a 25 MB photo never sits whole in memory.
 */
internal object ImagePreview {
    fun jpeg(source: File, edge: Int, quality: Int = 82): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
        val decoded = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val scale = minOf(1f, edge.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(rotation(source))
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (upright !== decoded) decoded.recycle()
        return ByteArrayOutputStream().use { out ->
            upright.compress(Bitmap.CompressFormat.JPEG, quality, out)
            upright.recycle()
            out.toByteArray()
        }
    }

    /** A frame one second into a video (or its first), sized like a photo preview, and its length in ms. */
    fun videoFrame(source: File, edge: Int): Pair<ByteArray, Long>? {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(source.absolutePath)
            val length = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = retriever.getFrameAtTime(minOf(1_000_000L, length * 500L), android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val scale = minOf(1f, edge.toFloat() / maxOf(frame.width, frame.height))
            val sized = if (scale < 1f) Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== frame) frame.recycle() } else frame
            return ByteArrayOutputStream().use { out ->
                sized.compress(Bitmap.CompressFormat.JPEG, 80, out)
                sized.recycle()
                out.toByteArray() to length
            }
        } catch (_: RuntimeException) {
            return null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun rotation(source: File): Float = runCatching {
        when (ExifInterface(source.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)
}
