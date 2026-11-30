package com.example.data.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Produces the small, bounded JPEG carried in `MediaMetadata.artworkData`.
 *
 * The original file is never rewritten; this is a separate in-memory derivative for the
 * notification/lock screen/Android Auto. 512 px is sharp at those sizes and keeps the
 * binder transaction comfortably small.
 */
object ArtworkDownscaler {

    fun toJpegBytes(file: File, maxSize: Int = 512, quality: Int = 86): ByteArray? {
        if (!file.exists() || file.length() <= 0L) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSize) {
            sample *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            BitmapFactory.decodeFile(file.absolutePath, options)
        }.getOrNull() ?: return null

        return try {
            val longest = max(decoded.width, decoded.height)
            val scale = if (longest > maxSize) maxSize.toFloat() / longest else 1f
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).roundToInt().coerceAtLeast(1),
                    (decoded.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                decoded
            }

            try {
                ByteArrayOutputStream().use { out ->
                    if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                        out.toByteArray()
                    } else {
                        null
                    }
                }
            } finally {
                if (scaled !== decoded) scaled.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}
