package com.shortvideo.downloader.core

import java.io.File

/**
 * DASH merge for the yt-dlp provider (P2).
 *
 * YouTube at 1080p+ serves video and audio as **separate streams**. Without a
 * merge step the result is a silent video file — and the failure is *silent*:
 * yt-dlp exits 0, the file plays, there is just no audio. Users discover it when
 * they hit play.
 *
 * So the merge pipeline is built around one hard assertion ([FfprobeJson.streamTypes]
 * must contain both `video` and `audio`) and one rule: **the destination path is
 * only written after every check passes.** A rejected artifact must leave the
 * target path untouched, otherwise a broken file is already where the user will
 * find it and no later check can undo that.
 *
 * Everything here is separated into pure functions ([YtDlpArgs], [FfprobeJson],
 * [MergedArtifact]) plus a thin [Engine] that does file I/O, so all four failure
 * modes are unit-testable without a device, without yt-dlp and without ffmpeg.
 */
/**
 * What the download stage needs to honour the user's chosen rendition.
 *
 * Non-null only for assets produced by the yt-dlp provider, because only that
 * provider resolves to a *selector* rather than to a finished URL. The P1 sites
 * hand back a signed URL per rendition, so fetching that URL already is the exact
 * pick; yt-dlp needs the choice expressed as `-f`.
 *
 * Kept out of the contract JSON on purpose: the manifest is not part of
 * ResolveResult, and inventing a field both implementations must agree on would
 * create contract surface for no interoperability gain.
 */
data class YtDlpPick(
    val formatId: String?,
    val videoPresence: TrackPresence,
    val audioPresence: TrackPresence,
) {
    /** The `-f` selector this pick maps to. */
    val selector: String get() = YtDlpArgs.selectorFor(formatId, videoPresence, audioPresence)

    /** Convenience for callers that only need "is definitely a video". */
    val hasVideo: Boolean get() = videoPresence == TrackPresence.PRESENT
}

object YtDlpArgs {

    /** Best video + best audio, falling back to best muxed. */
    const val DEFAULT_FORMAT = "bv*+ba/b"

    /** Container to mux into when the source streams are compatible. */
    const val DEFAULT_MERGE_FORMAT = "mp4"

    /**
     * Turns the *chosen* rendition into a `-f` selector.
     *
     * Without this the merge stage always used [DEFAULT_FORMAT], so picking 720p
     * silently downloaded whatever `bv*+ba/b` resolved to, and picking an
     * audio-only rendition downloaded a full video — the picker did nothing on the
     * yt-dlp path while it did work for the P1 providers. Same product, two
     * behaviours.
     *
     * `+ba` is appended **only for a definitely-missing audio track**. When the
     * track is [TrackPresence.UNKNOWN] the extractor never probed, so `id+ba` would
     * be a merge attempt that cannot resolve an audio format for a generic URL: the
     * device log showed exactly that wasted round trip (`mp4+ba` failing, then
     * `mp4` succeeding). Selecting the bare id is both cheaper and correct.
     *
     * For the ABSENT case the `/id` fallback is deliberate — if upstream truly has
     * no audio, a clear "no audio" artifact plus a verification error beats failing
     * the whole download with nothing to show.
     */
    fun selectorFor(
        formatId: String?,
        video: TrackPresence,
        audio: TrackPresence,
    ): String = when {
        // Nothing to express: the manifest did not identify the format.
        formatId.isNullOrBlank() -> DEFAULT_FORMAT
        // Video whose audio we know is missing: mux the best audio in.
        video == TrackPresence.PRESENT && audio == TrackPresence.ABSENT -> "$formatId+ba/$formatId"
        // Muxed, audio-only, or audio-presence unknown: fetch exactly these bytes.
        else -> formatId
    }

    /**
     * argv for a merge download.
     *
     * `--merge-output-format mp4` is a *request*, not a guarantee: with vp9/opus
     * sources yt-dlp produces webm/mkv instead of lying about the container.
     * That is why the caller must verify the artifact by its actual magic
     * number rather than assuming `mp4`.
     */
    fun buildMergeArgs(
        url: String,
        outputTemplate: String,
        ffmpegLocation: String?,
        format: String = DEFAULT_FORMAT,
        mergeFormat: String = DEFAULT_MERGE_FORMAT,
    ): List<String> = buildList {
        add(url)
        add("--no-playlist")
        add("--no-warnings")
        add("-f")
        add(format)
        add("--merge-output-format")
        add(mergeFormat)
        add("-o")
        add(outputTemplate)
        // Injected from the FFmpeg facade; omitted entirely when unknown so the
        // binary on PATH can still be found. Never hard-coded to an absolute
        // path, which would differ per install and per user id.
        if (!ffmpegLocation.isNullOrBlank()) {
            add("--ffmpeg-location")
            add(ffmpegLocation)
        }
    }.toList()

