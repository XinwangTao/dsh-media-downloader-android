package com.shortvideo.downloader.core

import java.io.File

/**
 * Reads the stream inventory of a media file.
 *
 * Note on file placement: `MergedArtifact`, `Streams` and `Probers` were split out
 * of `YtDlpMerge.kt` when the yt-dlp merge landed. Looking for `verify` next to
 * `MergeEngine` will not find it — it lives here.
 *
 * Two implementations, because ffprobe is preferred but not guaranteed to start:
 *
 *  - **ffprobe** is preferred: `-show_entries stream=codec_type -of json` gives
 *    structured output, and it is what the contract's stream inventory is defined
 *    against.
 *  - **ffmpeg** is the fallback: `ffmpeg -i <file>` prints the stream list on
 *    stderr. The exit code is non-zero ("At least one output file must be
 *    specified") but the stream lines are already emitted, so the exit code must
 *    NOT be treated as failure.
 *
 * Both binaries are plain PIE executables with **no RPATH/RUNPATH**, and their
 * `NEEDED` libraries live under `packages/ffmpeg/usr/lib`. They therefore only
 * start when the spawner provides `LD_LIBRARY_PATH` — see
 * [FfmpegLocator.librarySearchPath]. Without it the linker aborts with
 * `CANNOT LINK EXECUTABLE … library "libavdevice.so" not found`, which reads like
 * "ffprobe is not shipped" but means "the environment was not provided". Do not
 * conclude the binary is a facade from that message: it is an executable, and
 * youtubedl-android's own `execute()` sets the same variable for its children.
 */
fun interface StreamProber {
    /** Returns the stream types found, or null when the probe could not run. */
    fun probe(file: File): Set<String>?
}

/** Parsers for both probe formats; pure so they are testable off-device. */
object Streams {

    /** `ffprobe -show_entries stream=codec_type -of json`. */
    fun fromFfprobeJson(json: String): Set<String> = FfprobeJson.streamTypes(json)

    /**
     * Stream types from `ffmpeg -i <file>` stderr.
     *
     * Lines look like:
     *   `  Stream #0:0[0x1](und): Video: h264 (High) (avc1 …), yuv420p, 1280x720 …`
     *   `  Stream #0:1[0x2](und): Audio: aac (LC) (mp4a …), 48000 Hz, stereo …`
     * Matching `Stream #` plus the kind avoids picking up codec names that appear
     * elsewhere in ffmpeg's banner.
     */
    fun fromFfmpegStderr(stderr: String): Set<String> {
        val out = LinkedHashSet<String>()
        val line = Regex("""Stream\s+#\d+:\d+.*?:\s*(Video|Audio|Subtitle|Data|Attachment)\s*:""")
        for (m in line.findAll(stderr)) out.add(m.groupValues[1].lowercase())
        return out
    }

    fun hasVideo(types: Set<String>) = "video" in types
    fun hasAudio(types: Set<String>) = "audio" in types

    /**
     * The assertion the whole merge pipeline exists for.
     *
     * A silent video is the classic DASH failure, and it is indistinguishable from
     * success unless both tracks are checked.
     */
    fun hasBothTracks(types: Set<String>): Boolean = hasVideo(types) && hasAudio(types)

    /**
     * Human-readable reason, derived from what is *present*.
     *
     * It reports the gap rather than a fixed sentence, because which stream is
     * missing now depends on what was requested: an audio-only pick has no video by
     * design, so "缺少视频流" would be nonsense there.
     */
    fun describeMissing(types: Set<String>): String = when {
        types.isEmpty() -> "未探测到任何流（产物不可播放）"
        !hasVideo(types) -> "产物缺少视频流（只有 ${types.joinToString("/")}）"
        !hasAudio(types) -> "产物缺少音频流（只有 ${types.joinToString("/")}）——DASH 合并未生效"
        else -> "ok"
    }
}

/** Real probers over a [ProcessRunner]. */
object Probers {

    /**
     * Uses `ffmpeg -i`, the only probe that works with what this AAR ships.
     *
     * The exit code is ignored on purpose: ffmpeg exits 1 when no output file is
     * given, which is exactly the normal case for an inspection.
     */
    fun ffmpeg(ffmpegPath: String, runner: ProcessRunner): StreamProber = StreamProber { file ->
        val r = runner.exec(listOf(ffmpegPath, "-hide_banner", "-i", file.path))
        val types = Streams.fromFfmpegStderr(r.stderr)
        // Distinguish "ran, found nothing" from "could not run at all": the latter
        // must not be reported as a video-only artifact.
        if (types.isEmpty() && r.stdout.isBlank() && r.stderr.isBlank()) null else types
    }

    /** Uses ffprobe's JSON output; only valid when a runnable ffprobe exists. */
    fun ffprobe(ffprobePath: String, runner: ProcessRunner): StreamProber = StreamProber { file ->
        val r = runner.exec(listOf(ffprobePath) + YtDlpArgs.ffprobeStreamTypesArgs(file.path))
        if (r.exitCode == 0) Streams.fromFfprobeJson(r.stdout) else null
    }

