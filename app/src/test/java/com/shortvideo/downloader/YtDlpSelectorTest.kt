package com.shortvideo.downloader

import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.JsonRenderer
import com.shortvideo.downloader.core.Platform
import com.shortvideo.downloader.core.TrackPresence
import com.shortvideo.downloader.core.TrackPresence.ABSENT
import com.shortvideo.downloader.core.TrackPresence.PRESENT
import com.shortvideo.downloader.core.YtDlpArgs
import com.shortvideo.downloader.core.YtDlpAssets
import com.shortvideo.downloader.core.YtDlpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rendition selection: the picker must actually decide what gets downloaded.
 *
 * The gap this pins down was user-visible and silent: the yt-dlp path always ran
 * `-f bv*+ba/b`, so choosing 720p downloaded whatever "best" resolved to, and
 * choosing an audio-only rendition downloaded a full video. The P1 providers were
 * unaffected because their assets are already-exact URLs — the same product
 * behaved differently depending on which provider answered.
 */
class YtDlpSelectorTest {

    // ---- the selector (pure) ---------------------------------------------

    @Test
    fun `video-only rendition asks for the best audio to be muxed in`() {
        // The bare id would yield a silent video — the exact failure the merge
        // pipeline exists to prevent.
        assertEquals("137+ba/137", YtDlpArgs.selectorFor("137", PRESENT, ABSENT))
    }

    @Test
    fun `audio-only rendition fetches exactly its own bytes`() {
        // Previously this downloaded a whole video.
        assertEquals("140", YtDlpArgs.selectorFor("140", ABSENT, PRESENT))
    }

    @Test
    fun `muxed rendition is fetched by its id`() {
        assertEquals("18", YtDlpArgs.selectorFor("18", PRESENT, PRESENT))
    }

    @Test
    fun `missing format id falls back to the default selector`() {
        // Without an id the pick cannot be expressed; degrading to "best" is the
        // only honest option, and it is what the old code always did.
        assertEquals(YtDlpArgs.DEFAULT_FORMAT, YtDlpArgs.selectorFor(null, PRESENT, PRESENT))
        assertEquals(YtDlpArgs.DEFAULT_FORMAT, YtDlpArgs.selectorFor("", PRESENT, ABSENT))
        assertEquals(YtDlpArgs.DEFAULT_FORMAT, YtDlpArgs.selectorFor("   ", ABSENT, PRESENT))
    }

    @Test
    fun `the four branches are genuinely distinct`() {
        // Guards against a "fix" that collapses them: if two branches returning the
        // same string were acceptable, the picker would be a no-op again.
        val videoOnly = YtDlpArgs.selectorFor("137", PRESENT, ABSENT)
        val audioOnly = YtDlpArgs.selectorFor("140", ABSENT, PRESENT)
        val muxed = YtDlpArgs.selectorFor("18", PRESENT, PRESENT)
        assertNotEquals(videoOnly, muxed)
        assertNotEquals(audioOnly, muxed)
        assertTrue("video-only must mention the audio merge", videoOnly.contains("+ba"))
    }

    // ---- format_id parsing ------------------------------------------------

    @Test
    fun `format id is read from the manifest`() {
        val json = """
            {"formats":[
              {"url":"https://cdn/a.mp4","ext":"mp4","format_id":"137","height":1080,
               "video_ext":"mp4","audio_ext":"none"},
              {"url":"https://cdn/b.m4a","ext":"m4a","format_id":"140",
               "video_ext":"none","audio_ext":"m4a"}
            ]}
        """.trimIndent()
        val renditions = YtDlpJson.parse(json)
        assertEquals("137", renditions[0].formatId)
        assertEquals("140", renditions[1].formatId)
    }

    @Test
    fun `renditions carry their pick all the way to the asset`() {
        // No `acodec`, `audio_ext: "none"` — the generic-extractor shape. Audio is
        // therefore UNKNOWN, not ABSENT, so the selector stays the bare id.
        val json = """
            {"formats":[{"url":"https://cdn/a.mp4","ext":"mp4","format_id":"137",
                         "height":1080,"video_ext":"mp4","audio_ext":"none"}]}
        """.trimIndent()
        val assets = YtDlpAssets.toAssets(YtDlpJson.parse(json), "https://youtu.be/x", Platform.UNKNOWN)
        assertEquals(1, assets.size)
        assertEquals("137", assets[0].ytDlpPick?.formatId)
        assertEquals(TrackPresence.PRESENT, assets[0].ytDlpPick?.videoPresence)
        assertEquals(TrackPresence.UNKNOWN, assets[0].ytDlpPick?.audioPresence)
        assertEquals("137", assets[0].ytDlpPick?.selector)
    }