    /** ffprobe argv: only stream types are needed, so keep the payload tiny. */
    fun ffprobeStreamTypesArgs(path: String): List<String> =
        listOf("-v", "error", "-show_entries", "stream=codec_type", "-of", "json", path)
}

/** Parsing of `ffprobe -show_entries stream=codec_type -of json`. */
object FfprobeJson {

    /** Distinct `codec_type` values, e.g. `{video, audio}`. */
    fun streamTypes(json: String): Set<String> {
        // Fail closed: unparseable output means "no streams proven", never a
        // pass and never an exception escaping into the download path.
        val root = runCatching { JsonParser.parse(json) }.getOrNull() as? J.Obj ?: return emptySet()
        val streams = (root.map["streams"] as? J.Arr)?.items ?: return emptySet()
        return streams.mapNotNull { (it as? J.Obj)?.str("codec_type") }
            .filter { it.isNotBlank() }
            .map { it.lowercase() }
            .toSet()
    }

    fun hasVideo(types: Set<String>) = "video" in types
    fun hasAudio(types: Set<String>) = "audio" in types

    /**
     * The assertion this whole file exists for.
     *
     * A silent video is the classic DASH failure, and it is indistinguishable
     * from success unless both tracks are checked.
     */
    fun hasBothTracks(json: String): Boolean {
        val types = streamTypes(json)
        return hasVideo(types) && hasAudio(types)
    }

    /** Human-readable reason, so the failure is actionable rather than "invalid". */
    fun describeMissing(json: String): String {
        val types = streamTypes(json)
        return when {
            types.isEmpty() -> "ffprobe 未报告任何流（产物不可播放）"
            !hasVideo(types) -> "产物缺少视频流（只有 ${types.joinToString("/")}）"
            !hasAudio(types) -> "产物缺少音频流（只有 ${types.joinToString("/")}）——DASH 合并未生效"
            else -> "ok"
        }
    }
}


/** One process invocation, isolated so tests can fake it. */
fun interface ProcessRunner {
    fun exec(argv: List<String>): ProcResult
}

data class ProcResult(val exitCode: Int, val stdout: String = "", val stderr: String = "")

/** Result of a merge attempt. */
sealed interface MergeOutcome {
    data class Ok(
        val path: File,
        val ext: String,
        val streams: Set<String>,
        val bytes: Long,
    ) : MergeOutcome

    /** No artifact was produced, or it was rejected and cleaned up. */
    data class Failed(val reason: String, val stderr: String = "") : MergeOutcome
}

/**
 * Runs yt-dlp with merge args, verifies the artifact, then renames it into place.
 *
 * Invariant: **when [run] returns [MergeOutcome.Failed], [dest] does not exist.**
 * Every exit path deletes temporaries, and the rename is the last statement —
 * there is no window where a rejected file sits at the destination.
 */
