package com.example.data.artwork

import java.net.URI
import java.util.Locale

/** One thumbnail candidate returned by YouTube/Google, with its advertised size if known. */
data class ArtworkThumbnail(
    val url: String,
    val width: Int = 0,
    val height: Int = 0
)

/**
 * Pure URL policy for artwork. No Android or network calls, so every rule here is unit
 * testable on the JVM.
 *
 * The important rule is *never invent a larger size*. YouTube's `maxresdefault.jpg` is a
 * genuine 1280x720 source; a Google image proxy URL can be asked for its original with
 * `=s0`; but replacing `w120-h120` with `w1024-h1024` may simply ask the CDN to upscale a
 * tiny source, which is exactly the blurry result this work removes.
 */
object ArtworkUrlResolver {

    private val youTubeVideoPath = Regex(
        """/(?:vi|vi_webp)/([A-Za-z0-9_-]{6,})/""",
        RegexOption.IGNORE_CASE
    )
    private val youTubeShortLink = Regex(
        """youtu\.be/([A-Za-z0-9_-]{6,})""",
        RegexOption.IGNORE_CASE
    )
    private val youTubeQueryId = Regex(
        """[?&]v=([A-Za-z0-9_-]{6,})""",
        RegexOption.IGNORE_CASE
    )

    /** Best-first candidates for a UI image request. */
    fun candidates(videoId: String, rawUrl: String?): List<String> {
        val raw = rawUrl?.trim().orEmpty()
        val out = LinkedHashSet<String>()

        if (raw.isNotBlank()) {
            when {
                isYouTubeThumbnail(raw) -> {
                    val id = extractYouTubeVideoId(raw) ?: videoId.takeIf { it.isNotBlank() }
                    if (id != null) addYouTubeCandidates(id, out) else out.add(raw)
                }
                isGoogleImage(raw) -> addGoogleImageCandidates(raw, out)
                else -> out.add(raw)
            }
        } else if (videoId.isNotBlank()) {
            addYouTubeCandidates(videoId, out)
        }

        return out.toList()
    }

    /** Highest genuine resolution first. Used by UI and prefetch. */
    fun bestUrl(videoId: String, rawUrl: String?): String =
        candidates(videoId, rawUrl).firstOrNull() ?: rawUrl?.trim().orEmpty()

    /**
     * MediaSession cannot retry a list of URLs. For YouTube this deliberately picks
     * `sddefault` (640x480, widely available) rather than `maxresdefault`, which 404s for
     * some uploads; for Google images the known-returned URL is already reliable.
     * Downloaded tracks bypass this and use their local high-resolution file.
     */
    fun mediaUrl(videoId: String, rawUrl: String?): String {
        val raw = rawUrl?.trim().orEmpty()
        if (isYouTubeThumbnail(raw) || (raw.isBlank() && videoId.isNotBlank())) {
            val id = extractYouTubeVideoId(raw) ?: videoId.takeIf { it.isNotBlank() }
            if (id != null) return "https://i.ytimg.com/vi/$id/sddefault.jpg"
        }
        return raw
    }

    fun isLikelyLowRes(url: String): Boolean {
        if (url.isBlank()) return true
        val lower = url.lowercase(Locale.US)
        if (lower.contains("hqdefault") || lower.contains("mqdefault")) return true
        if (Regex("""/default\.(jpg|jpeg|webp|png)""").containsMatchIn(lower)) return true
        return Regex("""[=w](?:60|90|120|180|226|240|320)(?:-|&|$)""")
            .containsMatchIn(lower) ||
            Regex("""[=s](?:60|90|120|180|226|240|320)(?:-|&|$)""")
                .containsMatchIn(lower)
    }

    /**
     * Chooses the largest advertised thumbnail. The old parser used `thumbnails[last]`;
     * YouTube does not guarantee the array is sorted, and Music sometimes appends a small
     * variant after the square cover.
     */
    fun chooseLargest(thumbnails: List<ArtworkThumbnail>): String? {
        val valid = thumbnails.filter { it.url.isNotBlank() }
        if (valid.isEmpty()) return null
        val sized = valid.filter { it.width > 0 && it.height > 0 }
        return if (sized.isNotEmpty()) {
            sized.maxByOrNull { it.width.toLong() * it.height.toLong() }?.url
        } else {
            valid.last().url
        }
    }

    fun extractYouTubeVideoId(url: String): String? {
        if (url.isBlank()) return null
        youTubeVideoPath.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        youTubeShortLink.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        youTubeQueryId.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    private fun isYouTubeThumbnail(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("ytimg.com") ||
            lower.contains("img.youtube.com") ||
            lower.contains("youtube.com/vi/") ||
            lower.contains("youtu.be/") ||
            (lower.contains("youtube.com") && lower.contains("/vi/"))
    }

    private fun isGoogleImage(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull() ?: return false
        return host.endsWith("googleusercontent.com", ignoreCase = true) ||
            host.endsWith("ggpht.com", ignoreCase = true)
    }

    private fun addYouTubeCandidates(id: String, out: LinkedHashSet<String>) {
        listOf("maxresdefault", "sddefault", "hqdefault", "mqdefault").forEach { name ->
            out.add("https://i.ytimg.com/vi/$id/$name.jpg")
        }
    }

    private fun addGoogleImageCandidates(raw: String, out: LinkedHashSet<String>) {
        // The size directive lives in the path (`.../abc=w544-h544-l90-rj`). `=s0` asks
        // for the original; the returned URL is the fallback if the original is unavailable.
        val original = runCatching {
            val uri = URI(raw)
            val path = uri.path
            if (path.isNullOrBlank() || !path.contains('=')) {
                null
            } else {
                val newPath = path.substringBeforeLast('=') + "=s0"
                URI(uri.scheme, uri.authority, newPath, uri.query, uri.fragment).toString()
            }
        }.getOrNull()

        if (!original.isNullOrBlank() && original != raw) out.add(original)
        out.add(raw)
    }
}
