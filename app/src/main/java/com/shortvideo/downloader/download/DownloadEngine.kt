package com.shortvideo.downloader.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.FfmpegLocator
import com.shortvideo.downloader.core.Magic
import com.shortvideo.downloader.core.MergeEngine
import com.shortvideo.downloader.core.MergeOutcome
import com.shortvideo.downloader.core.Probers
import com.shortvideo.downloader.core.YtDlpProvider
import com.shortvideo.downloader.core.Text
import java.io.File
import kotlin.math.roundToInt
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The transfer + landing engine (stages 2 and 3 of the five-stage pipeline).
 *
 * Rules it implements, each because breaking them produces a specific bug:
 *  * freshness gate *before the first byte* — a signed URL past `exp` never works;
 *  * HTTP Range resume, so a dropped Wi-Fi connection costs seconds not megabytes;
 *  * at most 5 redirects, counted manually (a redirect loop must terminate);
 *  * magic-number verification — 200 OK + size>0 is NOT proof of media;
 *  * `.part` file + atomic rename, so a half-written file is never presented;
 *  * publish through MediaStore.Downloads on API 29+, public Downloads dir on 26-28.
 *
 * It never re-resolves anything itself: a 403/410 raises [HttpStatusException]
 * so the caller re-resolves (CONTRACT.md §4.3). Downloading never re-resolves,
 * resolving never downloads — the stages stay separated.
 */