    @Test
    fun `non-yt-dlp assets have no pick`() {
        // The P1 path fetches an exact URL, so a selector would be meaningless.
        val plain = Asset(
            quality = 720, qualitySource = "provider-metadata", label = "x",
            labels = listOf("x"), ext = "mp4", bytes = 1, url = "https://cdn/x.mp4",
            sourceUrl = "https://cdn/x.mp4", gatewayUrl = null, via = "direct",
            filename = null, suggestedFilename = "x.mp4", headers = emptyMap(),
            isHdHint = false, labelQualityHint = null, expiresAt = null, ttlS = null,
            measures = null, verified = null, provider = "xdown.api/ajaxSearch",
        )
        assertNull(plain.ytDlpPick)
    }

    // ---- the contract must not learn about any of this -------------------

    @Test
    fun `asset json key set is unchanged - pick and provider stay internal`() {
        // Both fields exist to drive behaviour inside the app. Serialising them
        // would create contract surface the spec never defined, and the JS side
        // would have to agree on a shape for a number it cannot use.
        val asset = YtDlpAssets.toAssets(
            YtDlpJson.parse(
                """{"formats":[{"url":"https://cdn/a.mp4","ext":"mp4","format_id":"137","height":1080,"video_ext":"mp4"}]}""",
            ),
            "https://youtu.be/x",
            Platform.UNKNOWN,
        ).first()
        assertEquals("137", asset.ytDlpPick?.formatId)
        // `provider` is stamped by Resolver.assemble, not by toAssets, so it is
        // set explicitly here to exercise the "must not be serialised" half.
        val stamped = asset.copy(provider = "yt-dlp")

        val json = JsonRenderer.render(stamped.toJson(), pretty = false)
        assertFalse("format_id must not leak into the contract: $json", json.contains("format"))
        assertFalse("provider must not leak into the contract: $json", json.contains("\"provider\""))
        assertFalse("ytDlpPick must not leak into the contract: $json", json.contains("ytDlpPick"))
        // Sanity: the keys the contract does define are still there.
        assertTrue(json.contains("\"quality_source\""))
        assertTrue(json.contains("\"suggested_filename\""))
    }

    // ---- labels must not overstate --------------------------------------

    @Test
    fun `video-only label says it has no audio track`() {
        // What yt-dlp actually emits for a probed video-only stream: an explicit
        // `acodec: "none"`, which is a definite "no audio" (not "unprobed").
        val assets = YtDlpAssets.toAssets(
            YtDlpJson.parse(
                """{"formats":[{"url":"https://cdn/a.mp4","ext":"mp4","format_id":"137","height":1080,"vcodec":"h264","acodec":"none","video_ext":"mp4","audio_ext":"none"}]}""",
            ),
            "https://youtu.be/x",
            Platform.UNKNOWN,
        )
        val label = assets.first().label
        // "Download Video (1080p)" implied a finished video; it is not one.
        assertTrue("must not read like a complete video: $label", label.contains("无音轨"))
        assertTrue("must say the merge happens at download time: $label", label.contains("合并"))
        assertTrue("keeps the resolution: $label", label.contains("1080p"))
    }

    @Test
    fun `audio-only label says it is audio only`() {
        // Probed audio-only: `vcodec: "none"` explicit.
        val assets = YtDlpAssets.toAssets(
            YtDlpJson.parse(
                """{"formats":[{"url":"https://cdn/b.m4a","ext":"m4a","format_id":"140","vcodec":"none","acodec":"mp4a.40.2","video_ext":"none","audio_ext":"m4a"}]}""",
            ),
            "https://youtu.be/x",
            Platform.UNKNOWN,
        )
        assertEquals("Download Audio (纯音频)", assets.first().label)
    }

    @Test
    fun `muxed label stays plain because it really is a complete video`() {
        val assets = YtDlpAssets.toAssets(
            YtDlpJson.parse(
                """{"formats":[{"url":"https://cdn/c.mp4","ext":"mp4","format_id":"18","height":360,"video_ext":"mp4","audio_ext":"mp4"}]}""",
            ),
            "https://youtu.be/x",
            Platform.UNKNOWN,
        )
        val label = assets.first().label
        assertEquals("Download Video (360p)", label)
        assertFalse("a muxed rendition needs no caveat: $label", label.contains("无音轨"))
    }
}
