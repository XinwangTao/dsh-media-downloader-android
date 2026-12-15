package com.shortvideo.downloader

import com.shortvideo.downloader.core.ExpectedStreams
import com.shortvideo.downloader.core.FfmpegLocator
import com.shortvideo.downloader.core.FfprobeJson
import com.shortvideo.downloader.core.MergeEngine
import com.shortvideo.downloader.core.MergeOutcome
import com.shortvideo.downloader.core.MergedArtifact
import com.shortvideo.downloader.core.ProcResult
import com.shortvideo.downloader.core.ProcessRunner
import com.shortvideo.downloader.core.StreamProber
import com.shortvideo.downloader.core.Streams
import com.shortvideo.downloader.core.TrackPresence
import com.shortvideo.downloader.core.YtDlpArgs
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * DASH merge: argv construction, artifact verification and the four failure
 * modes.
 *
 * Fully offline — no device, no yt-dlp, no ffmpeg. The process boundary is a
 * [ProcessRunner] fun interface, so each scenario supplies the exact exit code
 * and streams a real run would produce, and the *file* effects are asserted
 * (destination absent on failure, present on success).
 */
class YtDlpMergeTest {

    private lateinit var dir: File

    /** A byte prefix Magic recognises as MP4 (`....ftyp`). */
    private val mp4Head = byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70) + ByteArray(56) { 0 }

    /** M4A is an MP4 container — same `ftyp` box, different codecs inside. */
    private val m4aHead = byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70) + ByteArray(56) { 0 }
    private val webmHead = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(60) { 0 }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ytdlp-merge").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun headOf(vararg pairs: Pair<String, Int>): String = "{}"

    // ---- argv (pure) -----------------------------------------------------

    @Test
    fun `merge args request best video plus best audio and mp4 container`() {
        val argv = YtDlpArgs.buildMergeArgs(
            url = "https://www.youtube.com/watch?v=abc",
            outputTemplate = "/tmp/x.ytdlp.%(ext)s",
            ffmpegLocation = "/data/app/ffmpeg",
        )
        assertEquals("https://www.youtube.com/watch?v=abc", argv.first())
        // -f bv*+ba/b
        assertEquals("bv*+ba/b", argv[argv.indexOf("-f") + 1])
        // --merge-output-format mp4
        assertEquals("mp4", argv[argv.indexOf("--merge-output-format") + 1])
        // -o <template>
        assertEquals("/tmp/x.ytdlp.%(ext)s", argv[argv.indexOf("-o") + 1])
        // --ffmpeg-location injected from the facade
        assertEquals("/data/app/ffmpeg", argv[argv.indexOf("--ffmpeg-location") + 1])
        assertTrue("must not request playlists", argv.contains("--no-playlist"))
    }

    @Test
    fun `ffmpeg location is omitted rather than guessed when unknown`() {
        // Never hard-code an absolute path: if we cannot resolve one, yt-dlp
        // should fall back to PATH instead of being handed a wrong path.
        val argv = YtDlpArgs.buildMergeArgs("https://x/y", "/t/x.%(ext)s", ffmpegLocation = null)
        assertFalse(argv.contains("--ffmpeg-location"))
        assertFalse(YtDlpArgs.buildMergeArgs("https://x/y", "/t/x.%(ext)s", "  ").contains("--ffmpeg-location"))
    }

    @Test
    fun `merge args carry the caller supplied selector not a hardcoded best`() {
        // The regression: the engine always built argv from DEFAULT_FORMAT, so the
        // quality picker had no effect on this provider.
        val picked = YtDlpArgs.buildMergeArgs(
            url = "https://www.youtube.com/watch?v=abc",
            outputTemplate = "/tmp/x.ytdlp.%(ext)s",
            ffmpegLocation = null,
            format = YtDlpArgs.selectorFor("137", TrackPresence.PRESENT, TrackPresence.ABSENT),
        )
        assertEquals("137+ba/137", picked[picked.indexOf("-f") + 1])
        assertNotEquals(YtDlpArgs.DEFAULT_FORMAT, picked[picked.indexOf("-f") + 1])
    }

    @Test
    fun `engine passes its selector into the yt-dlp argv`() {
        val dest = File(dir, "picked.mp4")
        var seenFormat: String? = null
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(0, """{"streams":[{"codec_type":"video"},{"codec_type":"audio"}]}""")
            } else {
                seenFormat = argv[argv.indexOf("-f") + 1]
                File(dir, "picked.ytdlp.mp4").writeBytes(mp4Head)
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner))
            .run("https://youtu.be/x", dest, selector = "140")

        assertTrue(outcome is MergeOutcome.Ok)
        assertEquals("audio-only pick must reach yt-dlp verbatim", "140", seenFormat)
    }

    @Test
    fun `ffprobe args only ask for stream types`() {
        val argv = YtDlpArgs.ffprobeStreamTypesArgs("/tmp/a.mp4")
        assertEquals("/tmp/a.mp4", argv.last())
        assertTrue(argv.contains("stream=codec_type"))
        assertTrue(argv.contains("json"))
    }

    // ---- ffprobe parsing (pure) -----------------------------------------

    @Test
    fun `stream types are parsed from ffprobe json`() {
        val json = """{"streams":[{"codec_type":"video"},{"codec_type":"audio"}]}"""
        assertEquals(setOf("video", "audio"), FfprobeJson.streamTypes(json))
        assertTrue(FfprobeJson.hasBothTracks(json))
        assertEquals(setOf("video"), FfprobeJson.streamTypes("""{"streams":[{"codec_type":"video"}]}"""))
        assertEquals(emptySet<String>(), FfprobeJson.streamTypes("not json"))
    }

    // ---- scenario 1: merge succeeds --------------------------------------

    @Test
    fun `successful merge with video and audio lands at the destination`() {
        val dest = File(dir, "video.mp4")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(0, """{"streams":[{"codec_type":"video"},{"codec_type":"audio"}]}""")
            } else {
                // yt-dlp writes the temp artifact itself.
                File(dir, "video.ytdlp.mp4").writeBytes(mp4Head)
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run("https://youtu.be/x", dest)

        assertTrue("expected Ok, got $outcome", outcome is MergeOutcome.Ok)
        outcome as MergeOutcome.Ok
        assertEquals("mp4", outcome.ext)
        assertEquals(setOf("video", "audio"), outcome.streams)
        assertTrue("destination must exist", dest.exists())
        assertTrue("destination must carry the artifact bytes", dest.length() > 0)
        assertFalse("temp must be gone", File(dir, "video.ytdlp.mp4").exists())
    }

    // ---- scenario 2: video only (the silent-video trap) ------------------

    @Test
    fun `audio-only pick lands the audio file instead of failing on missing video`() {
        // The regression: the engine always verified against "video + audio", so an
        // audio-only download was reported as "产物缺少视频流" and nothing landed.
        val dest = File(dir, "song.m4a")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(0, """{"streams":[{"codec_type":"audio"}]}""")
            } else {
                File(dir, "song.ytdlp.m4a").writeBytes(m4aHead)
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run(
            "https://youtu.be/x", dest,
            selector = "140",
            expected = ExpectedStreams.AUDIO_ONLY,
        )

        assertTrue("audio-only must land, got $outcome", outcome is MergeOutcome.Ok)
        // An .m4a file *is* an MP4 container, so the magic reports `mp4` — the
        // container is identified by its bytes, never by the output template.
        // Asserting "m4a" here would be asserting our own guess at the name.
        assertEquals("mp4", (outcome as MergeOutcome.Ok).ext)
        assertEquals(setOf("audio"), outcome.streams)
        assertTrue("destination must exist", dest.exists())
    }

    @Test
    fun `video pick still refuses a silent artifact`() {
        // The defence must survive the fix: same runner, dual-stream expectation.
        val dest = File(dir, "silent2.mp4")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(0, """{"streams":[{"codec_type":"video"}]}""")
            } else {
                File(dir, "silent2.ytdlp.mp4").writeBytes(mp4Head)
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run(
            "https://youtu.be/x", dest,
            selector = "137+ba/137",
            expected = ExpectedStreams.forPick(hasVideo = true),
        )

        assertTrue("silent video must be rejected, got $outcome", outcome is MergeOutcome.Failed)
        assertTrue((outcome as MergeOutcome.Failed).reason.contains("音频"))
        assertFalse(dest.exists())
    }

    // ---- scenario 3: non-media artifact (error page) ---------------------

    @Test
    fun `html error page is rejected before ffprobe is consulted`() {
        val dest = File(dir, "error.mp4")
        var probeCalls = 0
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                probeCalls++
                ProcResult(0, """{"streams":[]}""")
            } else {
                File(dir, "error.ytdlp.mp4").writeText("<!DOCTYPE html><html>502 Bad Gateway</html>")
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run("https://youtu.be/x", dest)

        assertTrue("expected Failed, got $outcome", outcome is MergeOutcome.Failed)
        assertTrue(
            "reason must say the bytes are not media: ${(outcome as MergeOutcome.Failed).reason}",
            outcome.reason.contains("媒体"),
        )
        assertEquals("magic check must short-circuit before ffprobe", 0, probeCalls)
        assertFalse(dest.exists())
        assertFalse(File(dir, "error.ytdlp.mp4").exists())
    }

    // ---- scenario 4: merge failure (ffmpeg non-zero) --------------------

    @Test
    fun `non-zero exit surfaces a readable error and leaves no artifact`() {
        val dest = File(dir, "broken.mp4")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(1, "", "probe failed")
            } else {
                // Realistic: yt-dlp writes a temp artifact and *then* ffmpeg
                // fails, so a partial file exists when the failure is reported.
                // Without this, the "no artifact on failure" assertion would be
                // vacuous — it would pass even if the failure path copied the
                // temp file into place (verified by mutation).
                File(dir, "broken.ytdlp.mp4").writeBytes(mp4Head)
                ProcResult(1, "", "ERROR: ffmpeg exited with code 1\nsecond line")
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run("https://youtu.be/x", dest)

        assertTrue("expected Failed, got $outcome", outcome is MergeOutcome.Failed)
        outcome as MergeOutcome.Failed
        assertTrue("reason names the exit code: ${outcome.reason}", outcome.reason.contains("退出码 1"))
        assertTrue("stderr tail is preserved for diagnosis", outcome.stderr.contains("ffmpeg exited"))
        assertFalse("destination must NOT exist", dest.exists())
        assertFalse("temp must be cleaned up", File(dir, "broken.ytdlp.mp4").exists())
    }

    @Test
    fun `rejected artifact never leaves a partial file at the destination`() {
        // Same guard, reached through the verification path instead of the exit
        // code: the temp exists on disk when the verdict is "rejected".
        val dest = File(dir, "rejected.mp4")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") ProcResult(0, """{"streams":[{"codec_type":"video"}]}""")
            else {
                File(dir, "rejected.ytdlp.mp4").writeBytes(mp4Head)
                ProcResult(0)
            }
        }
        assertTrue(MergeEngine(runner, prober = ffprobeProber(runner)).run("https://youtu.be/x", dest) is MergeOutcome.Failed)
        assertFalse(dest.exists())
        assertFalse(File(dir, "rejected.ytdlp.mp4").exists())
    }

    // ---- container is taken from the bytes, not the request --------------

    @Test
    fun `webm artifact is accepted on its real magic number`() {
        // --merge-output-format mp4 is a request; vp9/opus sources produce webm.
        val dest = File(dir, "vp9.webm")
        val runner = ProcessRunner { argv ->
            if (argv.first() == "ffprobe") {
                ProcResult(0, """{"streams":[{"codec_type":"video"},{"codec_type":"audio"}]}""")
            } else {
                File(dir, "vp9.ytdlp.webm").writeBytes(webmHead)
                ProcResult(0)
            }
        }
        val outcome = MergeEngine(runner, prober = ffprobeProber(runner)).run("https://youtu.be/x", dest)

        assertTrue("expected Ok, got $outcome", outcome is MergeOutcome.Ok)
        assertEquals("container must follow the bytes", "webm", (outcome as MergeOutcome.Ok).ext)
        assertTrue(dest.exists())
    }

    // ---- verification unit-level -----------------------------------------

    @Test
    fun `verdict reports the specific missing track`() {
        val videoOnly = MergedArtifact.verifyJson(mp4Head, """{"streams":[{"codec_type":"video"}]}""")
        assertTrue(videoOnly is MergedArtifact.Verdict.Rejected)
        assertTrue((videoOnly as MergedArtifact.Verdict.Rejected).reason.contains("音频"))

        val audioOnly = MergedArtifact.verifyJson(mp4Head, """{"streams":[{"codec_type":"audio"}]}""")
        assertTrue((audioOnly as MergedArtifact.Verdict.Rejected).reason.contains("视频"))

        val ok = MergedArtifact.verifyJson(mp4Head, """{"streams":[{"codec_type":"video"},{"codec_type":"audio"}]}""")
        assertTrue(ok is MergedArtifact.Verdict.Ok)
        assertEquals("mp4", (ok as MergedArtifact.Verdict.Ok).ext)
    }

    @Test
    fun `missing ffprobe output is a rejection not a pass`() {
        // Fail closed: no probe means we cannot prove there is audio.
        val v = MergedArtifact.verifyJson(mp4Head, null)
        assertTrue(v is MergedArtifact.Verdict.Rejected)
    }

    // ---- ffmpeg location resolution --------------------------------------

    @Test
    fun `ffmpeg location prefers configuration then facade dir then PATH`() {
        assertEquals(
            "/configured/ffmpeg",
            FfmpegLocator.resolve("/configured/ffmpeg", File("/files")) { it == "/configured/ffmpeg" },
        )
        assertEquals(
            File("/files", "ffmpeg/ffmpeg").path,
            FfmpegLocator.resolve(null, File("/files")) { it == File("/files", "ffmpeg/ffmpeg").path },
        )
        assertNull(
            "unknown location must not be invented",
            FfmpegLocator.resolve(null, File("/files")) { false },
        )
        assertNull(
            "a configured path that does not exist must not be used",
            FfmpegLocator.resolve("/nope/ffmpeg", null) { false },
        )
    }
    /**
     * Adapts the existing fake runner into a [StreamProber].
     *
     * The runner answers ffprobe invocations in these tests, so the prober simply
     * delegates — this keeps the four original scenarios intact while the engine
     * now talks to a prober abstraction (needed because on device the runnable
     * binary is ffmpeg, not ffprobe).
     */
    private fun ffprobeProber(runner: ProcessRunner) = StreamProber { file ->
        val r = runner.exec(listOf("ffprobe") + YtDlpArgs.ffprobeStreamTypesArgs(file.path))
        if (r.exitCode == 0) Streams.fromFfprobeJson(r.stdout) else null
    }
}