    /**
     * ffprobe first, ffmpeg as fallback.
     *
     * ffprobe is preferred: it reports `codec_type` as a structured field rather
     * than text that changes between releases, and the rest of the project already
     * parses that shape. The ffmpeg-stderr path exists only for environments where
     * the ffprobe binary cannot start — it must not be primary, because that would
     * replace a verified parser with a regex.
     */
    fun preferred(ffprobePath: String?, ffmpegPath: String?, runner: ProcessRunner): StreamProber? {
        val probe = ffprobePath?.let { ffprobe(it, runner) }
        val fallback = ffmpegPath?.let { ffmpeg(it, runner) }
        return when {
            probe != null && fallback != null -> StreamProber { f -> probe.probe(f) ?: fallback.probe(f) }
            else -> probe ?: fallback
        }
    }
}

/**
 * Which streams a finished artifact must contain.
 *
 * Introduced because "always require both" was an assumption baked into
 * verification, and honouring the user's rendition choice exposed it: picking an
 * audio-only rendition downloads audio only, so an unconditional `video` check
 * rejected the correct result every time. The rule is now derived from the pick
 * instead of hard-coded:
 *
 *  - **muxed** rendition      -> video + audio (it is a complete file)
 *  - **video-only** rendition -> video + audio, because the selector appends
 *    `+ba` to merge an audio track in. Keeping `video` here is what preserves the
 *    silent-video defence: the classic DASH failure still gets rejected.
 *  - **audio-only** rendition -> audio only.
 *
 * A value object rather than two booleans so a caller cannot silently swap the
 * order and demand the wrong thing.
 */
data class ExpectedStreams(
    val requireVideo: Boolean,
    val requireAudio: Boolean,
) {
    companion object {
        /** A complete, playable file. */
        val AUDIO_VIDEO = ExpectedStreams(requireVideo = true, requireAudio = true)

        /** Audio only; demanding video here would reject a correct result. */
        val AUDIO_ONLY = ExpectedStreams(requireVideo = false, requireAudio = true)

        /**
         * Derives the expectation from the rendition the user picked.
         *
         * Audio is required unless its presence is [TrackPresence.UNKNOWN]. That
         * exception is the whole point: demanding a track we never verified
         * rejects a correct file, and on a generic direct URL the extractor does
         * not inspect streams at all. The cost is that a genuinely silent video
         * can pass — but the label already told the user "音轨未知", and asserting
         * something we do not know is worse than admitting we do not know.
         *
         * Video follows the same rule: only a confirmed video track is required.
         */
        fun forPick(
            video: TrackPresence,
            audio: TrackPresence,
        ): ExpectedStreams = ExpectedStreams(
            requireVideo = video == TrackPresence.PRESENT,
            requireAudio = audio != TrackPresence.UNKNOWN,
        )

        /** Back-compat shape for callers that only know "is definitely a video". */
        fun forPick(hasVideo: Boolean): ExpectedStreams = ExpectedStreams(
            requireVideo = hasVideo,
            requireAudio = true,
        )
    }
}

/** Verification of a merged artifact: magic number first, then stream inventory. */
object MergedArtifact {

    /** Bytes needed to identify every container Magic knows about. */
    const val HEAD_BYTES = 64

    sealed interface Verdict {
        data class Ok(val ext: String, val streams: Set<String>) : Verdict
        data class Rejected(val reason: String) : Verdict
    }

    /**
     * Magic-only gate. Returns null when the bytes are real media, so the caller
     * can skip running the prober on an error page (cheaper, and the message stays
     * about the actual problem).
     */
    fun checkMagic(head: ByteArray): Verdict.Rejected? {
        val hits = Magic.detect(head)
        if (!Magic.looksLikeMedia(hits)) {
            val what = hits.firstOrNull()?.name ?: "unknown"
            return Verdict.Rejected("产物不是媒体文件（魔数=$what）")
        }
        return null
    }

    /**
     * Verifies the produced file against [expected].
     *
     * Order matters: the magic check rejects an HTML/JSON error page *before* the
     * prober is consulted, so the message names the real problem instead of
     * "no streams".
     *
     * The container is whatever the bytes say, not what was requested — a vp9
     * source legitimately yields `webm`.
     *
     * [expected] defaults to a complete file, which is right for every caller that
     * has no rendition choice to honour. It must NOT be relaxed to "any stream
     * present": that would let a silent video through, trading a real defect for a
     * green build.
     */
    fun verify(
        head: ByteArray,
        streamTypes: Set<String>?,
        expected: ExpectedStreams = ExpectedStreams.AUDIO_VIDEO,
    ): Verdict {
        checkMagic(head)?.let { return it }
        val ext = Magic.extOf(Magic.detect(head)) ?: return Verdict.Rejected("无法确定产物容器")
        if (streamTypes == null) return Verdict.Rejected("缺少探测输出，无法确认音视频流")

        // Messages are per-requirement so the failure says what was actually
        // missing rather than assuming video.
        if (expected.requireVideo && !Streams.hasVideo(streamTypes)) {
            return Verdict.Rejected(Streams.describeMissing(streamTypes))
        }
        if (expected.requireAudio && !Streams.hasAudio(streamTypes)) {
            return Verdict.Rejected(Streams.describeMissing(streamTypes))
        }
        if (streamTypes.isEmpty()) {
            return Verdict.Rejected(Streams.describeMissing(streamTypes))
        }
        return Verdict.Ok(ext, streamTypes)
    }

    /** Convenience overload for the ffprobe JSON shape (used by unit tests). */
    fun verifyJson(
        head: ByteArray,
        ffprobeJson: String?,
        expected: ExpectedStreams = ExpectedStreams.AUDIO_VIDEO,
    ): Verdict = verify(head, ffprobeJson?.let { Streams.fromFfprobeJson(it) }, expected)
}
