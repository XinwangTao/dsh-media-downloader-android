package com.shortvideo.downloader.download

import android.content.Context
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.ResolveResult
import com.shortvideo.downloader.core.Text
import com.shortvideo.downloader.data.DownloadTask
import com.shortvideo.downloader.data.TaskStatus
import com.shortvideo.downloader.data.TaskStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide download state: the single source of truth the UI observes and
 * the foreground service mutates.
 *
 * Why a singleton rather than ViewModel-owned state: the task must survive an
 * Activity recreation (rotation), an Activity leaving the foreground, and the
 * ViewModel being cleared. A `StateFlow` in a process-level object plus a
 * foreground service is the smallest thing that satisfies all three, and it
 * keeps "who owns the download" unambiguous.
 *
 * Signed URLs are intentionally absent: [pendingAssets] holds them in memory
 * only, for this process, and only until the transfer starts. Anything that
 * outlives the process must go through a re-resolve (CONTRACT.md §4.3).
 */
object DownloadCenter {

    data class Active(
        val taskId: String,
        val label: String,
        val progressBytes: Long,
        val totalBytes: Long?,
        val bytesPerSecond: Long,
        val phase: Phase,
        /**
         * Fraction known without byte counts (yt-dlp), else null.
         *
         * Kept separate from [progressBytes]/[totalBytes] so a renderer can never
         * mistake an unknown size for a real one — the two states are different
         * types of knowledge, and conflating them is what produced the fake
         * "4.4 KB/9.8 KB" readout.
         */
        val percent: Int? = null,
    )

    enum class Phase { TRANSFER, VERIFY, LAND }

    private lateinit var store: TaskStore
    private lateinit var appContext: Context

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks

    private val _active = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = _active

    /** Concurrent transfers. 1 by default: the providers are third-party sites. */
    private val _concurrency = MutableStateFlow(1)
    val concurrency: StateFlow<Int> = _concurrency

    private val pendingAssets = ConcurrentHashMap<String, Asset>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val queue = ArrayDeque<String>()
    private val queueLock = Any()

    fun attach(context: Context) {
        if (::store.isInitialized) return
        appContext = context.applicationContext
        store = TaskStore(appContext)
        // Anything still "running" or "queued" died with the previous process.
        // Report it honestly instead of pretending it is still making progress.
        var recoveredAny = false
        val recovered = store.load().map {
            if (it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED) {
                recoveredAny = true
                it.copy(
                    status = TaskStatus.FAILED,
                    errorCode = "NETWORK_UNREACHABLE",
                    errorMessage = "process was killed while this download was pending; retry to resume",
                    updatedAt = Text.nowIso(),
                )
            } else {
                it
            }
        }
        _tasks.value = recovered.sortedByDescending { it.createdAt }
        if (recoveredAny) store.save(_tasks.value)
    }

    fun setConcurrency(n: Int) {
        _concurrency.value = n.coerceIn(1, 3)
    }

    /** Enqueue a freshly resolved asset. Returns the task id. */
    fun enqueue(pageUrl: String, result: ResolveResult, asset: Asset): String {
        val id = UUID.randomUUID().toString()
        val now = Text.nowIso()
        val task = DownloadTask(
            id = id,
            pageUrl = pageUrl,
            title = result.title,
            platform = result.platform.wire,
            provider = result.provider,
            contentId = result.id,
            assetLabel = asset.label,
            quality = asset.quality,
            qualitySource = asset.qualitySource,
            ext = asset.ext,
            filename = asset.suggestedFilename,
            status = TaskStatus.QUEUED,
            progressBytes = 0,
            totalBytes = asset.bytes,
            bytes = 0,
            sha256 = null,
            width = asset.measuredWidth,
            height = asset.measuredHeight,
            durationS = asset.measuredDurationS,
            errorCode = null,
            errorMessage = null,
            landing = null,
            createdAt = now,
            updatedAt = now,
            attempt = 1,
        )
        pendingAssets[id] = asset
        synchronized(queueLock) { queue.addLast(id) }
        _tasks.value = (listOf(task) + _tasks.value).sortedByDescending { it.createdAt }
        store.save(_tasks.value)
        return id
    }

    fun cancel(id: String) {
        cancelFlags[id]?.set(true)
        update(id) {
            it.copy(
                status = TaskStatus.CANCELED,
                errorCode = null,
                errorMessage = null,
                updatedAt = Text.nowIso(),
            )
        }
    }

    /** Retry means: queue again. The URL is gone by design, so the worker re-resolves. */
    fun retry(id: String) {
        val task = taskById(id) ?: return
        pendingAssets.remove(id)
        cancelFlags.remove(id)
        update(id) {
            it.copy(
                status = TaskStatus.QUEUED,
                progressBytes = 0,
                errorCode = null,
                errorMessage = null,
                attempt = it.attempt + 1,
                updatedAt = Text.nowIso(),
            )
        }
        synchronized(queueLock) {
            if (!queue.contains(id)) queue.addLast(id)
        }
    }

