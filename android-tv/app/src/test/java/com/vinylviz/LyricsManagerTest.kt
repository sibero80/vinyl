package com.vinylviz

import com.vinylviz.sendspin.SendspinMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsManagerTest {

    @Test
    fun parseLrcSupportsCentisMillisAndMultiTimestamps() {
        val raw = """
            [ar:Pink Floyd]
            [ti:Money]
            [00:12.34]Money, get away
            [00:15.500][01:02.10]Get a good job with more pay and you're okay
            [00:20.00]
        """.trimIndent()

        val parsed = LyricsManager.parseLrc(raw)
        assertEquals(4, parsed.size)
        assertEquals(12_340L, parsed[0].timeMs)
        assertEquals("Money, get away", parsed[0].text)
        assertEquals(15_500L, parsed[1].timeMs)
        assertEquals("Get a good job with more pay and you're okay", parsed[1].text)
        assertEquals(20_000L, parsed[2].timeMs)
        assertEquals("", parsed[2].text)
        assertEquals(62_100L, parsed[3].timeMs)
        assertEquals("Get a good job with more pay and you're okay", parsed[3].text)
    }

    @Test
    fun findActiveIndexTracksPlaybackProgress() {
        val lines = listOf(
            LyricLine(5_000L, "Line 1"),
            LyricLine(10_000L, "Line 2"),
            LyricLine(18_500L, "Line 3"),
        )
        assertEquals(-1, LyricsManager.findActiveIndex(lines, 1_000L))
        assertEquals(0, LyricsManager.findActiveIndex(lines, 4_950L))
        assertEquals(1, LyricsManager.findActiveIndex(lines, 12_000L))
        assertEquals(2, LyricsManager.findActiveIndex(lines, 25_000L))
    }

    @Test
    fun sendspinMetadataInterpolatesProgressAndRespectsPause() {
        val playing = SendspinMetadata(
            title = "Test",
            durationMs = 120_000L,
            progressMs = 10_000L,
            playbackSpeed = 1000,
            progressTimestampLocalUs = 1_000_000L,
        )
        assertEquals(15_000L, playing.currentProgressMs(6_000_000L))
        assertEquals(120_000L, playing.currentProgressMs(200_000_000L))

        val paused = playing.copy(playbackSpeed = 0)
        assertEquals(10_000L, paused.currentProgressMs(50_000_000L))
        assertTrue(LyricsManager.makeTrackKey(" Money ", " Pink Floyd ") == "pink floyd|money")
    }
}
