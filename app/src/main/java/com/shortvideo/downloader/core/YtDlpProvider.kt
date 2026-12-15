package com.shortvideo.downloader.core

import android.content.Context
import android.util.Log
import com.shortvideo.downloader.R
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.DownloadProgressCallback
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * P2 provider: yt-dlp for the sites the P1 APIs never covered.
 *
 * Two responsibilities, kept apart on purpose:
 *
 *  1. **Lifecycle** — `init()` unpacks a CPython runtime and the yt-dlp script.
 *     That takes seconds on first run, so it happens on [Dispatchers.IO] and its
 *     failure is recorded as *unavailable* (a skip), never as an invalid link.
 *  2. **Probe** — run yt-dlp with `-J` and turn the JSON into renditions.
 *
 * Self-update policy: the shipped `res/raw/ytdlp` is a **2022.09.01** snapshot, so
 * any site that changed since then fails with suspiciously extractor-shaped errors
 * (YouTube: `Unable to extract uploader id`). One update is attempted per process,
 * and a failed update MUST NOT surface as a resolve failure — the bundled baseline
 * stays usable and is the rollback path. See [YtDlpUpdate] for the decision rules.
 *
 * Reachability of the update endpoints was re-measured on 2026-12-10 and both
 * answered 200: `api.github.com/repos/yt-dlp/yt-dlp/releases/latest` (what
 * `YoutubeDLUpdater.releasesUrl` is compiled to, verified with `javap -constants`)
 * and the direct `github.com/.../latest/download/yt-dlp` asset (3,074,680 B). An
 * earlier note in this project recorded api.github.com 403; that is no longer true,
 * which is why the failure path exists rather than a hardcoded bypass.
 */
class YtDlpProvider(private val appContext: Context) {

    /** Cached init outcome. See [InitState] for why failures are not all cached. */
    private val ready = AtomicReference<InitState?>(null)

    /** One script update per process; guards against repeated downloads. */
    private val updateAttempted = AtomicBoolean(false)

    /** Most recent update outcome, for diagnostics ("did the update take effect?"). */
    private val lastUpdate = AtomicReference<YtDlpUpdate.Result?>(null)

    /** Release tag observed while installing; see [activeVersion]. */
    @Volatile
    private var lastInstalledTag: String? = null

    sealed interface InitState {
        data object Ok : InitState

        /**
         * Initialisation failed.
         *
         * [retryable] separates "the environment was temporarily hostile" (write
         * slow, disk momentarily full, process killed mid-unzip) from "this will
         * never work" (library missing). Only the latter may be cached for the
         * process lifetime — caching the former poisons every later resolve, which
         * is exactly the failure this codebase keeps hitting.
         */
        data class Failed(
            val reason: String,
            val causeChain: String,
            val stage: String,
            val retryable: Boolean,
        ) : InitState
    }

    /**
     * Prepares the interpreter + yt-dlp script.
     *
     * Never throws: a failure is data so the caller can record a *skip* (a
     * capability gap), never a terminal `INVALID_URL`.
     *
     * Two properties this must have, both learned the hard way:
     *
     *  1. **The timeout is real.** The library's `init()` has no deadline, and it
     *     unzips ~30 MB of CPython plus ffmpeg; without a bound the UI hangs for
     *     minutes on a slow device. A parameter that is accepted and ignored is
     *     worse than no parameter, so it is enforced here.
     *  2. **Each stage is announced.** The library logs nothing at all (zero
     *     references to `android.util.Log` across its 20 classes), so a stall is
     *     otherwise invisible: the last stage marker in logcat is the only way to
     *     know how far it got when a run is interrupted.
     */
    suspend fun ensureReady(timeoutMs: Long = INIT_TIMEOUT_MS): InitState = withContext(Dispatchers.IO) {
        ready.get()?.let { cached ->
            // Cache policy lives in YtDlpInit so it can be asserted on the JVM;
            // caching a retryable failure used to poison the whole process.
            if (YtDlpInit.shouldReuse(cached)) {
                Log.i(TAG, "init: reusing cached state (stage=${cached.let { s -> if (s is InitState.Failed) s.stage else STAGE_DONE }})")
                return@withContext cached
            }
            Log.i(TAG, "init: discarding previous retryable failure, retrying")
        }

        val state = runCatching {
            withTimeoutOrNull(timeoutMs) { initStages() }
                ?: InitState.Failed(
                    reason = "初始化超时（${timeoutMs / 1000}s）：解压 CPython/ffmpeg 未完成",
                    causeChain = "timeout",
                    stage = STAGE_TIMEOUT,
                    retryable = true,
                )
        }.getOrElse { t ->
            // The library throws the same sentence ("failed to initialize") from
            // all three stages, so the message alone can never identify which one
            // broke. The cause chain is what makes it actionable.
            val chain = YtDlpInit.causeChain(t)
            val stage = lastStage
            Log.e(TAG, "init failed at $stage: $chain")
            InitState.Failed(
                reason = "初始化失败（$stage）：${t.message ?: t.javaClass.simpleName}",
                causeChain = chain,
                stage = stage,
                // Unknown failures are assumed retryable: a transient cause is far
                // more likely than a permanently broken environment, and caching a
                // transient one is the poison we are removing.
                retryable = true,
            )
        }

        ready.compareAndSet(null, state)
        Log.i(TAG, "init: ${if (state is InitState.Ok) "OK" else "FAILED"} (stage=$lastStage)")

        // Best effort, and deliberately after the state is settled: an update is an
        // optimisation, so nothing it does may downgrade a successful init. Wrapped
        // because a throw here would otherwise escape `ensureReady`, whose contract
        // (documented above) is that it never throws.
        if (state is InitState.Ok) {
            runCatching { ensureExtractorCurrent() }
                .onFailure { Log.w(TAG, "extractor update skipped: ${YtDlpInit.causeChain(it)}") }
        }
        state
    }

