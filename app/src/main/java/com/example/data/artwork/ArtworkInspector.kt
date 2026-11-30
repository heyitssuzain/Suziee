package com.example.data.artwork

import android.graphics.BitmapFactory

/**
 * Decodes only the bounds of an image. Nothing is allocated except the options object, so
 * this is safe to run on downloaded bytes before they become a permanent cover.
 */
object ArtworkInspector {

    fun inspect(bytes: ByteArray): ArtworkInfo? {
        if (bytes.size < 12) return null
        val mimeType = ArtworkMime.sniff(bytes) ?: return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return ArtworkInfo(
            width = options.outWidth,
            height = options.outHeight,
            mimeType = mimeType
        )
    }
}
