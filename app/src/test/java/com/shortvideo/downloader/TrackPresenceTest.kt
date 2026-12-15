package com.shortvideo.downloader

import com.shortvideo.downloader.core.ExpectedStreams
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.TrackPresence
import com.shortvideo.downloader.core.YtDlpArgs
import com.shortvideo.downloader.core.YtDlpAssets
import com.shortvideo.downloader.core.YtDlpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Track presence has three states, and the third one is load-bearing.
 *
 * The defect this pins down was not cosmetic. On a real device, a complete 5 MB
 * MP4 (video + audio) failed to download:
 *
 * ```
 * 失败 · 产物缺少音频流（只有 video）——DASH 合并未生效
 * ```
 *
 * The chain:
 *  1. yt-dlp reports a generic direct URL as `acodec: null, audio_ext: "none"`,
 *     meaning **"not probed"**;
 *  2. the code read that as **"no audio"**;
 *  3. `selectorFor` therefore produced `mp4+ba/mp4`;
 *  4. `mp4+ba` resolved `ba` to the same muxed `mp4`, so the merge produced a
 *     video-only file;
 *  5. the dual-stream verification rejected it.
 *
 * So the wrong reading did not merely add a wasted attempt — **it destroyed a file
 * that `-f mp4` would have downloaded intact.**
 */
class TrackPresenceTest {

    // ---- the discrimination rule ----------------------------------------

    @Test
    fun `explicit none from the library means absent`() {
        // yt-dlp probed and reported no such stream.
        assertEquals(TrackPresence.ABSENT, TrackPresence.of("none", "none"))
        assertEquals(TrackPresence.ABSENT, TrackPresence.of("none", null))
    }

    @Test
    fun `real codec means present`() {
        assertEquals(TrackPresence.PRESENT, TrackPresence.of("avc1.640028", "mp4"))
        assertEquals(TrackPresence.PRESENT, TrackPresence.of(null, "mp4"))
        assertEquals(TrackPresence.PRESENT, TrackPresence.of("aac", "m4a"))
    }

    @Test
    fun `null codec with none ext means unknown not absent`() {
        // The exact generic-extractor shape. "We did not look" is not "it is not
        // there".
        assertEquals(TrackPresence.UNKNOWN, TrackPresence.of(null, "none"))
        assertEquals(TrackPresence.UNKNOWN, TrackPresence.of(null, null))
        assertNotEquals(TrackPresence.ABSENT, TrackPresence.of(null, "none"))
    }

    // ---- the real-world case, end to end --------------------------------

    /** Verbatim generic-extractor output for a plain https://….mp4 URL. */
    private val genericDirectUrl = """
        {"formats":[{"format_id":"mp4","url":"https://cdn.example/a.mp4","ext":"mp4",
                     "vcodec":null,"acodec":null,
                     "video_ext":"mp4","audio_ext":"none","resolution":null}]}
    """.trimIndent()

    @Test
    fun `generic direct url judges audio as unknown`() {
        val r = YtDlpJson.parse(genericDirectUrl).single()
        assertEquals(TrackPresence.PRESENT, r.videoPresence)
        assertEquals(TrackPresence.UNKNOWN, r.audioPresence)
    }

    @Test
    fun `generic direct url keeps the bare id selector instead of merging`() {
        // `mp4+ba` was the destructive step: it produced a video-only artifact.
        val r = YtDlpJson.parse(genericDirectUrl).single()
        val selector = YtDlpArgs.selectorFor(r.formatId, r.videoPresence, r.audioPresence)
        assertEquals("mp4", selector)
        assertFalse("must not attempt the merge: $selector", selector.contains("+ba"))
    }

    @Test
    fun `generic direct url label admits the audio track is unknown`() {
        val asset = YtDlpAssets.toAssets(
            YtDlpJson.parse(genericDirectUrl), "https://cdn.example/a.mp4", Platform.UNKNOWN,
        ).single()
        val label = asset.label
        // The device showed "无音轨" while ffprobe found two AAC tracks.
        assertFalse("must not claim there is no audio: $label", label.contains("无音轨"))
        // And must not promise a merge that UNKNOWN does not trigger.
        assertFalse("must not promise a merge: $label", label.contains("合并"))
        assertTrue("must say the truth plainly: $label", label.contains("音轨未知"))
    }