    /** Runs the three init stages in order, recording progress as it goes. */
    private fun initStages(): InitState {
        lastStage = STAGE_FFMPEG
        Log.i(TAG, "init: stage $STAGE_FFMPEG (unzip ffmpeg)…")
        FFmpeg.getInstance().init(appContext)
        Log.i(TAG, "init: stage $STAGE_FFMPEG done")

        lastStage = STAGE_PYTHON
        Log.i(TAG, "init: stage $STAGE_PYTHON (unzip CPython)…")
        YoutubeDL.getInstance().init(appContext)
        Log.i(TAG, "init: stage $STAGE_PYTHON done")

        lastStage = STAGE_DONE
        return InitState.Ok
    }

    /** Drops a cached failure so the next [ensureReady] retries. Debug/retry use. */
    fun resetInitState() {
        ready.set(null)
    }

    /** Where the observed yt-dlp version is remembered between launches. */
    fun versionMarker(): File = File(ytDlpDir(), VERSION_MARKER)

    /** Path of the script the library executes. */
    fun scriptFile(): File = File(ytDlpDir(), "yt-dlp")

    /** Copy of the shipped script, kept so a rejected update can be undone. */
    private fun bundledBackup(): File = File(ytDlpDir(), "yt-dlp.bundled")

    /** Records that the newest release cannot run here, so we stop retrying it. */
    private fun rejectionMarker(): File = File(ytDlpDir(), ".ytdlp-rejected")

    /**
     * Distinct from a network failure: the bytes arrived, were installed, and then
     * failed to run.
     *
     * Needs its own type because the two demand opposite handling. A network failure
     * may fall back to the library's updater; a rejected script must **not**, since
     * that path installs without verification and would simply re-install the same
     * broken script — undo the rollback, as observed on device.
     */
    private class ScriptRejectedException(message: String) : Exception(message)

    /**
     * True when this exact pinned release was already refused by the gate.
     *
     * Keyed on [YTDLP_SCRIPT_VERSION]: shipping a different pin makes the question
     * worth asking again. Without this, a refusal that can never succeed would repeat
     * a ~3 MB download on every launch.
     */
    private fun updateRejected(): Boolean {
        val line = YtDlpUpdate.readVersion(rejectionMarker()) ?: return false
        return line.substringBefore('|').trim() == YTDLP_SCRIPT_VERSION
    }

    /**
     * Records a refusal and clears the "installed version" marker.
     *
     * Clearing is required, not tidiness: the marker is what makes the next launch skip
     * updating, and a refused candidate leaves nothing installed. Keeping it would mean
     * the device believes it has a version it does not have — and on this device the
     * stale marker reads `2026.12.06`, which would keep the broken script in service.
     */
    private fun recordRejection(reason: String) {
        YtDlpUpdate.recordVersion(rejectionMarker(), "$YTDLP_SCRIPT_VERSION|$reason")
        runCatching { versionMarker().delete() }
    }

