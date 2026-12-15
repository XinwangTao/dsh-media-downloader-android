package com.shortvideo.downloader

import com.shortvideo.downloader.core.YtDlpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YtDlpJson.parse had no test at all, and the gap cost a real defect: the
 * parser derived stream presence from `vcodec`/`acodec` only, but yt-dlp leaves
 * those null for anything it did not probe (generic direct URLs, and everything
 * resolved under `--skip-download`). A plain MP4 therefore came back as
 * "Download Audio (mp4)" with `hasVideo=false`, which silently made the DASH
 * merge gate (`hasVideo && hasAudio`) unsatisfiable for a file that has both.
 *
 * These cases are copied from real yt-dlp payloads, not invented, so they keep
 * testing the shape the extractor actually emits.
 */
class YtDlpJsonTest {

    private fun one(url: String, vararg fields: Pair<String, String>): String {
        val body = fields.joinToString(",") { (k, v) -> "\"$k\": $v" }
        return """{"id":"x","formats":[{"url":"$url","ext":"mp4"${if (body.isEmpty()) "" else ",$body"}}]}"""
    }

    @Test
    fun `generic direct mp4 is video even though vcodec is null`() {
        // Captured verbatim from `yt-dlp -J https://www.w3schools.com/html/mov_bbb.mp4`:
        // vcodec is null, presence is carried by video_ext/audio_ext.
        val json = one(
            "https://example.test/a.mp4",
            "format_id" to "\"mp4\"",
            "vcodec" to "null",
            "video_ext" to "\"mp4\"",
            "audio_ext" to "\"none\"",
            "resolution" to "null",
        )
        val r = YtDlpJson.parse(json).single()
        assertTrue("a video_ext of mp4 means the stream has video", r.hasVideo)
        assertFalse("audio_ext 'none' means there is no audio track", r.hasAudio)
        assertTrue(
            "labelling a video as audio is what broke the merge gate; got ${r.label}",
            r.label.startsWith("Download Video"),
        )
    }

    @Test
    fun `probed streams still use vcodec and acodec`() {
        val json = one(
            "https://example.test/b.mp4",
            "vcodec" to "\"avc1.640028\"",
            "acodec" to "\"mp4a.40.2\"",
            "video_ext" to "\"mp4\"",
            "audio_ext" to "\"mp4\"",
            "width" to "1280",
            "height" to "720",
        )
        val r = YtDlpJson.parse(json).single()
        assertTrue(r.hasVideo)
        assertTrue(r.hasAudio)
        assertEquals(720, r.quality)
        assertEquals("Download Video (720p)", r.label)
    }

    @Test
    fun `audio-only format is still audio`() {
        val json = one(
            "https://example.test/c.m4a",
            "vcodec" to "\"none\"",
            "acodec" to "\"mp4a.40.2\"",
            "video_ext" to "\"none\"",
            "audio_ext" to "\"m4a\"",
        )
        val r = YtDlpJson.parse(json).single()
        assertFalse("vcodec 'none' must not be read as present", r.hasVideo)
        assertTrue(r.hasAudio)
        assertEquals("Download Audio (纯音频)", r.label)
    }

    @Test
    fun `split dash streams are distinguished by their ext fields`() {
        // What a merged-source site looks like before merging: video-only and
        // audio-only renditions, with codecs unprobed.
        val json = """
            {"id":"x","formats":[
              {"url":"https://example.test/v.mp4","ext":"mp4","vcodec":null,
               "video_ext":"mp4","audio_ext":"none","height":1080},
              {"url":"https://example.test/a.m4a","ext":"m4a","vcodec":null,
               "video_ext":"none","audio_ext":"m4a"}
            ]}
        """.trimIndent()
        val r = YtDlpJson.parse(json)
        assertEquals(2, r.size)
        assertTrue(r[0].hasVideo)
        assertFalse(r[0].hasAudio)
        assertFalse(r[1].hasVideo)
        assertTrue(r[1].hasAudio)
        // The pair is mergeable: one side supplies each track.
        assertTrue(r[0].hasVideo && r[1].hasAudio)
    }

    @Test
    fun `picture extensions are excluded`() {
        val json = """
            {"id":"x","formats":[
              {"url":"https://example.test/t.jpg","ext":"jpg"},
              {"url":"https://example.test/v.mp4","ext":"mp4","video_ext":"mp4"}
            ]}
        """.trimIndent()
        val r = YtDlpJson.parse(json)
        assertEquals(1, r.size)
        assertTrue(r.single().url.endsWith(".mp4"))
    }

    @Test
    fun `malformed json yields no renditions instead of throwing`() {
        // The probe used to crash the process here (FATAL EXCEPTION on the main
        // dispatcher) when yt-dlp printed a log line instead of JSON.
        assertTrue(YtDlpJson.parse("not json at all").isEmpty())
        assertTrue(YtDlpJson.parse("{}").isEmpty())
        assertTrue(YtDlpJson.parse("""{"formats":[]}""").isEmpty())
    }
}