    fun remove(id: String) {
        pendingAssets.remove(id)
        cancelFlags.remove(id)
        _tasks.value = _tasks.value.filterNot { it.id == id }
        store.save(_tasks.value)
    }

    fun clearFinished() {
        _tasks.value = _tasks.value.filterNot { it.isFinished }
        store.save(_tasks.value)
    }

    // ---- worker-side API ---------------------------------------------------

    fun hasQueued(): Boolean = synchronized(queueLock) { queue.isNotEmpty() }

    fun takeNext(): DownloadTask? {
        val id = synchronized(queueLock) { queue.removeFirstOrNull() } ?: return null
        val task = taskById(id) ?: return takeNext()
        if (task.status != TaskStatus.QUEUED) return takeNext()
        inFlight.add(id)
        cancelFlags[id] = AtomicBoolean(false)
        return task
    }

    fun isCanceled(id: String): Boolean = cancelFlags[id]?.get() ?: false

    fun tookAsset(id: String): Asset? = pendingAssets.remove(id)


    fun markRunning(task: DownloadTask) {
        update(task.id) {
            it.copy(status = TaskStatus.RUNNING, progressBytes = 0, updatedAt = Text.nowIso())
        }
        _active.value = Active(task.id, task.assetLabel, 0, task.totalBytes, 0, Phase.TRANSFER)
    }

    fun progress(task: DownloadTask, p: DownloadEngine.Progress, phase: Phase) {
        // A percent-only tick carries no byte information. Inheriting the
        // manifest's declared size here would pair "0 B done" with "50 MB total"
        // and render a frozen 0% bar that never advances — a second flavour of the
        // same lie. Keep the size unknown instead.
        val total = if (p.percent != null) null else (p.total ?: task.totalBytes)
        if (p.percent == null) {
            update(task.id, save = false) {
                it.copy(progressBytes = p.bytes, totalBytes = p.total ?: it.totalBytes)
            }
        }
        _active.value = Active(
            task.id,
            task.assetLabel,
            p.bytes,
            total,
            p.bytesPerSecond,
            phase,
            percent = p.percent,
        )
    }

    fun setPhase(task: DownloadTask, phase: Phase) {
        val cur = _active.value ?: return
        if (cur.taskId == task.id) _active.value = cur.copy(phase = phase)
    }

    fun complete(task: DownloadTask, done: DownloadEngine.Completed) {
        update(task.id) {
            it.copy(
                status = TaskStatus.COMPLETED,
                progressBytes = done.bytes,
                totalBytes = done.bytes,
                bytes = done.bytes,
                sha256 = done.sha256,
                width = done.width ?: it.width,
                height = done.height ?: it.height,
                durationS = done.durationS ?: it.durationS,
                landing = done.landing,
                filename = done.displayName,
                errorCode = null,
                errorMessage = null,
                updatedAt = Text.nowIso(),
            )
        }
        finishActive(task.id)
    }

    /**
     * Records a failure.
     *
     * [stage] is optional and only affects which headline the UI shows. It exists
     * because several distinct problems must share one contract wire code: a
     * container that failed verification and a page that changed both report
     * `EXTRACTION_FAILED`, yet telling the user "站点页面结构变化" when the page
     * parsed fine sends them hunting the wrong bug.
     */
    fun fail(task: DownloadTask, code: String, message: String, stage: String? = null) {
        update(task.id) {
            it.copy(
                status = TaskStatus.FAILED,
                errorCode = code,
                errorMessage = message,
                failureStage = stage,
                updatedAt = Text.nowIso(),
            )
        }
        finishActive(task.id)
    }

    fun canceled(task: DownloadTask) {
        update(task.id) {
            it.copy(status = TaskStatus.CANCELED, updatedAt = Text.nowIso())
        }
        finishActive(task.id)
    }

    fun release(task: DownloadTask) {
        inFlight.remove(task.id)
        cancelFlags.remove(task.id)
    }

    fun activeCount(): Int = inFlight.size

    private fun finishActive(id: String) {
        if (_active.value?.taskId == id) _active.value = null
        inFlight.remove(id)
        cancelFlags.remove(id)
    }

    fun taskById(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    private fun update(id: String, save: Boolean = true, transform: (DownloadTask) -> DownloadTask) {
        val next = _tasks.value.map { if (it.id == id) transform(it) else it }
        _tasks.value = next
        if (save) store.save(next)
    }

    internal fun persist() {
        store.save(_tasks.value)
    }
}
