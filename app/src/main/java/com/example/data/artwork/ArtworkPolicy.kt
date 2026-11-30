package com.example.data.artwork

/** Decoded image facts. Pure data so the policy can be tested without Android. */
data class ArtworkInfo(
    val width: Int,
    val height: Int,
    val mimeType: String? = null
) {
    val pixelCount: Long get() = width.toLong() * height.toLong()
    val maxDimension: Int get() = maxOf(width, height)
    val minDimension: Int get() = minOf(width, height)
}

/**
 * Acceptance rules for artwork bytes.
 *
 * 128x128 is a legitimate (if soft) source and is kept as a last resort, but it is never
 * called high-resolution and is not accepted while a larger known candidate can still be
 * tried. This is what stops a 120x90 YouTube placeholder from becoming the permanent cover.
 */
object ArtworkPolicy {
    const val MIN_DIMENSION = 32
    const val MAX_DIMENSION = 8192
    const val MAX_PIXELS = 40_000_000L
    const val MAX_BYTES = 8L * 1024 * 1024
    const val HIGH_RES_MIN_DIMENSION = 512
    const val HIGH_RES_MIN_SHORT_SIDE = 256
    const val UPGRADE_MIN_DIMENSION = 300

    fun isUsable(info: ArtworkInfo?): Boolean {
        if (info == null) return false
        if (info.width < MIN_DIMENSION || info.height < MIN_DIMENSION) return false
        if (info.maxDimension > MAX_DIMENSION) return false
        if (info.pixelCount > MAX_PIXELS) return false
        return true
    }

    fun isHighRes(info: ArtworkInfo?): Boolean =
        isUsable(info) &&
            info!!.maxDimension >= HIGH_RES_MIN_DIMENSION &&
            info.minDimension >= HIGH_RES_MIN_SHORT_SIDE

    /**
     * A 120x90 image is often YouTube's "missing maxres" placeholder. If another candidate
     * exists, skip it; if it is the only/last candidate, it is still better than nothing.
     */
    fun isAcceptableAsUpgrade(info: ArtworkInfo?): Boolean =
        isUsable(info) && info!!.maxDimension >= UPGRADE_MIN_DIMENSION

    fun shouldReplace(current: ArtworkInfo?, candidate: ArtworkInfo?): Boolean {
        if (!isUsable(candidate)) return false
        if (!isUsable(current)) return true
        return candidate!!.pixelCount > current!!.pixelCount
    }
}

/** Magic-byte sniffing. This keeps HTML error pages and JSON errors out of the image cache. */
object ArtworkMime {
    fun sniff(bytes: ByteArray): String? {
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 12 &&
            ascii(bytes, 0, 4) == "RIFF" &&
            ascii(bytes, 8, 4) == "WEBP"
        ) {
            return "image/webp"
        }
        if (bytes.size >= 6 && ascii(bytes, 0, 4) == "GIF8") {
            return "image/gif"
        }
        return null
    }

    fun extensionFor(mimeType: String?): String = when (mimeType) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpg"
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)
}