class MergeEngine(
    /** Runs yt-dlp. On device this is the library bridge, not ProcessBuilder. */
    private val runner: ProcessRunner,
    /**
     * Reads the stream inventory of the produced file.
     *
     * A prober rather than an ffprobe path because the binary that can actually
     * run is ffmpeg, not ffprobe (see [StreamProber]). Null means "no probe
     * available", which must reject every artifact rather than let an unverified
     * file reach the destination.
     */
    private val prober: StreamProber? = null,
    private val ffmpegLocation: String? = null,
) {

    companion object {
        /**
         * Real process execution, reading both streams to completion.
         *
         * Both streams must be drained or the child blocks on a full pipe and
         * the merge appears to hang — a classic ProcessBuilder trap.
         *
         * [env] is not optional decoration. `libffmpeg.so` and `libffprobe.so` are
         * PIE executables with `NEEDED = libavdevice.so, libavfilter.so, …` and
         * **no RPATH/RUNPATH** (verified by parsing their ELF headers). Those
         * libraries ship inside `packages/ffmpeg/usr/lib`, but a process cannot
         * find them without `LD_LIBRARY_PATH`, and the failure looks like a
         * missing capability rather than a missing environment:
         *
         *   `F linker: CANNOT LINK EXECUTABLE ".../libffprobe.so":
         *    library "libavdevice.so" not found`
         *
         * YouTubedl-android's own `execute()` sets `LD_LIBRARY_PATH` for exactly
         * this reason, which is why yt-dlp runs while a bare spawn does not.
         */
        fun processRunner(env: Map<String, String> = emptyMap()): ProcessRunner = ProcessRunner { argv ->
            runCatching {
                val pb = ProcessBuilder(argv).redirectErrorStream(false)
                if (env.isNotEmpty()) pb.environment().putAll(env)
                val proc = pb.start()
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                val err = proc.errorStream.bufferedReader().use { it.readText() }
                ProcResult(proc.waitFor(), out, err)
            }.getOrElse { t ->
                ProcResult(-1, "", t.message ?: t.javaClass.simpleName)
            }
        }
    }

    fun run(
        url: String,
        dest: File,
        selector: String = YtDlpArgs.DEFAULT_FORMAT,
        /**
         * Which streams this run must produce.
         *
         * Derived from the rendition the user picked, because an audio-only pick
         * legitimately has no video track — requiring one unconditionally rejected
         * a correct result every time. Video picks keep the full dual-stream
         * requirement, so the silent-video defence is unchanged.
         */
        expected: ExpectedStreams = ExpectedStreams.AUDIO_VIDEO,
    ): MergeOutcome {
        val dir = dest.parentFile ?: return MergeOutcome.Failed("目标目录不可用: ${dest.path}")
        if (!dir.exists() && !dir.mkdirs()) return MergeOutcome.Failed("无法创建目录: ${dir.path}")

        // Temp name carries the real extension, because the container is decided
        // by yt-dlp/ffmpeg (vp9+opus -> webm), not by our request.
        val prefix = "${dest.nameWithoutExtension}.ytdlp"
        val template = File(dir, "$prefix.%(ext)s").path

        val argv = YtDlpArgs.buildMergeArgs(url, template, ffmpegLocation, format = selector)
        val result = runner.exec(argv)

        val produced = dir.listFiles { f -> f.isFile && f.name.startsWith("$prefix.") } ?: emptyArray()
        try {
            if (result.exitCode != 0) {
                return MergeOutcome.Failed(
                    "yt-dlp 退出码 ${result.exitCode}",
                    YtDlpFailure.tail(result.stderr),
                )
            }
            val artifact = produced.firstOrNull()
                ?: return MergeOutcome.Failed("yt-dlp 未产出文件（模板 $template）")

            val head = artifact.inputStream().use { it.readNBytes(MergedArtifact.HEAD_BYTES) }
            // Cheap gate first: an HTML/JSON error page is rejected without
            // spawning a probe process, and the message names the real problem.
            MergedArtifact.checkMagic(head)?.let { return MergeOutcome.Failed(it.reason) }
            val types = prober?.probe(artifact)
            when (val verdict = MergedArtifact.verify(head, types, expected)) {
                is MergedArtifact.Verdict.Rejected -> return MergeOutcome.Failed(verdict.reason)
                is MergedArtifact.Verdict.Ok -> {
                    val bytes = artifact.length()
                    // Rename is the last statement: nothing above this line can
                    // leave a partial file at the destination.
                    if (!artifact.renameTo(dest)) {
                        artifact.copyTo(dest, overwrite = true)
                    }
                    return MergeOutcome.Ok(dest, verdict.ext, verdict.streams, bytes)
                }
            }
        } finally {
            // No-op for the renamed file; removes every temp on failure paths.
            produced.forEach { runCatching { it.delete() } }
        }
    }


}

/**
 * Locates the ffmpeg/ffprobe binaries the youtubedl-android FFmpeg facade ships.
 *
 * The two are **not** found the same way, which is what broke the first on-device
 * download attempt:
 *
 *  - **ffmpeg** is a facade. `libffmpeg.so` is a small ELF that, on init, unzips
 *    `libffmpeg.zip.so` into the app's `filesDir`, so the real binary is only
 *    reachable after `FFmpeg.init()` and its path is not exposed by any getter.
 *  - **ffprobe** has no facade: `libffprobe.so` in the AAR is already the real
 *    ffprobe ELF, and the platform extracts it to `nativeLibraryDir` with mode
 *    0755 (because `extractNativeLibs=true`). Nothing unpacks it into filesDir,
 *    so looking for a `ffprobe` next to the ffmpeg binary finds nothing — the
 *    observed "缺少 ffprobe 输出，无法确认音视频流".
 *
 * Everything is resolved, never hard-coded: explicit configuration wins, then the
 * facade/native locations, then PATH (returning null means "let yt-dlp find it").
 */
object FfmpegLocator {

    /** The pair the merge pipeline needs; either may be null. */
    data class Binaries(val ffmpeg: String?, val ffprobe: String?)