    @Test
    fun `generic direct url does not require an audio stream it never verified`() {
        // Requiring audio here is what turned a good file into a failure.
        val pick = YtDlpAssets.toAssets(
            YtDlpJson.parse(genericDirectUrl), "https://cdn.example/a.mp4", Platform.UNKNOWN,
        ).single().ytDlpPick!!
        val expected = ExpectedStreams.forPick(pick.videoPresence, pick.audioPresence)
        assertTrue("video is confirmed, so require it", expected.requireVideo)
        assertFalse("audio was never verified, so do not demand it", expected.requireAudio)
    }

    // ---- the defence must survive the fix --------------------------------

    @Test
    fun `a known-silent video still demands audio because the merge runs`() {
        // ABSENT is the one case that appends `+ba`, so afterwards audio must exist.
        val expected = ExpectedStreams.forPick(TrackPresence.PRESENT, TrackPresence.ABSENT)
        assertTrue("audio must be required after a +ba merge", expected.requireAudio)
        assertTrue(expected.requireVideo)
    }

    @Test
    fun `a confirmed muxed rendition demands both`() {
        val expected = ExpectedStreams.forPick(TrackPresence.PRESENT, TrackPresence.PRESENT)
        assertEquals(ExpectedStreams.AUDIO_VIDEO, expected)
    }

    @Test
    fun `an audio-only rendition does not demand video`() {
        val expected = ExpectedStreams.forPick(TrackPresence.ABSENT, TrackPresence.PRESENT)
        assertFalse(expected.requireVideo)
        assertTrue(expected.requireAudio)
    }

    @Test
    fun `only a confirmed missing audio track triggers the merge selector`() {
        // PRESENT and UNKNOWN both take the bare id; only ABSENT merges.
        assertEquals("137", YtDlpArgs.selectorFor("137", TrackPresence.PRESENT, TrackPresence.PRESENT))
        assertEquals("137", YtDlpArgs.selectorFor("137", TrackPresence.PRESENT, TrackPresence.UNKNOWN))
        assertEquals("137+ba/137", YtDlpArgs.selectorFor("137", TrackPresence.PRESENT, TrackPresence.ABSENT))
    }

    // ---- filename --------------------------------------------------------

    @Test
    fun `filename uses the url basename when there is no platform id`() {
        // "unknown_video.mp4" was the old output for a perfectly ordinary URL.
        val asset = YtDlpAssets.toAssets(
            YtDlpJson.parse(genericDirectUrl), "https://cdn.example/mov_bbb.mp4", Platform.UNKNOWN,
        ).single()
        assertTrue("was: ${asset.suggestedFilename}", asset.suggestedFilename.startsWith("mov_bbb_"))
        assertFalse(asset.suggestedFilename.contains("unknown"))
    }

    @Test
    fun `basename stem strips query, extension and unsafe characters`() {
        assertEquals("mov_bbb", YtDlpAssets.basenameStem("https://a/b/mov_bbb.mp4?x=1#f"))
        assertEquals("clip", YtDlpAssets.basenameStem("https://a/b/clip"))
        // Percent-escapes are not decoded: `%` is just an unsafe character, so it
        // becomes `_`. Decoding would need URLDecoder and could throw on malformed
        // input, and a filename is not the place to fail.
        assertEquals("my_20video_1", YtDlpAssets.basenameStem("https://a/b/my%20video 1.mp4"))
        // Nothing usable → null so the caller keeps its own fallback.
        assertEquals(null, YtDlpAssets.basenameStem("https://a/b/"))
        assertEquals(null, YtDlpAssets.basenameStem(""))
    }

    @Test
    fun `a known platform id still wins over the url basename`() {
        val asset = YtDlpAssets.toAssets(
            YtDlpJson.parse(genericDirectUrl), "https://x.com/someone/status/123456", Platform.X,
        ).single()
        assertTrue("was: ${asset.suggestedFilename}", asset.suggestedFilename.startsWith("123456"))
    }
}
