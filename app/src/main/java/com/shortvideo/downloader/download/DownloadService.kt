package com.shortvideo.downloader.download

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.shortvideo.downloader.App
import com.shortvideo.downloader.MainActivity
import com.shortvideo.downloader.R
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.ProviderId
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.core.ResolveOutcome
import com.shortvideo.downloader.data.DownloadTask
import com.shortvideo.downloader.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Foreground service that owns the transfer work.
 *
 * Why a service and not the ViewModel: rotating the device, opening the
 * notification shade or leaving the app must not cancel a 2.5 MB transfer, and
 * the OS kills background processes. A `dataSync` foreground service is the
 * mechanism that keeps the work legitimate on API 26 -> 36.
 *
 * The service is dumb about UI state: it reads the queue from [DownloadCenter]
 * and writes results back there. The Activity observes the same object, so
 * progress and "download finished" are visible without the service talking to
 * the UI directly.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DownloadCenter.attach(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val id = intent?.getStringExtra(EXTRA_TASK_ID)

        when (action) {
            ACTION_CANCEL -> {
                if (id != null) DownloadCenter.cancel(id)
            }
            ACTION_RETRY -> {
                if (id != null) DownloadCenter.retry(id)
            }
        }

        if (!DownloadCenter.hasQueued() && DownloadCenter.activeCount() == 0) {
            // Nothing left: do not keep a foreground service (and its
            // notification) alive for no reason.
            stopSelf(startId)
            return START_NOT_STICKY
        }

        ensureForeground()
        startWorker()
        return START_NOT_STICKY
    }

    private fun ensureForeground() {
        val notification = progressNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
        }
    }

    private fun startWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            try {
                while (DownloadCenter.hasQueued()) {
                    val batch = ArrayList<DownloadTask>()
                    val want = DownloadCenter.concurrency.value.coerceAtLeast(1)
                    repeat(want) { DownloadCenter.takeNext()?.let { batch.add(it) } }
                    if (batch.isEmpty()) break
                    batch.map { task -> async { execute(task) } }.awaitAll()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (!DownloadCenter.hasQueued() && DownloadCenter.activeCount() == 0) {
                        ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private suspend fun execute(task: DownloadTask) {
        DownloadCenter.markRunning(task)
        updateNotification(task)

        // The URL is memory-only by design, so a task picked up after a restart
        // (or after the process was recreated) has to re-resolve. That is the
        // contract's rule anyway: resolve -> transfer immediately, never reuse.
        var asset: Asset? = DownloadCenter.tookAsset(task.id)
        if (asset == null) {
            when (val refetch = refetch(task)) {
                is Refetch.Err -> {
                    DownloadCenter.fail(task, refetch.code.wire, refetch.message)
                    notifyFinished(task.id)
                    DownloadCenter.release(task)
                    return
                }
                is Refetch.Ok -> asset = refetch.asset
            }
        }

        var reResolved = asset == null
        var current: Asset = asset!!

        try {
            while (true) {
                try {
                    // Provider decides the transfer path, not the container.
                    //
                    // A yt-dlp rendition is a *page-level* URL whose 1080p+ media
                    // lives as separate DASH streams; a plain HTTP GET would fetch
                    // one of them and land a silent video. The merge pipeline
                    // re-runs yt-dlp with `-f bv*+ba/b`, muxes, and only then
                    // verifies (magic number + ffprobe video&audio) before the
                    // atomic rename. A signed gateway URL keeps the range-capable
                    // HTTP path.
                    val fromYtDlp = current.provider == ProviderId.YT_DLP.wire ||
                        (task.provider == ProviderId.YT_DLP.wire)
                    val done = if (fromYtDlp) {
                        DownloadCenter.setPhase(task, DownloadCenter.Phase.VERIFY)
                        App.engine.downloadViaYtDlp(
                            pageUrl = task.pageUrl,
                            suggestedName = current.suggestedFilename,
                            taskId = task.id,
                            // Honour the picked rendition: without this the
                            // merge stage always ran "best", so choosing 720p
                            // silently downloaded whatever bv*+ba resolved to,
                            // and choosing audio-only downloaded a video.
                            selector = current.ytDlpPick?.selector
                                ?: com.shortvideo.downloader.core.YtDlpArgs.DEFAULT_FORMAT,
                            // An audio-only pick legitimately has no video track;
                            // demanding one unconditionally rejected a correct
                            // result every time. UNKNOWN presence is not required
                            // either — we do not reject a file for a stream we
                            // never verified.
                            expected = com.shortvideo.downloader.core.ExpectedStreams.forPick(
                                video = current.ytDlpPick?.videoPresence
                                    ?: com.shortvideo.downloader.core.TrackPresence.PRESENT,
                                audio = current.ytDlpPick?.audioPresence
                                    ?: com.shortvideo.downloader.core.TrackPresence.ABSENT,
                            ),
                            onProgress = { p ->
                                DownloadCenter.progress(task, p, DownloadCenter.Phase.TRANSFER)
                                updateNotification(task)
                            },
                            isCanceled = { DownloadCenter.isCanceled(task.id) },
                        )
                    } else {
                        App.engine.download(
                            asset = current,
                            taskId = task.id,
                            onProgress = { p ->
                                DownloadCenter.progress(task, p, DownloadCenter.Phase.TRANSFER)
                                updateNotification(task)
                            },
                            isCanceled = { DownloadCenter.isCanceled(task.id) },
                        )
                    }
                    DownloadCenter.complete(task, done)
                    notifyFinished(task.id)
                    break
                } catch (e: DownloadEngine.CanceledException) {
                    DownloadCenter.canceled(task)
                    break
                } catch (e: DownloadEngine.ExpiredException) {
                    // CONTRACT.md §4.3: an expired signature is re-resolve, never retry.
                    if (reResolved) {
                        DownloadCenter.fail(task, ErrorCode.URL_EXPIRED.wire, e.message ?: "URL expired")
                        notifyFinished(task.id)
                        break
                    }
                    reResolved = true
                    DownloadCenter.setPhase(task, DownloadCenter.Phase.VERIFY)
                    when (val refetch = refetch(task)) {
                        is Refetch.Err -> {
                            DownloadCenter.fail(task, refetch.code.wire, refetch.message)
                            notifyFinished(task.id)
                            break
                        }
                        is Refetch.Ok -> current = refetch.asset
                    }
                } catch (e: DownloadEngine.HttpStatusException) {
                    val dead = e.status == 403 || e.status == 410
                    if (dead && !reResolved) {
                        // 403/410 on a signed URL means only one thing: get a new one.
                        reResolved = true
                        when (val refetch = refetch(task)) {
                            is Refetch.Err -> {
                                DownloadCenter.fail(task, refetch.code.wire, refetch.message)
                                notifyFinished(task.id)
                                break
                            }
                            is Refetch.Ok -> current = refetch.asset
                        }
                    } else {
                        val code = when (e.status) {
                            403, 410 -> ErrorCode.PRIVATE
                            404 -> ErrorCode.NOT_FOUND
                            429 -> ErrorCode.RATE_LIMITED
                            else -> ErrorCode.EXTRACTION_FAILED
                        }
                        DownloadCenter.fail(task, code.wire, "gateway answered HTTP ${e.status}")
                        notifyFinished(task.id)
                        break
                    }
                } catch (e: DownloadEngine.VerifyException) {
                    // The page parsed fine and the transfer completed; what failed
                    // is the artifact check. Reporting this under the generic
                    // "站点页面结构变化，解析失败" headline pointed the user at a
                    // parser bug that did not exist, so the stage is recorded and
                    // the UI picks an accurate headline from it. The wire code
                    // stays EXTRACTION_FAILED to keep the contract enum untouched.
                    DownloadCenter.fail(
                        task,
                        ErrorCode.EXTRACTION_FAILED.wire,
                        e.message ?: "verification failed",
                        stage = FailureStage.VERIFY,
                    )
                    notifyFinished(task.id)
                    break
                } catch (e: IOException) {
                    // Weak network: the .part file survives, so a retry resumes.
                    DownloadCenter.fail(
                        task,
                        ErrorCode.NETWORK_UNREACHABLE.wire,
                        e.message ?: "network error",
                    )
                    notifyFinished(task.id)
                    break
                }
            }
        } finally {
            DownloadCenter.release(task)
        }
    }

    private sealed interface Refetch {
        class Ok(val asset: Asset) : Refetch
        class Err(val code: ErrorCode, val message: String) : Refetch
    }

    /** Re-resolve the page link and pick the rendition that matches this task. */
    private suspend fun refetch(task: DownloadTask): Refetch {
        val outcome = try {
            App.resolver.resolveLive(task.pageUrl)
        } catch (e: Exception) {
            return Refetch.Err(ErrorCode.NETWORK_UNREACHABLE, e.message ?: "re-resolve failed")
        }
        return when (outcome) {
            is ResolveOutcome.Err -> Refetch.Err(outcome.error.code, outcome.error.message)
            is ResolveOutcome.Ok -> {
                val result = outcome.result
                // Prefer the same rendition identity (label), then the same
                // quality class; falling back to the best asset would silently
                // download a different file than the user picked.
                val asset = result.assets.firstOrNull { it.label == task.assetLabel }
                    ?: result.assets.firstOrNull { it.quality == task.quality && it.ext == task.ext }
                    ?: result.assetsByQualityDesc.first()
                Refetch.Ok(asset)
            }
        }
    }

    // ---- notifications -----------------------------------------------------

    private fun progressNotification(): Notification {
        val active = DownloadCenter.active.value
        val tasks = DownloadCenter.tasks.value
        val queued = tasks.count { it.status == com.shortvideo.downloader.data.TaskStatus.QUEUED }
        val title = active?.label ?: getString(R.string.notif_preparing)
        val builder = NotificationCompat.Builder(this, App.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (active != null) {
            val done = active.progressBytes
            val total = active.totalBytes
            val phase = when (active.phase) {
                DownloadCenter.Phase.TRANSFER -> ""
                DownloadCenter.Phase.VERIFY -> getString(R.string.phase_verify)
                DownloadCenter.Phase.LAND -> getString(R.string.phase_land)
            }
            builder.setContentText(
                ProgressText.render(
                    progressBytes = done,
                    totalBytes = total,
                    bytesPerSecond = active.bytesPerSecond,
                    percent = active.percent,
                    phase = phase,
                    queued = queued,
                ),
            )
            val determinate = ProgressText.hasDeterminateBar(total, active.percent)
            builder.setProgress(
                if (determinate) 100 else 0,
                if (determinate) ProgressText.barPercent(done, total, active.percent) else 0,
                !determinate,
            )
            if (active.phase == DownloadCenter.Phase.TRANSFER) {
                builder.addAction(
                    0,
                    getString(R.string.action_cancel),
                    cancelIntent(active.taskId),
                )
            }
        } else {
            builder.setContentText(getString(R.string.notif_waiting))
        }
        return builder.build()
    }

    private fun updateNotification(task: DownloadTask) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(NOTIFICATION_ID, progressNotification())
        } catch (e: Exception) {
            // Notification updates are best-effort: the in-app progress is the
            // source of truth, so a failure here must never abort a download.
        }
    }

    private fun notifyFinished(taskId: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // Read the task back from the centre: the local copy is immutable and
        // still holds the pre-download status.
        val task = DownloadCenter.taskById(taskId) ?: return
        val ok = task.status == com.shortvideo.downloader.data.TaskStatus.COMPLETED
        val text = if (ok) {
            getString(R.string.notif_done_text, task.filename, Format.humanBytes(task.bytes))
        } else {
            task.errorMessage ?: getString(R.string.notif_failed_text)
        }
        val notification = NotificationCompat.Builder(this, App.CHANNEL_EVENTS)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(getString(if (ok) R.string.notif_done_title else R.string.notif_failed_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(task.id.hashCode(), notification)
        } catch (_: Exception) {
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelIntent(taskId: String): PendingIntent = PendingIntent.getService(
        this,
        taskId.hashCode(),
        Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_TASK_ID, taskId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.shortvideo.downloader.START"
        const val ACTION_CANCEL = "com.shortvideo.downloader.CANCEL"
        const val ACTION_RETRY = "com.shortvideo.downloader.RETRY"
        const val EXTRA_TASK_ID = "task_id"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context, taskId: String? = null) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }


    }
}