    /**
     * Asks the installed script for its version by **running it**.
     *
     * This is the only reading that proves the artifact works: the release tag says
     * what GitHub published, and the library preference says what the library once
     * installed, but neither notices that the script cannot start. Measured on device:
     * a freshly downloaded yt-dlp dies with
     * `ImportError: … Only Python versions 3.11 and above are supported` against the
     * bundled CPython 3.8.
     *
     * Returns null when the script does not run.
     */
    private fun scriptReportsVersion(): String? = runCatching {
        val request = YoutubeDLRequest("").apply { addOption("--version") }
        val response = runBlockingVersion("version-${System.nanoTime()}", request)
        response?.out?.trim()?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * The version of the script **as the script itself reports it**.
     *
     * `YoutubeDL.version(context)` is not enough: it reads the library's
     * `youtubeDLVersion` preference, which only the library's own updater writes. A
     * script installed by any other route would leave it stale, so it cannot answer
     * "what is actually on disk". Running `--version` asks the artifact.
     *
     * Falls back to the preference, then to null — never to a guess.
     */
    fun activeVersion(): String? {
        val fromScript = runCatching {
            val request = YoutubeDLRequest("").apply { addOption("--version") }
            val processId = "version-${System.nanoTime()}"
            val response = runBlockingVersion(processId, request)
            response?.out?.trim()?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()
        }.onFailure { Log.w(TAG, "script --version failed: ${YtDlpInit.causeChain(it)}") }.getOrNull()
        if (!fromScript.isNullOrBlank()) return fromScript

        val pref = runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull()
        if (!pref.isNullOrBlank()) return pref

        // Last resort: the release tag the script was just fetched from. Weaker than
        // asking the script (it is the server's claim, not the file's), so it is only
        // used when both stronger readings failed — and `source` still marks the script
        // as `updated` only because the bytes on disk differ from the bundle.
        return lastInstalledTag
    }

    private fun runBlockingVersion(processId: String, request: YoutubeDLRequest): YoutubeDLResponse? =
        kotlinx.coroutines.runBlocking {
            withTimeoutOrNull(VERSION_TIMEOUT_MS) {
                YoutubeDL.getInstance().execute(request, processId, null)
            }
        }

    /**
     * Reads `yt_dlp/__init__.py` out of a downloaded zipapp.
     *
     * A yt-dlp release asset is a Python zipapp: a `#!...` shebang line followed by an
     * ordinary ZIP. Every offset in that ZIP's central directory is relative to the
     * **start of the ZIP**, not the start of the file, so it has to be re-based before
     * a standard zip reader can open it. Forgetting this is not hypothetical: the first
     * version of the project's own checker read garbage entry names and reported
     * "no guard found" for every release, which made a wrong version boundary look
     * measured.
     *
     * Only the two members that matter are touched, and any failure returns null —
     * a candidate whose guard cannot be read is refused by the caller.
     */
    private fun readInitPyFromZipapp(script: File): String? = runCatching {
        val bytes = script.readBytes()
        var pk = -1
        val limit = minOf(4096, bytes.size - 4)
        for (i in 0 until limit) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() &&
                bytes[i + 2] == 0x03.toByte() && bytes[i + 3] == 0x04.toByte()
            ) {
                pk = i
                break
            }
        }
        if (pk < 0) return@runCatching null
        // Re-base into a standalone zip so java.util.zip can read it.
        val standalone = File(script.parentFile, "${script.name}.zip")
        try {
            standalone.outputStream().use { out -> out.write(bytes, pk, bytes.size - pk) }
            java.util.zip.ZipFile(standalone).use { zip ->
                val entry = zip.getEntry("yt_dlp/__init__.py") ?: return@runCatching null
                zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }
        } finally {
            runCatching { standalone.delete() }
        }
    }.getOrNull()

    /**
     * Installs a newer yt-dlp script by downloading the release asset directly.
     *
     * **Why not `YoutubeDL.updateYoutubeDL`:** `YoutubeDLUpdater.releasesUrl` compiles
     * to `https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest` (verified with
     * `javap -constants`), and on this device's network that host answers **403**
     * (verified with the device's own curl) while the release asset itself answers
     * **200, 3,074,680 B**. The library's updater therefore always throws
     * `failed to update youtube-dl` here — observed on device — so it is kept only as
     * a fallback for networks where the API works.
     *
     * Failure is contained at every step: partial bytes go to a `.part` file, the
     * content is checked to be a script before it can replace anything, and a rename
     * makes the swap atomic. There is no path that leaves a half-written script in
     * place.
     */
    private fun installScriptDirect(): YtDlpUpdate.UpdaterOutcome {
        val dir = ytDlpDir()
        if (!dir.exists() && !dir.mkdirs()) throw java.io.IOException("无法创建目录: ${dir.path}")
        val part = File(dir, "yt-dlp.part")
        val conn = (java.net.URL(SCRIPT_URL).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "shortvideo-downloader-android")
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw java.io.IOException("download answered HTTP $code")

            // Peek at the head before trusting the bytes: a proxy that answers 200 with
            // an HTML error page must not be able to overwrite a working script.
            conn.inputStream.use { input ->
                part.outputStream().use { out -> input.copyTo(out) }
            }
            if (part.length() < MIN_SCRIPT_BYTES) {
                throw java.io.IOException("script too small: ${part.length()} B")
            }
            val head = part.inputStream().use { stream ->
                val buf = ByteArray(400)
                val n = stream.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }
            if (!YtDlpUpdate.looksLikeScript(head)) {
                throw java.io.IOException("downloaded content is not a yt-dlp script")
            }

            val target = scriptFile()
            // ---- The permanent gate: refuse a script this runtime cannot start ----
            //
            // Checked BEFORE anything on disk is touched. t34's failure was not that
            // the download went wrong — it succeeded — but that the mistake could only
            // be observed *after* the working script had been replaced. Reading the
            // candidate's own interpreter guard turns that into a pre-condition.
            //
            // Keyed on the candidate, so a future pin is examined again: the pin is a
            // decision, this is the invariant that outlives it.
            val initPy = readInitPyFromZipapp(part)
            if (initPy == null) {
                recordRejection("cannot read the candidate's Python requirement")
                throw ScriptRejectedException(
                    "无法读取候选脚本的 Python 版本要求，拒绝安装（沿用内置版本）",
                )
            }
            val requirement = YtDlpUpdate.pythonRequirement(initPy)
            if (!YtDlpUpdate.isCompatible(requirement)) {
                val wants = requirement?.let { "${it.first}.${it.second}" } ?: "?"
                Log.w(
                    TAG,
                    "candidate $YTDLP_SCRIPT_VERSION requires Python >= $wants, " +
                        "bundled is ${YtDlpUpdate.BUNDLED_PYTHON.first}.${YtDlpUpdate.BUNDLED_PYTHON.second}; refusing",
                )
                recordRejection("requires Python >= $wants")
                throw ScriptRejectedException(
                    "候选脚本要求 Python >= $wants，内置为 " +
                        "${YtDlpUpdate.BUNDLED_PYTHON.first}.${YtDlpUpdate.BUNDLED_PYTHON.second}，已拒绝安装",
                )
            }
            Log.i(
                TAG,
                "candidate $YTDLP_SCRIPT_VERSION requires Python >= " +
                    "${requirement?.let { "${it.first}.${it.second}" } ?: "(no guard)"}; accepted",
            )

            // Keep the shipped script so a rejected update can be undone. Without this
            // the only copy of a working script is the one about to be overwritten.
            val backup = bundledBackup()
            if (!backup.exists() && target.exists()) {
                runCatching { target.copyTo(backup, overwrite = true) }
            }

            // Windows-style rename semantics are irrelevant on Android, but the old
            // script may be running: rename over it and let the filesystem decide.
            if (target.exists() && !target.delete()) {
                throw java.io.IOException("无法替换旧脚本: ${target.path}")
            }
            if (!part.renameTo(target)) throw java.io.IOException("无法重命名 ${part.path}")
            target.setExecutable(true)

            // Verify by execution, not by downloading. A script that cannot start is
            // worse than the one it replaced: the shipped 2022.09.01 still works for
            // non-YouTube sites, while a non-starting script breaks every site.
            val ran = scriptReportsVersion()
            if (ran == null) {
                restoreBackup(backup, target)
                recordRejection("script does not run on Python 3.8")
                throw ScriptRejectedException(
                    "新脚本无法在本机 Python 上运行，已回滚到内置版本（详见 logcat 的 --version 失败原因）",
                )
            }
            lastInstalledTag = ran
            runCatching { backup.delete() }

            return YtDlpUpdate.UpdaterOutcome.UPDATED
        } finally {
            runCatching { conn.disconnect() }
            if (part.exists()) runCatching { part.delete() }
        }
    }

    /**
     * Puts the shipped script back after a rejected update.
     *
     * Best effort by design: if even this fails there is nothing better to try, and
     * throwing here would only replace a working failure report with a crash.
     */
    private fun restoreBackup(backup: File, target: File) {
        runCatching {
            if (!backup.isFile) return@runCatching
            if (target.exists() && !target.delete()) return@runCatching
            if (!backup.copyTo(target, overwrite = true).exists()) return@runCatching
            target.setExecutable(true)
            Log.i(TAG, "restored bundled script from ${backup.name}")
        }.onFailure { Log.w(TAG, "rollback failed: ${YtDlpInit.causeChain(it)}") }
        if (!target.isFile) restoreBundledFromApk(target)
    }

    /**
     * Last-resort rollback: write the script that ships inside this APK.
     *
     * Needed because the backup only exists if *this* code made it. A device that
     * received a bad script from an earlier build has no backup, and leaving a
     * non-starting script in place breaks every site — worse than never updating.
     * `res/raw/ytdlp` is the bundled artifact, so this always restores something that
     * did work.
     */
    private fun restoreBundledFromApk(target: File) {
        runCatching {
            appContext.resources.openRawResource(R.raw.ytdlp).use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            }
            target.setExecutable(true)
            Log.i(TAG, "restored bundled script from res/raw/ytdlp (${target.length()} B)")
        }.onFailure { Log.w(TAG, "bundled restore failed: ${YtDlpInit.causeChain(it)}") }
    }

    /**
     * Brings the yt-dlp script closer to current, at most once per process.
     *
     * Never throws and never changes [InitState]: "the update is an optimisation, not
     * a precondition". A device that cannot reach GitHub keeps working on the shipped
     * script — it just keeps failing on YouTube, which is the state it was already in.
     *
     * The timeout is enforced here because the library's `updateYoutubeDL` has none
     * (same reason as `init`), and it runs on [Dispatchers.IO] so no caller's UI
     * thread waits on a download.
     */
    suspend fun ensureExtractorCurrent(
        timeoutMs: Long = UPDATE_TIMEOUT_MS,
        explicit: Boolean = false,
    ): YtDlpUpdate.Result = withContext(Dispatchers.IO) {
        val stored = YtDlpUpdate.readVersion(versionMarker())

        // A marker is only trustworthy while the script actually starts. A build that
        // installed a non-starting script also wrote a marker, so "marker present"
        // alone would leave the provider broken forever with no way back.
        val scriptBroken = scriptReportsVersion() == null
        if (scriptBroken && stored != null) {
            Log.w(TAG, "script does not run but a marker says $stored; forcing a repair attempt")
        }

        // A pinned release already refused by the gate is not retried. Keyed on the pin,
        // so shipping a different target makes the question worth asking again.
        if (!scriptBroken && !explicit && updateRejected()) {
            val active = activeVersion()
            return@withContext YtDlpUpdate.Result(
                status = YtDlpUpdate.Status.SKIPPED,
                attempted = false,
                activeVersion = active,
                source = YtDlpUpdate.versionSource(BUNDLED_YTDLP_VERSION, active),
                reason = "$YTDLP_SCRIPT_VERSION was refused by the Python gate; not retrying",
            )
        }

        // Two independent reasons not to touch the network: the desired version is
        // already recorded (and the script works), or this process has spent its one
        // attempt. The marker is compared against the pin — a marker naming some other
        // version is stale, and on the device it names the broken 2026.12.06 script.
        if (!scriptBroken && !YtDlpUpdate.shouldAttempt(stored, explicit, YTDLP_SCRIPT_VERSION)) {
            val active = activeVersion()
            return@withContext YtDlpUpdate.Result(
                status = YtDlpUpdate.Status.SKIPPED,
                attempted = false,
                activeVersion = active,
                source = YtDlpUpdate.versionSource(BUNDLED_YTDLP_VERSION, active),
                reason = "already at $YTDLP_SCRIPT_VERSION ($stored)",
            )
        }
        if (!updateAttempted.compareAndSet(false, true)) {
            val active = activeVersion()
            return@withContext YtDlpUpdate.Result(
                status = YtDlpUpdate.Status.SKIPPED,
                attempted = false,
                activeVersion = active,
                source = YtDlpUpdate.versionSource(BUNDLED_YTDLP_VERSION, active),
                reason = "already attempted once in this process",
            )
        }

        Log.i(TAG, "extractor update: starting (stored=$stored, explicit=$explicit)")
        val result = try {
            withTimeoutOrNull(timeoutMs) {
                YtDlpUpdate.runUpdate(
                    storedVersion = stored,
                    explicit = true,
                    bundledVersion = BUNDLED_YTDLP_VERSION,
                    updater = {
                        // Direct asset first: the library's updater targets
                        // api.github.com, which answers 403 on this device's network.
                        runCatching { installScriptDirect() }.getOrElse { directFailure ->
                            // A rejected script must never fall back: the library path
                            // installs without verification, so it would put the same
                            // non-starting script back and undo the rollback.
                            if (directFailure is ScriptRejectedException) throw directFailure
                            Log.w(TAG, "direct script install failed: ${YtDlpInit.causeChain(directFailure)}")
                            when (YoutubeDL.getInstance().updateYoutubeDL(appContext)) {
                                YoutubeDL.UpdateStatus.DONE -> YtDlpUpdate.UpdaterOutcome.UPDATED
                                // Any other status means the library did not replace the
                                // script; treating it as "current" keeps the claim honest.
                                else -> YtDlpUpdate.UpdaterOutcome.ALREADY_CURRENT
                            }
                        }
                    },
                    readOnDisk = { activeVersion() },
                    targetVersion = YTDLP_SCRIPT_VERSION,
                )
            } ?: YtDlpUpdate.Result(
                status = YtDlpUpdate.Status.FAILED,
                attempted = true,
                activeVersion = activeVersion(),
                source = "unknown",
                reason = "update timed out after ${timeoutMs / 1000}s",
            )
        } catch (t: Throwable) {
            // Belt and braces: nothing about an update may break the app.
            if (t is java.util.concurrent.CancellationException) throw t
            Log.w(TAG, "extractor update threw: ${YtDlpInit.causeChain(t)}")
            YtDlpUpdate.Result(
                status = YtDlpUpdate.Status.FAILED,
                attempted = true,
                activeVersion = activeVersion(),
                source = "unknown",
                reason = YtDlpInit.causeChain(t),
            )
        }

        // Only a non-failure records the marker, so a failed attempt is retried next
        // launch instead of being remembered as "done".
        if (result.status == YtDlpUpdate.Status.UPDATED || result.status == YtDlpUpdate.Status.ALREADY_CURRENT) {
            YtDlpUpdate.recordVersion(versionMarker(), result.activeVersion)
        }
        lastUpdate.set(result)
        Log.i(TAG, YtDlpUpdate.describeVersion(BUNDLED_YTDLP_VERSION, result.activeVersion, result.source))
        Log.i(TAG, "extractor update: status=${result.status} reason=${result.reason}")
        result
    }

    /** The most recent update outcome, for diagnostics. */
    fun lastUpdateResult(): YtDlpUpdate.Result? = lastUpdate.get()

    /**
     * Where the unpacked payload lives.
     *
     * Corrected against the library's bytecode: `yt-dlp/` sits directly under the
     * packages ROOT, not under `packages/`. Only `python`/`ffmpeg`/`aria2c` are
     * children of `packages/`. Getting this wrong made earlier diagnostics look
     * at an empty directory and conclude "nothing was unpacked".
     */
    fun ytDlpRoot(): File = File(appContext.noBackupFilesDir, "youtubedl-android")

    /** `…/youtubedl-android/packages` — python/ffmpeg/aria2c live here. */
    fun packagesDir(): File = File(ytDlpRoot(), "packages")

    /** `…/youtubedl-android/yt-dlp` — the script, next to `packages`, not inside. */
    fun ytDlpDir(): File = File(ytDlpRoot(), "yt-dlp")

    /**
     * Reports free space on the volume that will hold the unpacked payload.
     *
     * Callers should refuse to start when this is under [MIN_FREE_BYTES]: a
     * half-unzipped runtime is worse than a clean "not enough space" message,
     * because it fails later with an unrelated-looking error.
     */
    fun freeSpaceBytes(): Long = runCatching { appContext.noBackupFilesDir.usableSpace }.getOrDefault(-1L)

    fun hasEnoughSpace(): Boolean = YtDlpInit.hasEnoughSpace(freeSpaceBytes())



    /** Stage of the most recent init attempt; part of the diagnostic surface. */
    @Volatile
    var lastStage: String = STAGE_IDLE
        private set

    /**
     * Runs `-J` (JSON probe) for [url]. Returns the raw stdout so the mapping
     * stays in pure code ([YtDlpJson]) and this class stays about I/O.
     */
    suspend fun probe(url: String, timeoutMs: Long = PROBE_TIMEOUT_MS): ProbeOutcome = withContext(Dispatchers.IO) {
        when (val state = ensureReady()) {
            is InitState.Failed -> return@withContext ProbeOutcome.Failed(
                YtDlpFailure.Outcome.Unavailable(state.reason),
            )
            InitState.Ok -> Unit
        }
        // The library has no timeout parameter (execute takes a processId, not a
        // deadline), so the deadline is enforced here: on expiry the registered
        // process is destroyed, otherwise it would outlive the coroutine.
        val processId = "probe-${System.nanoTime()}"
        try {
            val request = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                // -J is what produces the JSON; without it yt-dlp prints its
                // human-readable progress log and the parser dies on the first
                // character ("unexpected 'g' at offset 1" — the 'g' of
                // "[generic]"). --skip-download alone only suppresses the media
                // transfer, it does not change the output format.
                addOption("-J")
                addOption("--skip-download")
            }
            val response: YoutubeDLResponse? = withTimeoutOrNull(timeoutMs) {
                YoutubeDL.getInstance().execute(request, processId, null)
            }
            if (response == null) {
                runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                ProbeOutcome.Failed(YtDlpFailure.Outcome.TimedOut(timeoutMs))
            } else if (response.exitCode == 0) {
                ProbeOutcome.Success(response.out ?: "")
            } else {
                val outcome = YtDlpFailure.Outcome.Exited(response.exitCode, response.err ?: "")
                triggerUpdateIfStale(outcome)
                ProbeOutcome.Failed(outcome)
            }
        } catch (t: Throwable) {
            // YoutubeDLException carries stderr as its message.
            val text = t.message ?: t.javaClass.simpleName
            val outcome = YtDlpFailure.Outcome.Exited(-1, text)
            triggerUpdateIfStale(outcome)
            ProbeOutcome.Failed(outcome)
        }
    }

    /**
     * Fetches a newer script when the failure looks like an outdated extractor.
     *
     * Two things this deliberately does **not** do:
     *
     *  - it does not change the returned failure. The judge answers "should we try to
     *    update?", not "what is wrong with this link" — the code stays whatever
     *    [YtDlpFailure.classify] said;
     *  - it does not retry the probe. A retry inside the failure path would double the
     *    latency of every genuinely broken link and could loop.
     */
    private suspend fun triggerUpdateIfStale(outcome: YtDlpFailure.Outcome) {
        val stderr = (outcome as? YtDlpFailure.Outcome.Exited)?.stderr ?: return
        // Logged unconditionally: without the tail, "did the new script change the
        // error?" is unanswerable after the fact, and that is exactly the question
        // that matters when judging whether an update worked.
        Log.i(TAG, "probe failed: ${YtDlpFailure.tail(stderr)}")
        if (!YtDlpFailure.looksLikeStaleExtractor(stderr)) return
        Log.i(TAG, "stale-extractor signal; attempting one update (error code unchanged)")
        runCatching { ensureExtractorCurrent(explicit = true) }
            .onFailure { Log.w(TAG, "update after stale signal failed: ${it.message}") }
    }

    sealed interface ProbeOutcome {
        data class Success(val json: String) : ProbeOutcome
        data class Failed(val outcome: YtDlpFailure.Outcome) : ProbeOutcome
    }

    /**
     * A [ProcessRunner] that downloads through the library instead of
     * `ProcessBuilder`.
     *
     * This matters: [YtDlpArgs.buildMergeArgs] returns yt-dlp's *arguments*
     * (`[url, --no-playlist, …]`), because the library owns the executable path
     * (it is `<packages>/python` plus `libpython.so`, not a PATH program). Handing
     * that list straight to `ProcessBuilder` tries to exec the URL and fails with a
     * useless exit code — observed on device as "yt-dlp 退出码 -1".
     *
     * `YoutubeDL.execute` also supplies `--ffmpeg-location` handling and the
     * Python environment, so it is the only correct way to run a merge download
     * here.
     *
     * [onProgress] must not be null-passed to the library: passing `null` crashes
     * it with an NPE inside `StreamProcessExtractor` the first time a `[download]`
     * line appears (a `-J` probe never produces one, which is why the probe path
     * survived). A real callback also gives us the transfer percentage for free.
     */
    fun downloadRunner(onProgress: (percent: Float, etaSeconds: Long) -> Unit = { _, _ -> }): ProcessRunner =
        ProcessRunner { argv ->
            val tokens = argv.toList()
            if (tokens.isEmpty()) {
                return@ProcessRunner ProcResult(-1, "", "empty yt-dlp argument list")
            }
            val url = tokens.first()
            try {
                val request = YoutubeDLRequest(url).apply {
                    // addCommands keeps option *pairs* intact (`-f` + value);
                    // splitting them into addOption(name, value) would mean
                    // re-parsing argv.
                    addCommands(tokens.drop(1))
                }
                val processId = "merge-${System.nanoTime()}"
                val callback = object : DownloadProgressCallback {
                    override fun onProgressUpdate(progress: Float, etaInSeconds: Long, line: String?) {
                        onProgress(progress, etaInSeconds)
                    }
                }
                val response = YoutubeDL.getInstance().execute(request, processId, callback)
                ProcResult(response.exitCode, response.out ?: "", response.err ?: "")
            } catch (t: Throwable) {
                // YoutubeDLException carries stderr as its message.
                ProcResult(-1, "", t.message ?: t.javaClass.simpleName)
            }
        }

    companion object {
        private const val TAG = "YtDlp"

        /** First init unpacks CPython; 90 s is generous but bounded. */
        const val INIT_TIMEOUT_MS = 90_000L

        /**
         * Unpacked payload is ~30.5 MB (CPython) + ~31.4 MB (ffmpeg) + 2.5 MB
         * (yt-dlp script); zips expand, so require ~200 MiB free before starting.
         * Refusing up front beats a half-unzipped runtime that fails later with an
         * unrelated-looking error.
         */
        const val MIN_FREE_BYTES = 200L * 1024 * 1024

        /** Stage markers: logcat is the only progress channel (the library logs nothing). */
        const val STAGE_IDLE = "idle"
        const val STAGE_FFMPEG = "ffmpeg"
        const val STAGE_PYTHON = "python"
        const val STAGE_DONE = "done"
        const val STAGE_TIMEOUT = "timeout"

        /** Metadata probe; YouTube over a TUN proxy answers in a few seconds. */
        const val PROBE_TIMEOUT_MS = 60_000L

        /**
         * Version of the script shipped in `res/raw/ytdlp`.
         *
         * Read out of the artifact, not remembered: `res/raw/ytdlp` is a Python
         * zipapp (shebang + appended ZIP); extracting its payload and reading
         * `yt_dlp/version.py` yields `__version__ = '2022.09.01'`. Used as the
         * baseline that [YtDlpUpdate.versionSource] compares against, so
         * "still on the bundled script" is decided by evidence.
         */
        const val BUNDLED_YTDLP_VERSION = "2022.09.01"

        /** Written only after a successful update; its presence suppresses re-downloads. */
        private const val VERSION_MARKER = ".ytdlp-version"

        /**
         * The update is a ~3 MB download, so it gets a real deadline: the library's
         * `updateYoutubeDL` has none, same as `init`.
         */
        const val UPDATE_TIMEOUT_MS = 90_000L

        /**
         * yt-dlp release to install: **2024.08.06**.
         *
         * Declared before [SCRIPT_URL] because that URL interpolates it — Kotlin
         * requires a constant to be initialised before it is referenced.
         *
         * Pinned, and deliberately older than "latest". The bundled `youtubedl-android
         * 0.14.0` unpacks CPython **3.8** (device path:
         * `packages/python/usr/lib/python3.8/`), and each yt-dlp zipapp refuses to run
         * on an interpreter older than the version its `yt_dlp/__init__.py` names:
         *
         * | tag | guard in `yt_dlp/__init__.py` |
         * |---|---|
         * | 2022.09.01 (bundled) | none |
         * | 2024.08.06 | `sys.version_info < (3, 8)` |
         * | 2024.09.27 | `sys.version_info < (3, 8)` |
         * | **2024.10.22** | `sys.version_info < (3, 8)` ← newest 3.8-compatible |
         * | 2024.11.04 | `sys.version_info < (3, 9)` |
         * | 2024.12.13 | `sys.version_info < (3, 9)` |
         * | 2025.01.15 | `sys.version_info < (3, 9)` |
         *
         * Measured by downloading each asset, stripping the zipapp's shebang prefix and
         * reading that file out of the embedded ZIP — not from changelogs. t34 proved
         * the consequence of floating: `latest` installed fine and then failed at
         * import, which broke **every** site, not just YouTube.
         *
         * `2024.10.22` is the true newest 3.8-compatible release and is what this pin
         * targets: eight extractors and two-and-a-half months newer than 2024.08.06,
         * with the same interpreter requirement. Bumping it further is a one-line
         * change that the install-time gate in [installScriptDirect] validates against
         * the candidate's own bytes, so a wrong pin fails closed instead of bricking
         * the app the way t34's `latest` did.
         */
        const val YTDLP_SCRIPT_VERSION = "2024.10.22"

        /**
         * Release asset, pinned to a tag — **not** `latest`.
         *
         * Measured on the target device (2026-12-10): `github.com` answers **200**
         * for release assets, while `api.github.com/repos/yt-dlp/yt-dlp/releases/latest`
         * — the endpoint the bundled updater is compiled against (`javap -constants`)
         * — answers **403**. So the asset is fetched directly.
         *
         * The tag is pinned because "latest" is not a version, it is a moving target
         * that has already moved past this runtime.
         */
        const val SCRIPT_URL =
            "https://github.com/yt-dlp/yt-dlp/releases/download/$YTDLP_SCRIPT_VERSION/yt-dlp"

        /**
         * Redirects to `/releases/tag/<version>`; used only to name the release.
         */
        const val RELEASES_PAGE = "https://github.com/yt-dlp/yt-dlp/releases/tag/$YTDLP_SCRIPT_VERSION"

        /** The real asset is ~3 MB; anything far below that is an error page. */
        private const val MIN_SCRIPT_BYTES = 500_000L

        /** `--version` is a local exec after init; it should answer immediately. */
        const val VERSION_TIMEOUT_MS = 20_000L

        /** Formats we are willing to hand to the download engine. */
        val ALLOWED_EXTENSIONS = setOf("mp4", "webm", "m4a", "mp3")
    }
}

