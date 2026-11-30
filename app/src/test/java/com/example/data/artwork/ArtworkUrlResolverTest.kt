package com.example.data.artwork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkUrlResolverTest {

    @Test
    fun `youtube candidates start at maxres and keep the real video id`() {
        val candidates = ArtworkUrlResolver.candidates(
            videoId = "ignored",
            rawUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        )

        assertEquals(
            listOf(
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/sddefault.jpg",
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"
            ),
            candidates
        )
    }

    @Test
    fun `missing raw url falls back to the video id`() {
        val best = ArtworkUrlResolver.bestUrl("abc123def45", null)

        assertEquals("https://i.ytimg.com/vi/abc123def45/maxresdefault.jpg", best)
    }

    @Test
    fun `google image asks for the original before the sized url`() {
        val candidates = ArtworkUrlResolver.candidates(
            videoId = "",
            rawUrl = "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"
        )

        assertEquals("https://lh3.googleusercontent.com/abc=s0", candidates.first())
        assertEquals("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj", candidates.last())
    }

    @Test
    fun `chooseLargest is not fooled by array order`() {
        val chosen = ArtworkUrlResolver.chooseLargest(
            listOf(
                ArtworkThumbnail("small", 120, 90),
                ArtworkThumbnail("big", 1024, 1024),
                ArtworkThumbnail("medium", 320, 180)
            )
        )

        assertEquals("big", chosen)
    }

    @Test
    fun `chooseLargest falls back to the last unsized entry`() {
        val chosen = ArtworkUrlResolver.chooseLargest(
            listOf(
                ArtworkThumbnail("first"),
                ArtworkThumbnail("last")
            )
        )

        assertEquals("last", chosen)
    }

    @Test
    fun `chooseLargest ignores blank urls`() {
        val chosen = ArtworkUrlResolver.chooseLargest(
            listOf(
                ArtworkThumbnail("", 1024, 1024),
                ArtworkThumbnail("real", 320, 320)
            )
        )

        assertEquals("real", chosen)
    }

    @Test
    fun `media url uses the widely available sddefault size`() {
        val url = ArtworkUrlResolver.mediaUrl(
            videoId = "dQw4w9WgXcQ",
            rawUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        )

        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/sddefault.jpg", url)
    }

    @Test
    fun `low resolution heuristics catch youtube placeholders`() {
        assertTrue(ArtworkUrlResolver.isLikelyLowRes("https://i.ytimg.com/vi/x/hqdefault.jpg"))
        assertTrue(ArtworkUrlResolver.isLikelyLowRes("https://i.ytimg.com/vi/x/default.jpg"))
        assertTrue(
            ArtworkUrlResolver.isLikelyLowRes(
                "https://lh3.googleusercontent.com/abc=w120-h120"
            )
        )
        assertFalse(ArtworkUrlResolver.isLikelyLowRes("https://i.ytimg.com/vi/x/sddefault.jpg"))
        assertFalse(
            ArtworkUrlResolver.isLikelyLowRes("https://lh3.googleusercontent.com/abc=s0")
        )
    }

    @Test
    fun `unknown hosts are passed through untouched`() {
        val raw = "https://cdn.example.com/cover.jpg"
        val candidates = ArtworkUrlResolver.candidates("", raw)

        assertEquals(listOf(raw), candidates)
        assertEquals(raw, ArtworkUrlResolver.mediaUrl("", raw))
    }

    @Test
    fun `video id extraction understands the common url shapes`() {
        assertEquals(
            "dQw4w9WgXcQ",
            ArtworkUrlResolver.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            ArtworkUrlResolver.extractYouTubeVideoId("https://youtu.be/dQw4w9WgXcQ")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            ArtworkUrlResolver.extractYouTubeVideoId(
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
            )
        )
    }
}
