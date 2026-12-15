package com.shortvideo.downloader

import com.shortvideo.downloader.core.ExpectedStreams
import com.shortvideo.downloader.core.MergedArtifact
import com.shortvideo.downloader.core.ProcResult
import com.shortvideo.downloader.core.ProcessRunner
import com.shortvideo.downloader.core.Probers
import com.shortvideo.downloader.core.Streams
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The stream-inventory probe.
 *
 * This exists because the obvious implementation died on device: ffprobe is
 * shipped as `libffprobe.so`, a facade needing `libavdevice.so`, which the AAR does
 * not contain — `CANNOT LINK EXECUTABLE` at runtime. The only runnable prober is
 * `ffmpeg -i`, whose output is human-readable stderr, so the parse is the whole
 * reliability story.
 */
class StreamProbeTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("probe").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** Real `ffmpeg -i` stderr shape (trimmed), including the exit-code trap. */
    private val bothStreams = """
        ffmpeg version 6.0
        Input #0, mov,mp4,m4a,3gp,3g2,mj2, from '/tmp/a.mp4':
          Duration: 00:00:10.03, start: 0.000000, bitrate: 386 kb/s
          Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p, 1280x720 [SAR 1:1 DAR 16:9], 293 kb/s, 30 fps
          Stream #0:1[0x2](und): Audio: aac (LC) (mp4a / 0x6134706d), 48000 Hz, stereo, fltp, 128 kb/s
        At least one output file must be specified
    """.trimIndent()

    private val videoOnly = """
        Input #0, mov,mp4,m4a,3gp,3g2,mj2, from '/tmp/v.mp4':
          Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p, 1280x720, 293 kb/s
    """.trimIndent()

    private val audioOnly = """
        Input #0, mp3, from '/tmp/a.mp3':
          Stream #0:0: Audio: mp3, 44100 Hz, stereo, fltp, 128 kb/s
    """.trimIndent()

    // ---- parsing ---------------------------------------------------------

    @Test
    fun `stream kinds are read from ffmpeg stderr`() {
        assertEquals(setOf("video", "audio"), Streams.fromFfmpegStderr(bothStreams))
        assertEquals(setOf("video"), Streams.fromFfmpegStderr(videoOnly))
        assertEquals(setOf("audio"), Streams.fromFfmpegStderr(audioOnly))
        assertEquals(emptySet<String>(), Streams.fromFfmpegStderr("ffmpeg: command not found"))
    }

    @Test
    fun `codec names elsewhere in the banner are not mistaken for streams`() {
        // "Video: h264" appears in the stream line; the banner also mentions
        // codecs. Only `Stream #` lines may count.
        val noisy = """
            Configuration: --enable-libx264 --enable-decoder=Video:something
            Output #0, mp4, to 'out.mp4':
              Stream #0:0: Video: h264, yuv420p, 640x360
        """.trimIndent()
        assertEquals(setOf("video"), Streams.fromFfmpegStderr(noisy))
    }

    @Test
    fun `dual track assertion requires both`() {
        assertTrue(Streams.hasBothTracks(setOf("video", "audio")))
        assertFalse(Streams.hasBothTracks(setOf("video")))
        assertFalse(Streams.hasBothTracks(setOf("audio")))
        assertFalse(Streams.hasBothTracks(emptySet()))
    }

    @Test
    fun `missing track reason names the specific gap`() {
        assertTrue(Streams.describeMissing(setOf("video")).contains("音频"))
        assertTrue(Streams.describeMissing(setOf("audio")).contains("视频"))
        assertTrue(Streams.describeMissing(emptySet()).contains("不可播放"))
    }

    // ---- probing through the ffmpeg prober -------------------------------

    @Test
    fun `ffmpeg prober ignores the non-zero exit code that inspection always produces`() {
        // ffmpeg exits 1 when no output file is given. Treating that as failure
        // would reject every healthy file.
        val file = File(dir, "a.mp4").apply { writeBytes(ByteArray(16)) }
        val runner = ProcessRunner { ProcResult(1, "", bothStreams) }
        val types = Probers.ffmpeg("/bin/ffmpeg", runner).probe(file)
        assertEquals(setOf("video", "audio"), types)
    }

    @Test
    fun `ffmpeg prober reports null when it could not run at all`() {
        // Silence means the binary never started; that must not read as
        // "ran fine, found no streams".
        val file = File(dir, "a.mp4").apply { writeBytes(ByteArray(16)) }
        val runner = ProcessRunner { ProcResult(-1, "", "") }
        assertEquals(null, Probers.ffmpeg("/bin/ffmpeg", runner).probe(file))
    }

    @Test
    fun `ffmpeg prober still reports a real single-track result`() {
        val file = File(dir, "v.mp4").apply { writeBytes(ByteArray(16)) }
        val runner = ProcessRunner { ProcResult(1, "", videoOnly) }
        assertEquals(setOf("video"), Probers.ffmpeg("/bin/ffmpeg", runner).probe(file))
    }

    // ---- the verdict -----------------------------------------------------

    private val mp4Head = byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70) + ByteArray(56) { 0 }

    @Test
    fun `silent video is rejected by the type-level verdict`() {
        val v = MergedArtifact.verify(mp4Head, setOf("video"))
        assertTrue(v is MergedArtifact.Verdict.Rejected)
        assertTrue((v as MergedArtifact.Verdict.Rejected).reason.contains("音频"))
    }

    @Test
    fun `both tracks pass and the container comes from the bytes`() {
        val v = MergedArtifact.verify(mp4Head, setOf("video", "audio"))
        assertTrue(v is MergedArtifact.Verdict.Ok)
        assertEquals("mp4", (v as MergedArtifact.Verdict.Ok).ext)
    }

    @Test
    fun `absent probe is a rejection not a pass`() {
        val v = MergedArtifact.verify(mp4Head, null)
        assertTrue("must fail closed", v is MergedArtifact.Verdict.Rejected)
    }

    // ---- expectations derived from the picked rendition ------------------
    //
    // The regression these cover: verification always demanded video, so picking an
    // audio-only rendition downloaded audio and was then rejected for "缺少视频流"
    // — a correct result reported as a failure, every single time.

    @Test
    fun `audio-only pick accepts an audio-only artifact`() {
        val v = MergedArtifact.verify(
            mp4Head, setOf("audio"), ExpectedStreams.forPick(hasVideo = false),
        )
        assertTrue("audio-only must pass, was: $v", v is MergedArtifact.Verdict.Ok)
        assertEquals(setOf("audio"), (v as MergedArtifact.Verdict.Ok).streams)
    }

    @Test
    fun `audio-only pick still rejects a silent video`() {
        // Also an audio-only pick must not accept video-only: the user asked for
        // audio and got none, which is a failure regardless of the container.
        val v = MergedArtifact.verify(
            mp4Head, setOf("video"), ExpectedStreams.forPick(hasVideo = false),
        )
        assertTrue("must reject: $v", v is MergedArtifact.Verdict.Rejected)
        assertTrue((v as MergedArtifact.Verdict.Rejected).reason.contains("音频"))
    }

    @Test
    fun `video-only pick keeps the full dual-stream requirement`() {
        // video-only goes through `id+ba`, so a missing audio track means the merge
        // silently did nothing — exactly the DASH failure this pipeline exists to
        // catch. The expectation must NOT be relaxed here.
        val expected = ExpectedStreams.forPick(hasVideo = true)
        assertTrue("video is required", expected.requireVideo)
        assertTrue("audio is required too, because +ba was appended", expected.requireAudio)

        val silent = MergedArtifact.verify(mp4Head, setOf("video"), expected)
        assertTrue("silent video must still be rejected: $silent", silent is MergedArtifact.Verdict.Rejected)
        assertTrue((silent as MergedArtifact.Verdict.Rejected).reason.contains("音频"))

        val merged = MergedArtifact.verify(mp4Head, setOf("video", "audio"), expected)
        assertTrue("merged result passes: $merged", merged is MergedArtifact.Verdict.Ok)
    }

    @Test
    fun `muxed pick requires both tracks`() {
        val expected = ExpectedStreams.forPick(hasVideo = true)
        assertEquals(ExpectedStreams.AUDIO_VIDEO, expected)
        assertTrue(
            MergedArtifact.verify(mp4Head, setOf("video"), expected) is MergedArtifact.Verdict.Rejected,
        )
        assertTrue(
            MergedArtifact.verify(mp4Head, setOf("audio"), expected) is MergedArtifact.Verdict.Rejected,
        )
        assertTrue(
            MergedArtifact.verify(mp4Head, setOf("video", "audio"), expected) is MergedArtifact.Verdict.Ok,
        )
    }

    @Test
    fun `an artifact with no streams is rejected whatever was expected`() {
        for (e in listOf(ExpectedStreams.AUDIO_VIDEO, ExpectedStreams.AUDIO_ONLY)) {
            val v = MergedArtifact.verify(mp4Head, emptySet(), e)
            assertTrue("$e must reject an empty inventory: $v", v is MergedArtifact.Verdict.Rejected)
        }
    }

    @Test
    fun `default expectation is a complete file`() {
        // Callers with no rendition choice must keep the strict behaviour.
        assertEquals(ExpectedStreams.AUDIO_VIDEO, ExpectedStreams.forPick(hasVideo = true))
        assertTrue(
            MergedArtifact.verify(mp4Head, setOf("audio")) is MergedArtifact.Verdict.Rejected,
        )
    }
}