/**
 * Pure mapping from yt-dlp's `-J` object to renditions.
 *
 * Kept separate from [YtDlpProvider] so it can be unit-tested against captured
 * JSON without a device (and so the quality rules are checkable by eye).
 * `quality` uses the SHORT side, matching the contract (a 2160x3050 rendition is
 * quality 2160, not 3050).
 */
/**
 * Whether a rendition has a given track — with "we were not told" as its own answer.
 *
 * This exists because the previous boolean conflated two very different facts, and
 * the conflation was visible to users:
 *
 * ```
 * {"format_id":"mp4","vcodec":null,"video_ext":"mp4","audio_ext":"none"}
 * ```
 *
 * For a generic direct URL yt-dlp does not probe streams, so `acodec` is absent and
 * `audio_ext` is `"none"` — meaning *"not detected"*. Reading that as *"no audio"*
 * labelled a file with two AAC tracks as "无音轨" and made the download stage try
 * `mp4+ba` (a merge that cannot succeed) before falling back.
 *
 * The distinguishing rule: an explicit `acodec == "none"` means the library probed
 * and found none — that is [ABSENT]. A null codec with `ext == "none"` means it
 * never looked — that is [UNKNOWN]. They must not be merged.
 */
enum class TrackPresence {
    PRESENT,
    ABSENT,
    UNKNOWN,
    ;

