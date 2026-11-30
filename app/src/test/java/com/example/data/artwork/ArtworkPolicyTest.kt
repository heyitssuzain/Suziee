package com.example.data.artwork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkPolicyTest {

    @Test
    fun `tiny images are unusable`() {
        assertFalse(ArtworkPolicy.isUsable(ArtworkInfo(16, 16)))
        assertFalse(ArtworkPolicy.isUsable(ArtworkInfo(31, 500)))
        assertTrue(ArtworkPolicy.isUsable(ArtworkInfo(32, 32)))
        assertFalse(ArtworkPolicy.isUsable(null))
    }

    @Test
    fun `absurd dimensions and pixel counts are rejected`() {
        assertFalse(ArtworkPolicy.isUsable(ArtworkInfo(9000, 9000)))
        assertFalse(ArtworkPolicy.isUsable(ArtworkInfo(8000, 6000))) // 48 MP
        assertTrue(ArtworkPolicy.isUsable(ArtworkInfo(8000, 5000))) // exactly 40 MP
    }

    @Test
    fun `high resolution requires a large long and short side`() {
        assertTrue(ArtworkPolicy.isHighRes(ArtworkInfo(1024, 1024)))
        assertTrue(ArtworkPolicy.isHighRes(ArtworkInfo(512, 512)))
        assertFalse(ArtworkPolicy.isHighRes(ArtworkInfo(511, 511)))
        assertFalse(ArtworkPolicy.isHighRes(ArtworkInfo(1024, 200)))
    }

    @Test
    fun `youtube placeholder size is usable but not an upgrade`() {
        val placeholder = ArtworkInfo(120, 90)

        assertTrue(ArtworkPolicy.isUsable(placeholder))
        assertFalse(ArtworkPolicy.isAcceptableAsUpgrade(placeholder))
        assertTrue(ArtworkPolicy.isAcceptableAsUpgrade(ArtworkInfo(300, 300)))
    }

    @Test
    fun `replacement only happens for a genuinely larger usable image`() {
        val current = ArtworkInfo(512, 512)

        assertTrue(ArtworkPolicy.shouldReplace(null, ArtworkInfo(300, 300)))
        assertTrue(ArtworkPolicy.shouldReplace(current, ArtworkInfo(1024, 1024)))
        assertFalse(ArtworkPolicy.shouldReplace(current, ArtworkInfo(400, 400)))
        assertFalse(ArtworkPolicy.shouldReplace(current, ArtworkInfo(10, 10)))
        assertFalse(ArtworkPolicy.shouldReplace(current, null))
    }

    @Test
    fun `mime sniffing accepts real image magic bytes`() {
        assertEquals(
            "image/jpeg",
            ArtworkMime.sniff(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            )
        )
        assertEquals(
            "image/png",
            ArtworkMime.sniff(
                byteArrayOf(
                    0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
                    0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte()
                )
            )
        )
        assertEquals(
            "image/webp",
            ArtworkMime.sniff("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.US_ASCII))
        )
        assertEquals(
            "image/gif",
            ArtworkMime.sniff("GIF89a".toByteArray(Charsets.US_ASCII))
        )
    }

    @Test
    fun `html and json error bodies are rejected`() {
        assertNull(ArtworkMime.sniff("<html>Not found</html>".toByteArray()))
        assertNull(ArtworkMime.sniff("""{"error":"rate limited"}""".toByteArray()))
        assertNull(ArtworkMime.sniff(byteArrayOf()))
    }

    @Test
    fun `file extension follows the sniffed type`() {
        assertEquals("png", ArtworkMime.extensionFor("image/png"))
        assertEquals("webp", ArtworkMime.extensionFor("image/webp"))
        assertEquals("gif", ArtworkMime.extensionFor("image/gif"))
        assertEquals("jpg", ArtworkMime.extensionFor("image/jpeg"))
        assertEquals("jpg", ArtworkMime.extensionFor(null))
    }
}