class DownloadEngine(
    private val context: Context,
    /**
     * Injectable so the retry rule can be asserted without a device: the shape of
     * "a transport failure is asked again" is what must be pinned, and that cannot
     * be observed by reading the flag next to [buildDownloadClient].
     */
    private val clientOverride: OkHttpClient? = null,
) {

    /**
     * P2 access for the merge path. Lazily created because constructing it is
     * cheap but initialising it is not: the first [YtDlpProvider.ensureReady]
     * unpacks a CPython runtime, and that must only happen when a yt-dlp download
     * is actually requested.
     */
    private val ytDlpProvider by lazy { YtDlpProvider(context.applicationContext) }

    /**
     * One progress tick.
     *
     * [percent] exists because some transports know a fraction but **not** byte
     * counts. yt-dlp's callback reports `0..100` and nothing else, so the old code
     * filled [bytes]/[total] with invented numbers (`pct*100` / a hard-coded
     * `10_000`) and the notification rendered "45% 4.4 KB/9.8 KB" for a file that
     * might be 50 MB. The percentage was right; the sizes were fiction.
     *
     * "Only a percentage is known" is therefore a first-class state, not something
     * to fake. Renderers must show `45%` and print no byte figures at all.
     */
    class Progress(
        val bytes: Long,
        val total: Long?,
        val bytesPerSecond: Long,
        /** Set only when the transport reports a fraction but no byte counts. */
        val percent: Int? = null,
    )

    class Completed(
        val bytes: Long,
        val sha256: String,
        val magic: List<Magic.Hit>,
        val httpStatus: Int,
        val contentType: String?,
        val declaredLength: Long?,
        val width: Int?,
        val height: Int?,
        val durationS: Double?,
        val landing: String,
        val displayName: String,
        val redirects: Int,
    )

    class ExpiredException(message: String) : Exception(message)
    class CanceledException : Exception("canceled by user")
    class HttpStatusException(val status: Int) : Exception("HTTP $status from gateway")
    class VerifyException(message: String) : Exception(message)

    /**
     * A redirect chain that is broken or too long.
     *
     * An [IOException] so it still reads as a transport problem to callers, but
     * explicitly **not** retryable: asking again gets the same Location header and
     * the same dead end, only later.
     */
    class BrokenRedirectException(message: String) : IOException(message)

    private val client: OkHttpClient = clientOverride ?: buildDownloadClient()

    suspend fun download(
        asset: Asset,
        taskId: String,
        onProgress: (Progress) -> Unit,
        isCanceled: () -> Boolean,
    ): Completed = withContext(Dispatchers.IO) {
        // ---- freshness gate: before the first byte, not after the failure ----
        asset.expiresAt?.let { exp ->
            val at = Text.parseIso(exp)
            if (at != null && at <= System.currentTimeMillis()) {
                throw ExpiredException("signed URL expired at $exp; re-resolve, do not retry it")
            }
        }

        val partDir = File(context.filesDir, "dl").apply { mkdirs() }
        val part = File(partDir, "$taskId.part")
        var offset = if (part.exists()) part.length() else 0L

        var opened = openWithRedirects(asset, offset)
        var response = opened.first
        var redirects = opened.second

        // 416 means the server thinks there is nothing left to send: the .part
        // is either complete or bogus. Verify what is on disk instead of guessing.
        if (response.code == 416) {
            if (part.length() > 0) {
                val hits = magicOf(part)
                if (Magic.looksLikeMedia(hits)) {
                    return@withContext finish(part, asset, 206, null, null, hits, redirects, isCanceled)
                }
            }
            part.delete()
            offset = 0
            opened = openWithRedirects(asset, 0)
            response = opened.first
            redirects = opened.second
        }

        if (response.code == 403 || response.code == 410) {
            response.close()
            // The only valid reaction to a dead signed URL is a fresh resolve.
            throw HttpStatusException(response.code)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw HttpStatusException(code)
        }

        val body = response.body ?: throw IOException("empty response body")
        val contentType = response.header("Content-Type")
        val declared = response.header("Content-Length")?.toLongOrNull()

        // 206 = resume accepted. 200 = the server ignored Range, so start over;
        // appending a full body onto a partial file would corrupt it silently.
        val append = response.code == 206 && offset > 0
        val total: Long? = if (response.code == 206) {
            parseContentRangeTotal(response.header("Content-Range")) ?: declared?.plus(offset)
        } else {
            declared
        }
        if (!append && part.exists()) part.delete()
        val startBytes = if (append) offset else 0L

        var written = startBytes
        var lastEmit = 0L
        var windowStart = lastEmit
        var windowBytes = written
        var speed = 0L

        RandomAccessFile(part, "rw").use { raf ->
            raf.seek(if (append) startBytes else 0)
            if (!append) raf.setLength(0)
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (isCanceled()) throw CanceledException()
                    val n = input.read(buf)
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    written += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 200) {
                        val dt = now - windowStart
                        if (dt > 0) {
                            speed = ((written - windowBytes) * 1000.0 / dt).toLong()
                            windowStart = now
                            windowBytes = written
                        }
                        lastEmit = now
                        onProgress(Progress(written, total, speed))
                    }
                }
                raf.fd.sync()
            }
        }
        onProgress(Progress(written, total, speed))
        response.close()

        val hits = magicOf(part)
        finish(part, asset, 200, contentType, declared, hits, redirects, isCanceled)
    }

    // ---- landing -----------------------------------------------------------

    private fun finish(
        part: File,
        asset: Asset,
        httpStatus: Int,
        contentType: String?,
        declaredLength: Long?,
        hits: List<Magic.Hit>,
        redirects: Int,
        isCanceled: () -> Boolean,
    ): Completed {
        // A 200 OK carrying an error page is the failure mode that matters most.
        if (!Magic.looksLikeMedia(hits)) {
            part.delete()
            throw VerifyException(
                "response is not media: ${hits.joinToString { it.name }} (${hits.size} signature hit(s))",
            )
        }
        val bytes = part.length()
        if (bytes <= 0L) {
            part.delete()
            throw VerifyException("downloaded 0 bytes")
        }
        if (isCanceled()) throw CanceledException()

        val sha256 = sha256Of(part)
        val probe = probe(part, asset.ext)

        // Land it. Chrome/Downloads/users all expect a real Downloads entry, and
        // on API 29+ writing there requires MediaStore rather than a file path.
        val displayName = uniqueDisplayName(asset.suggestedFilename)
        val landing = publish(part, displayName, mimeFor(asset.ext))

        // .part -> gone: the atomic step is "the published entry exists", so the
        // scratch file must not survive a successful publish.
        part.delete()

        return Completed(
            bytes = bytes,
            sha256 = sha256,
            magic = hits,
            httpStatus = httpStatus,
            contentType = contentType,
            declaredLength = declaredLength,
            width = probe.first,
            height = probe.second,
            durationS = probe.third,
            landing = landing,
            displayName = displayName,
            redirects = redirects,
        )
    }

    /**
     * Downloads a page URL through yt-dlp and merges DASH streams.
     *
     * Separate from [download] on purpose: that path takes a *signed media URL*
     * and does an HTTP GET, while this one hands a *page URL* to yt-dlp, which
     * resolves and fetches by itself. Reusing the HTTP path would be wrong — the
     * signed-URL freshness gate does not apply to a page URL.
     *
     * The artifact is verified twice before it can reach the destination:
     * magic number (container taken from the bytes, so webm is accepted) and
     * ffprobe stream inventory (video AND audio). A video-only result is
     * rejected — that is the silent-video failure mode DASH merging exists to
     * prevent.
     */
    suspend fun downloadViaYtDlp(
        pageUrl: String,
        suggestedName: String,
        taskId: String,
        /**
         * `-f` selector for the rendition the user actually picked.
         *
         * Defaults to "best" only for callers that have no pick; passing the known
         * pick is what makes the quality panel meaningful on this provider.
         */
        selector: String = com.shortvideo.downloader.core.YtDlpArgs.DEFAULT_FORMAT,
        /**
         * Streams this download must produce, derived from the picked rendition.
         *
         * Defaults to a complete file; an audio-only pick must pass
         * [com.shortvideo.downloader.core.ExpectedStreams.AUDIO_ONLY] or the
         * verification step rejects the correct result for lacking video.
         */
        expected: com.shortvideo.downloader.core.ExpectedStreams =
            com.shortvideo.downloader.core.ExpectedStreams.AUDIO_VIDEO,
        onProgress: (Progress) -> Unit,
        isCanceled: () -> Boolean,
    ): Completed = withContext(Dispatchers.IO) {
        val scratch = File(File(context.filesDir, "dl").apply { mkdirs() }, taskId)
        if (!scratch.exists() && !scratch.mkdirs()) throw VerifyException("cannot create $scratch")
        try {
            onProgress(Progress(0, null, 0))
            // ffmpeg and ffprobe are located differently (facade vs native lib);
            // asking the locator for both avoids the "ffprobe missing" dead end
            // that made every merge look like a verification failure.
            val bins = FfmpegLocator.resolveBinaries(
                // The facade unpacks under noBackupFilesDir, not filesDir.
                unpackRoots = listOf(context.noBackupFilesDir, context.filesDir),
                filesDir = context.filesDir,
                nativeLibDir = context.applicationInfo.nativeLibraryDir?.let { File(it) },
            )
            // ffmpeg/ffprobe are PIE executables with no RPATH, so their NEEDED
            // libraries must be found via LD_LIBRARY_PATH. Omitting this is what
            // made the first device run report "缺少探测输出".
            val spawnEnv = FfmpegLocator.spawnEnv(context.noBackupFilesDir)
            val processRunner = MergeEngine.processRunner(spawnEnv)
            val engine = MergeEngine(
                // yt-dlp must run through the library (it owns the Python
                // executable); ffmpeg/ffprobe are ordinary binaries, so they use
                // ProcessBuilder with the library path above.
                runner = ytDlpProvider.downloadRunner { pct, _ ->
                    // Only the fraction is real here. Reporting invented byte
                    // counts made the notification claim "4.4 KB/9.8 KB" for a
                    // file of arbitrary size; percent alone is the truth.
                    onProgress(
                        Progress(
                            bytes = 0,
                            total = null,
                            bytesPerSecond = 0,
                            percent = pct.roundToInt().coerceIn(0, 100),
                        ),
                    )
                },
                // ffprobe first (structured, contract-shaped), ffmpeg stderr as
                // fallback only if ffprobe cannot start.
                prober = Probers.preferred(bins.ffprobe, bins.ffmpeg, processRunner),
                ffmpegLocation = bins.ffmpeg,
            )
            val dest = File(scratch, suggestedName)
            if (isCanceled()) throw CanceledException()
            val outcome = engine.run(pageUrl, dest, selector, expected)
            if (isCanceled()) throw CanceledException()

            val ok = outcome as? MergeOutcome.Ok
                ?: throw VerifyException(
                    (outcome as? MergeOutcome.Failed)?.reason ?: "yt-dlp merge failed",
                )

            val hits = magicOf(ok.path)
            val sha256 = sha256Of(ok.path)
            val probe = probe(ok.path, ok.ext)
            val displayName = uniqueDisplayName(
                suggestedName.substringBeforeLast('.', suggestedName) + "." + ok.ext,
            )
            val landing = publish(ok.path, displayName, mimeFor(ok.ext))
            ok.path.delete()

            Completed(
                bytes = ok.bytes,
                sha256 = sha256,
                magic = hits,
                httpStatus = 0, // no HTTP status: yt-dlp owns the transfer
                contentType = null,
                declaredLength = ok.bytes,
                width = probe.first,
                height = probe.second,
                durationS = probe.third,
                landing = landing,
                displayName = displayName,
                redirects = 0,
            )
        } finally {
            runCatching { scratch.deleteRecursively() }
        }
    }

    private fun publish(src: File, displayName: String, mime: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore refused the insert (no Downloads collection)")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out, 64 * 1024) }
                } ?: throw IOException("cannot open output stream for $uri")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri.toString()
        }

        // API 26-28: the public Downloads directory, then tell the media scanner.
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
        val target = File(dir, displayName)
        val tmp = File(dir, "$displayName.part")
        src.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("cannot rename into ${target.path}")
        }
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
        return target.absolutePath
    }

    /** MediaStore silently renames on collision; we make the name deterministic instead. */
    private fun uniqueDisplayName(name: String): String {
        var candidate = name
        var n = 1
        while (exists(candidate) && n < 100) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot > 0) {
                "${name.substring(0, dot)} ($n)${name.substring(dot)}"
            } else {
                "$name ($n)"
            }
            n++
        }
        return candidate
    }

    private fun exists(displayName: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf(displayName, "${Environment.DIRECTORY_DOWNLOADS}%"),
                null,
            )?.use { it.count > 0 } ?: false
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(dir, displayName).exists()
        }
    }

    // ---- helpers -----------------------------------------------------------

    /** Manual redirect accounting: a redirect loop must terminate, so the cap is explicit. */
    /**
     * Opens the asset, following at most [MAX_REDIRECTS] hops, retrying a
     * transport failure with a **fresh call**.
     *
     * The retry is here, not in OkHttp, because `retryOnConnectionFailure` covers
     * only *connection* failures — a pooled socket the peer already closed, a route
     * that cannot be reached. It does not cover the shape this app actually hit:
     * the peer accepts the connection and never sends a byte, which ends in
     * `SocketTimeoutException` after readTimeout. No client flag changes that;
     * only asking again does. See [withTransportRetry] and
     * `DownloadClientBehaviourTest`.
     *
     * Retrying is safe because nothing has been written yet: the `.part` file is
     * untouched until [download] starts streaming, and `Range` makes the next
     * attempt resume rather than restart.
     */
    private fun openWithRedirects(asset: Asset, offset: Long): Pair<okhttp3.Response, Int> =
        withTransportRetry(
            attempts = OPEN_ATTEMPTS,
            gapMs = OPEN_RETRY_GAP_MS,
            sleep = { Thread.sleep(it) },
            // A broken redirect chain returns the same Location next time; retrying
            // it only delays the report. Everything else that surfaces as an
            // IOException here is transport-level and worth one more call.
            isRetryable = { e -> e !is BrokenRedirectException },
        ) { openOnce(asset, offset) }

    private fun openOnce(asset: Asset, offset: Long): Pair<okhttp3.Response, Int> {
        var url = asset.url
        var hops = 0
        while (true) {
            val builder = Request.Builder().url(url).get()
            for ((k, v) in asset.headers) builder.header(k, v)
            if (offset > 0) builder.header("Range", "bytes=$offset-")
            val response = client.newCall(builder.build()).execute()
            if (response.code in REDIRECT_CODES) {
                val location = response.header("Location")
                val next = location?.let { response.request.url.resolve(it) }
                response.close()
                hops++
                if (hops > MAX_REDIRECTS || next == null) {
                    throw BrokenRedirectException(
                        "redirect chain broken or longer than $MAX_REDIRECTS hops (at $url)",
                    )
                }
                url = next.toString()
                continue
            }
            return response to hops
        }
    }

    private fun magicOf(file: File): List<Magic.Hit> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return file.inputStream().use { input ->
            val head = ByteArray(64)
            val n = input.read(head)
            Magic.detect(if (n <= 0) ByteArray(0) else head.copyOf(n))
        }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** @return width, height, duration (seconds), whatever the container reports. */
    private fun probe(file: File, ext: String): Triple<Int?, Int?, Double?> {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            Triple(w, h, ms?.let { it / 1000.0 })
        } catch (e: Exception) {
            Triple(null, null, null)
        } finally {
            try {
                mmr.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        // Content-Range: bytes 1024-2047/2048
        val slash = header?.lastIndexOf('/') ?: return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun mimeFor(ext: String): String = when (ext) {
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    internal companion object {
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /**
         * How many times a transport failure may be retried before the download is
         * reported as failed. Two attempts total: enough for the stale-socket case
         * (one fresh connection), not an open-ended loop.
         */
        const val OPEN_ATTEMPTS = 2

        /** 1100 ms, the same floor §7 puts on request spacing — see MIN_REQUEST_GAP_MS. */
        const val OPEN_RETRY_GAP_MS = 1_100L
    }
}

/**
 * The HTTP client used to pull media bytes.
 *
 * Kept as a named function so the settings are assertable: this client's flags
 * decide whether a dead connection is recoverable, and that is not something a
 * reader of the call site can verify by eye. `backend-tests` pins them.
 *
 * `retryOnConnectionFailure(true)` is OkHttp's default and is **deliberately not
 * disabled**: while it was off, a pooled socket that the peer had already closed
 * was still reused, no byte ever came back, and the only thing that ended the
 * request was readTimeout(30s) — surfaced to the user as "网络不可达 / timeout".
 * Measured on device: one douyin post's two resources are downloaded through this
 * one client, so the mp4 completed while the mp3 sat on a stale socket and failed.
 *
 * The retry is transport-level: it happens only before a response arrives, so it
 * cannot append duplicate bytes to the file being written. Redirects stay manual
 * (`followRedirects(false)`) because each hop is counted and bounded.
 */
internal fun buildDownloadClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS) // a big file may legitimately take long
    .followRedirects(false) // redirects are counted by hand: max 5
    .followSslRedirects(false)
    .retryOnConnectionFailure(true)
    .build()