    companion object {
        /**
         * @param codec the `vcodec`/`acodec` field (null when yt-dlp omitted it)
         * @param ext the `video_ext`/`audio_ext` field (`"none"` when not detected)
         */
        fun of(codec: String?, ext: String?): TrackPresence = when {
            // The library probed and reported a real codec.
            codec != null && codec != "none" -> PRESENT
            // The library probed and explicitly said there is none.
            codec == "none" -> ABSENT
            // No codec, but the container says this stream exists.
            ext != null && ext != "none" -> PRESENT
            // No codec and ext says "none": the extractor never inspected it, so
            // we know nothing. Not the same as ABSENT.
            else -> UNKNOWN
        }
    }
}

object YtDlpJson {

    /** One rendition, already normalised. */
    data class Rendition(
        val label: String,
        val url: String,
        val ext: String,
        val width: Int?,
        val height: Int?,
        val bytes: Long?,
        val vcodec: String?,
        val acodec: String?,
        /** Three-state: an unprobed generic URL is UNKNOWN, not ABSENT. */
        val videoPresence: TrackPresence,
        val audioPresence: TrackPresence,
        /**
         * Headers yt-dlp says the media URL needs.
         *
         * Not optional decoration: media CDNs reject a request without the
         * `User-Agent`/`Referer` the extractor used, answering 403. The manifest
         * is the only place that knowledge exists, so dropping it here means the
         * transfer stage fails on URLs that work fine inside yt-dlp.
         */
        val httpHeaders: Map<String, String> = emptyMap(),
        /** `format_note` as reported, kept for labelling and HD hints. */
        val formatNote: String? = null,
        /**
         * yt-dlp's `format_id`.
         *
         * Needed so the *chosen* rendition can be expressed as a `-f` selector.
         * Without it the download stage could only use "best", which made the
         * quality picker a silent no-op on this provider.
         */
        val formatId: String? = null,
    ) {
        val quality: Int? get() = listOfNotNull(width, height).minOrNull()

        /** Convenience: definitely has video. UNKNOWN is not "has". */
        val hasVideo: Boolean get() = videoPresence == TrackPresence.PRESENT

        /** Convenience: definitely has audio. UNKNOWN is not "has". */
        val hasAudio: Boolean get() = audioPresence == TrackPresence.PRESENT

        /**
         * True only when the provider itself said "HD"/"high definition".
         *
         * A height threshold would be our guess, and the contract forbids
         * inventing evidence: without a note we report false and let the measured
         * pass fill the truth in.
         */
        val isHdHint: Boolean get() = formatNote?.contains("HD", ignoreCase = true) == true
    }

