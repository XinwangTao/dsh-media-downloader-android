package com.shortvideo.downloader

import com.shortvideo.downloader.download.ProgressText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Progress rendering must never print a number the transport did not supply.
 *
 * The defect: the yt-dlp path passed `Progress(bytes = pct * 100, total = 10_000)`
 * — both fabricated — so the notification read `45%  4.4 KB/9.8 KB` while the real
 * artifact could be 50 MB. The percentage happened to be right (`pct*100/10000` is
 * exactly `pct%`), which made it look healthy: a bar advancing smoothly under a
 * completely invented file size is harder to notice than a stuck bar.
 *
 * Same family as labelling a video-only rendition "Download Video": the interface
 * claiming something the artifact is not.
 */
class ProgressTextTest {

    // ---- the gate: percent-only must not grow byte figures ---------------

    @Test
    fun `percent without bytes renders the percentage alone`() {
        val text = ProgressText.render(
            progressBytes = 0,
            totalBytes = null,
            bytesPerSecond = 0,
            percent = 45,
        )
        assertEquals("45%", text)
        // The regression assertions: no size may be invented.
        assertFalse("no KB may appear: $text", text.contains("KB"))
        assertFalse("no MB may appear: $text", text.contains("MB"))
        assertFalse("no byte figures at all: $text", text.contains("B/"))
        assertFalse("no slash-separated sizes: $text", text.contains("/"))
    }

    @Test
    fun `percent-only progress is never paired with a fabricated speed`() {
        // A speed in B/s would imply a byte stream we do not have.
        val text = ProgressText.render(
            progressBytes = 0,
            totalBytes = null,
            bytesPerSecond = 1234,
            percent = 45,
        )
        assertEquals("45%", text)
        assertFalse(text.contains("/s"))
    }

    @Test
    fun `nothing known renders only the phase`() {
        val text = ProgressText.render(
            progressBytes = 0,
            totalBytes = null,
            bytesPerSecond = 0,
            percent = null,
            phase = "校验中",
        )
        assertEquals("校验中", text)
        assertFalse("no percent sign: $text", text.contains("%"))
        assertFalse("no sizes: $text", text.contains("KB"))
    }

    @Test
    fun `nothing known and no phase renders empty rather than zero bytes`() {
        // The old code printed `Format.humanBytes(0)` here: "0 B", a number with no
        // meaning.
        val text = ProgressText.render(0, null, 0, null)
        assertEquals("", text)
    }

    // ---- the HTTP path must be unchanged --------------------------------

    @Test
    fun `real byte counts render percent and both sizes`() {
        val text = ProgressText.render(
            progressBytes = 500,
            totalBytes = 1000,
            bytesPerSecond = 0,
            percent = null,
        )
        assertTrue("has 50%: $text", text.contains("50%"))
        assertTrue("has done size: $text", text.contains("500 B"))
        assertTrue("has total size: $text", text.contains("1.0 KB") || text.contains("1000 B"))
    }

    @Test
    fun `real byte counts keep the speed suffix`() {
        val text = ProgressText.render(500, 1000, 2048, null)
        assertTrue("has speed: $text", text.contains("/s"))
    }

    @Test
    fun `phase and queue count append after the numbers`() {
        val text = ProgressText.render(500, 1000, 0, null, phase = "校验中", queued = 2)
        assertTrue(text.contains("50%"))
        assertTrue(text.contains("校验中"))
        assertTrue(text.contains("+2"))
    }

    @Test
    fun `real total wins over a staler percent`() {
        // If both are present the byte-accurate path is the more informative one.
        val text = ProgressText.render(500, 1000, 0, percent = 45)
        assertTrue("must show the byte form: $text", text.contains("500 B"))
        assertFalse("must not fall back to the coarse percent: $text", text == "45%")
    }

    // ---- bar determinacy -------------------------------------------------

    @Test
    fun `bar is determinate when either a total or a percent is known`() {
        assertTrue(ProgressText.hasDeterminateBar(1000, null))
        assertTrue(ProgressText.hasDeterminateBar(null, 45))
        assertFalse(ProgressText.hasDeterminateBar(null, null))
        assertFalse("zero total is not usable", ProgressText.hasDeterminateBar(0, null))
    }

    @Test
    fun `bar percent uses the same source as the text`() {
        assertEquals(50, ProgressText.barPercent(500, 1000, null))
        assertEquals(45, ProgressText.barPercent(0, null, 45))
        assertEquals(0, ProgressText.barPercent(0, null, null))
    }

    @Test
    fun `out of range percent is clamped instead of drawing past the bar`() {
        assertEquals("100%", ProgressText.render(0, null, 0, 140))
        assertEquals("0%", ProgressText.render(0, null, 0, -7))
        assertEquals(100, ProgressText.barPercent(0, null, 140))
    }
}