    /**
     * `LD_LIBRARY_PATH` value for spawning ffmpeg/ffprobe.
     *
     * Those binaries carry no RPATH/RUNPATH, and their `NEEDED` libraries
     * (`libavdevice.so`, `libavcodec.so`, …) live under
     * `packages/ffmpeg/usr/lib`. Without this the linker cannot resolve them and
     * the process dies before printing anything — which reads as "ffprobe is
     * missing" instead of "the environment was not provided".
     *
     * The order mirrors what youtubedl-android's own `execute()` does: the
     * ffmpeg libs first (they are what ffprobe/ffmpeg need), then python's and
     * aria2c's, so a shared stub is found in the same precedence as inside the
     * library's own child processes.
     *
     * Pure function of the unpack root, so the exact string is assertable.
     */
    fun librarySearchPath(unpackRoot: File): String = listOf(
        "ffmpeg", "python", "aria2c",
    ).joinToString(":") { File(unpackRoot, "youtubedl-android/packages/$it/usr/lib").path }

    /** Environment for spawning the bundled binaries. */
    fun spawnEnv(unpackRoot: File): Map<String, String> =
        mapOf("LD_LIBRARY_PATH" to librarySearchPath(unpackRoot))

    fun resolve(
        configured: String?,
        filesDir: File?,
        nativeLibDir: File? = null,
        exists: (String) -> Boolean = { File(it).exists() },
    ): String? {
        if (!configured.isNullOrBlank() && exists(configured)) return configured
        val candidates = buildList {
            if (filesDir != null) {
                add(File(filesDir, "ffmpeg/ffmpeg").path)
                add(File(filesDir, "ffmpeg/bin/ffmpeg").path)
            }
        }
        candidates.firstOrNull { exists(it) }?.let { return it }
        // Fall back to PATH lookup by the caller (yt-dlp resolves it itself).
        return null
    }

    /**
     * Resolves both binaries.
     *
     * ffmpeg lives where the library unpacks it: the facade's `initFFmpeg` deletes
     * then recreates `<noBackupFilesDir>/youtubedl-android/packages/ffmpeg` and
     * unzips `libffmpeg.zip.so` there (verified in its bytecode). Looking in
     * `filesDir` — the obvious guess — finds nothing, which is why the first device
     * run reported "缺少探测输出". [unpackRoots] therefore takes the actual roots.
     *
     * ffprobe has no facade at all: the AAR's `libffprobe.so` is a real ELF, so the
     * candidates are native-library based. (On this AAR it still cannot run because
     * it links against a missing `libavdevice.so`; that is why the caller probes
     * with ffmpeg instead.)
     */
    fun resolveBinaries(
        configuredFfmpeg: String? = null,
        configuredFfprobe: String? = null,
        unpackRoots: List<File> = emptyList(),
        filesDir: File? = null,
        nativeLibDir: File? = null,
        exists: (String) -> Boolean = { File(it).exists() },
    ): Binaries {
        val ffmpegCandidates = buildList {
            if (!configuredFfmpeg.isNullOrBlank()) add(configuredFfmpeg)
            for (root in unpackRoots) {
                add(File(root, "youtubedl-android/packages/ffmpeg/ffmpeg").path)
                add(File(root, "youtubedl-android/packages/ffmpeg/bin/ffmpeg").path)
            }
            if (filesDir != null) {
                add(File(filesDir, "ffmpeg/ffmpeg").path)
                add(File(filesDir, "ffmpeg/bin/ffmpeg").path)
            }
        }
        val ffmpeg = ffmpegCandidates.firstOrNull { exists(it) }

        val ffprobeCandidates = buildList {
            if (!configuredFfprobe.isNullOrBlank()) add(configuredFfprobe)
            if (nativeLibDir != null) {
                add(File(nativeLibDir, "libffprobe.so").path)
                add(File(nativeLibDir, "ffprobe").path)
            }
            for (root in unpackRoots) {
                add(File(root, "youtubedl-android/packages/ffmpeg/ffprobe").path)
                add(File(root, "youtubedl-android/packages/ffmpeg/bin/ffprobe").path)
            }
            if (filesDir != null) {
                add(File(filesDir, "ffmpeg/ffprobe").path)
                add(File(filesDir, "ffmpeg/bin/ffprobe").path)
            }
            // Last resort: a sibling of the ffmpeg binary.
            ffmpeg?.let { add(File(File(it).parentFile, "ffprobe").path) }
        }
        val ffprobe = ffprobeCandidates.firstOrNull { exists(it) }
        return Binaries(ffmpeg, ffprobe)
    }
}