    private val PICTURE_EXT = setOf("jpg", "jpeg", "png", "webp")

    fun parse(json: String): List<Rendition> {
        // The input is another program's stdout, so "not JSON" is an expected
        // state, not an exceptional one: a warning on stderr, a truncated pipe,
        // or a yt-dlp invocation missing -J all land here. Parsing is the trust
        // boundary for that text, so it degrades to "no renditions" instead of
        // propagating a parse error into whatever coroutine happens to call it.
        val root = try {
            JsonParser.parse(json) as? J.Obj ?: return emptyList()
        } catch (t: JsonParseException) {
            return emptyList()
        }
        val formats = (root.map["formats"] as? J.Arr)?.items ?: return emptyList()
        val out = ArrayList<Rendition>(formats.size)
        for (item in formats) {
            val f = item as? J.Obj ?: continue
            val url = f.str("url") ?: continue
            val ext = (f.str("ext") ?: "mp4").lowercase()
            if (ext in PICTURE_EXT) continue
            if (ext !in YtDlpProvider.ALLOWED_EXTENSIONS) continue
            val vcodec = f.str("vcodec")
            val acodec = f.str("acodec")
            // yt-dlp reports stream *presence* through video_ext/audio_ext, and
            // only fills vcodec/acodec when it actually probed the streams.
            // Generic direct URLs (and anything resolved with --skip-download,
            // which is exactly what the probe uses) come back with
            // `vcodec: null` but `video_ext: "mp4"` — trusting vcodec alone
            // mislabels a video as audio-only.
            //
            // Crucially, `audio_ext: "none"` on such a format means "not
            // detected", not "no audio": the same file was observed on device
            // carrying two AAC tracks while the UI said 无音轨. TrackPresence
            // keeps "we were not told" separate from "we were told none".
            val videoExt = f.str("video_ext")
            val audioExt = f.str("audio_ext")
            val videoPresence = TrackPresence.of(vcodec, videoExt)
            val audioPresence = TrackPresence.of(acodec, audioExt)
            out += Rendition(
                label = buildLabel(f, ext, videoPresence, audioPresence),
                url = url,
                ext = ext,
                width = f.int("width"),
                height = f.int("height"),
                bytes = f.long("filesize") ?: f.long("filesize_approx"),
                vcodec = vcodec,
                acodec = acodec,
                videoPresence = videoPresence,
                audioPresence = audioPresence,
                httpHeaders = headersOf(f),
                formatNote = f.str("format_note"),
                formatId = f.str("format_id"),
            )
        }
        return out
    }

