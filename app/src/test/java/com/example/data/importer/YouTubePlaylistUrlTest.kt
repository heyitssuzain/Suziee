package com.example.data.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubePlaylistUrlTest {

    private val playlistId = "PLabc123DEF456ghi789jkl"

    @Test
    fun `music youtube playlist link is accepted`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull(
                "https://music.youtube.com/playlist?list=$playlistId"
            )
        )
    }

    @Test
    fun `www and bare youtube playlist links are accepted`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull("https://www.youtube.com/playlist?list=$playlistId")
        )
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull("https://youtube.com/playlist?list=$playlistId")
        )
    }

    @Test
    fun `share tracking parameters are ignored`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull(
                "https://music.youtube.com/playlist?list=$playlistId&si=AbCdEf123"
            )
        )
    }

    @Test
    fun `watch link with a playlist prefers the playlist`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull(
                "https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=$playlistId"
            )
        )
    }

    @Test
    fun `short share link with a playlist is accepted`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull("https://youtu.be/dQw4w9WgXcQ?list=$playlistId")
        )
    }

    @Test
    fun `a bare playlist id is accepted`() {
        assertEquals(playlistId, YouTubePlaylistUrl.playlistIdOrNull(playlistId))
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals(
            playlistId,
            YouTubePlaylistUrl.playlistIdOrNull("  $playlistId  ")
        )
    }

    @Test
    fun `a single video without a playlist is rejected`() {
        assertNull(
            YouTubePlaylistUrl.playlistIdOrNull("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertNull(YouTubePlaylistUrl.playlistIdOrNull("https://youtu.be/dQw4w9WgXcQ"))
        // A bare 11-character video id is not a playlist id.
        assertNull(YouTubePlaylistUrl.playlistIdOrNull("dQw4w9WgXcQ"))
    }

    @Test
    fun `other services and garbage are rejected`() {
        assertNull(
            YouTubePlaylistUrl.playlistIdOrNull(
                "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"
            )
        )
        assertNull(YouTubePlaylistUrl.playlistIdOrNull("https://example.com/playlist?list=$playlistId"))
        assertNull(YouTubePlaylistUrl.playlistIdOrNull("not a link"))
        assertNull(YouTubePlaylistUrl.playlistIdOrNull(""))
    }

    @Test
    fun `isYouTubePlaylist mirrors the parser`() {
        assertTrue(
            YouTubePlaylistUrl.isYouTubePlaylist(
                "https://music.youtube.com/playlist?list=$playlistId"
            )
        )
        assertFalse(
            YouTubePlaylistUrl.isYouTubePlaylist("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
    }
}
