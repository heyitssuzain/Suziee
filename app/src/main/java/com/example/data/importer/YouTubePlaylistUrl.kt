package com.example.data.importer

import java.net.URLDecoder

/**
 * Pure parser for YouTube Music / YouTube playlist references.
 *
 * Accepted forms:
 *  - https://music.youtube.com/playlist?list=PLxxxxxxxx
 *  - https://www.youtube.com/playlist?list=PLxxxxxxxx
 *  - https://youtube.com/playlist?list=PLxxxxxxxx&si=...
 *  - https://music.youtube.com/watch?v=...&list=PLxxxxxxxx (playlist wins)
 *  - a bare playlist id: PLxxxxxxxx / OLAK5uy_... / RD... / UU...
 *
 * A bare *video* id is deliberately rejected: importing a single video is a different
 * action and silently creating a one-song playlist would be surprising.
 */
object YouTubePlaylistUrl {

    /** Playlist ids are 12+ URL-safe characters; this also accepts album/radio ids. */
    private val playlistIdPattern = Regex("""^[A-Za-z0-9_-]{12,}$""")

    private val listParam = Regex(
        """[?&]list=([^&?#]+)""",
        RegexOption.IGNORE_CASE
    )

    private val youTubeHost = Regex(
        """(^|\.)(music\.|m\.)?youtube\.com$|^youtu\.be$""",
        RegexOption.IGNORE_CASE
    )

    /** Returns the playlist id if [input] is a supported YouTube playlist reference. */
    fun playlistIdOrNull(input: String): String? {
        val raw = input.trim()
        if (raw.isBlank()) return null

        // Bare id (the user may paste just the id).
        if (!raw.contains("://") && !raw.contains('/') && playlistIdPattern.matches(raw)) {
            return raw
        }

        val host = runCatching { java.net.URI(raw).host }.getOrNull() ?: return null
        if (!youTubeHost.containsMatchIn(host)) return null

        val id = listParam.find(raw)?.groupValues?.getOrNull(1) ?: return null
        val decoded = runCatching { URLDecoder.decode(id, "UTF-8") }.getOrDefault(id)
        return decoded.takeIf { playlistIdPattern.matches(it) }
    }

    fun isYouTubePlaylist(input: String): Boolean = playlistIdOrNull(input) != null
}