    /**
     * Reads `http_headers` from one format object.
     *
     * Kept permissive (string values only, no filtering of "sensitive" keys):
     * the correct set differs per site and yt-dlp already decided what the CDN
     * needs. Blank values are dropped because an empty header value is rejected
     * by OkHttp.
     */
    private fun headersOf(f: J.Obj): Map<String, String> {
        val raw = f.map["http_headers"] as? J.Obj ?: return emptyMap()
        val out = LinkedHashMap<String, String>(raw.map.size)
        for ((k, v) in raw.map) {
            val s = (v as? J.Str)?.value
            if (!s.isNullOrBlank()) out[k] = s
        }
        return out
    }

    /**
     * A label that says what the thing actually is — and says plainly when we do
     * not know.
     *
     * Three distinct claims, because they are three distinct facts:
     *
     *  - audio ABSENT  → "无音轨·下载时自动合并". We know the merge will supply it,
     *    so promising that is honest.
     *  - audio UNKNOWN → "音轨未知". The extractor never probed. Claiming "无音轨"
     *    here is what made the UI contradict ffprobe on a real device (the file had
     *    two AAC tracks), and claiming "自动合并" would promise an action we are
     *    not going to take — UNKNOWN does not add `+ba`.
     *  - audio PRESENT → no suffix; it is a complete file.
     *
     * The plugin labels a definite video-only rendition `video-only`; the wording is
     * localised, the meaning is identical.
     */
    private fun buildLabel(
        f: J.Obj,
        ext: String,
        video: TrackPresence,
        audio: TrackPresence,
    ): String {
        val height = f.int("height")
        val note = f.str("format_note")
        if (video == TrackPresence.ABSENT) return "Download Audio (纯音频)"
        val res = when {
            height != null -> "${height}p"
            !note.isNullOrBlank() -> note
            else -> ext
        }
        return when (audio) {
            TrackPresence.PRESENT -> "Download Video ($res)"
            TrackPresence.ABSENT -> "Download Video ($res, 无音轨·下载时自动合并)"
            // No merge promise: UNKNOWN does not trigger `+ba`.
            TrackPresence.UNKNOWN -> "Download Video ($res, 音轨未知)"
        }
    }
}
