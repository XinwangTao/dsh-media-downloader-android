package com.shortvideo.downloader.data

import android.content.Context
import com.shortvideo.downloader.core.J
import com.shortvideo.downloader.core.JsonParser
import com.shortvideo.downloader.core.JsonRenderer
import com.shortvideo.downloader.core.bool
import com.shortvideo.downloader.core.dbl
import com.shortvideo.downloader.core.int
import com.shortvideo.downloader.core.jarr
import com.shortvideo.downloader.core.jobj
import com.shortvideo.downloader.core.jOrNull
import com.shortvideo.downloader.core.long
import com.shortvideo.downloader.core.obj
import com.shortvideo.downloader.core.str
import com.shortvideo.downloader.core.arr

enum class TaskStatus(val wire: String) {
    QUEUED("queued"),
    RUNNING("running"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELED("canceled");

    companion object {
        fun fromWire(s: String?): TaskStatus = entries.firstOrNull { it.wire == s } ?: FAILED
    }
}

/**
 * One download attempt, as persisted.
 *
 * Deliberately NO signed URL anywhere: `url` / `gateway_url` expire within the
 * hour (CONTRACT.md §4.3), so persisting them would create rows that silently
 * rot. What is persisted instead is what stays true: the public page link (the
 * only thing retry needs), the content identity (sha256), the probe evidence
 * and the landing location. Retry therefore *must* re-resolve — which is the
 * contract's own rule, encoded in the data model rather than in a comment.
 */
data class DownloadTask(
    val id: String,
    val pageUrl: String,
    val title: String?,
    val platform: String,
    /**
     * Which provider produced the chosen asset (`yt-dlp`, `xdown.api/ajaxSearch`, …).
     *
     * The download path branches on this: a yt-dlp rendition needs the merge
     * pipeline (DASH audio+video), while a signed gateway URL needs a plain HTTP
     * GET. Defaulted so task files written before this field existed still load.
     */
    val provider: String = "",
    val contentId: String?,
    val assetLabel: String,
    val quality: Int?,
    val qualitySource: String,
    val ext: String,
    val filename: String,
    val status: TaskStatus,
    val progressBytes: Long,
    val totalBytes: Long?,
    val bytes: Long,
    val sha256: String?,
    val width: Int?,
    val height: Int?,
    val durationS: Double?,
    val errorCode: String?,
    val errorMessage: String?,
    /**
     * Which stage failed, when the wire code alone is not enough to say.
     *
     * A container verification failure and a page-structure failure both have to
     * report `EXTRACTION_FAILED` (the contract has seven codes and no "artifact
     * verification" one), but telling the user "站点页面结构变化" for a *download*
     * that was parsed fine points them at the wrong problem. The stage lets the UI
     * pick an honest headline while the code stays contract-legal.
     *
     * Null means "no stage recorded" — older task files and failures where the
     * code already says everything.
     */
    val failureStage: String? = null,
    val landing: String?,
    val createdAt: String,
    val updatedAt: String,
    val attempt: Int,
) {
    val isFinished: Boolean get() = status == TaskStatus.COMPLETED || status == TaskStatus.FAILED || status == TaskStatus.CANCELED

    fun toJson(): J.Obj = jobj(
        "id" to J.Str(id),
        "page_url" to J.Str(pageUrl),
        "title" to title.jOrNull(),
        "platform" to J.Str(platform),
        "provider" to J.Str(provider),
        "content_id" to contentId.jOrNull(),
        "asset_label" to J.Str(assetLabel),
        "quality" to quality.jOrNull(),
        "quality_source" to J.Str(qualitySource),
        "ext" to J.Str(ext),
        "filename" to J.Str(filename),
        "status" to J.Str(status.wire),
        "progress_bytes" to J.Num(progressBytes.toDouble()),
        "total_bytes" to totalBytes.jOrNull(),
        "bytes" to J.Num(bytes.toDouble()),
        "sha256" to sha256.jOrNull(),
        "width" to width.jOrNull(),
        "height" to height.jOrNull(),
        "duration_s" to durationS.jOrNull(),
        "error_code" to errorCode.jOrNull(),
        "error_message" to errorMessage.jOrNull(),
        "failure_stage" to failureStage.jOrNull(),
        "landing" to landing.jOrNull(),
        "created_at" to J.Str(createdAt),
        "updated_at" to J.Str(updatedAt),
        "attempt" to J.Num(attempt.toDouble()),
    )

    companion object {
        fun fromJson(o: J.Obj): DownloadTask? {
            val id = o.str("id") ?: return null
            return DownloadTask(
                id = id,
                pageUrl = o.str("page_url") ?: "",
                title = o.str("title"),
                platform = o.str("platform") ?: "unknown",
                provider = o.str("provider") ?: "",
                contentId = o.str("content_id"),
                assetLabel = o.str("asset_label") ?: "",
                quality = o.int("quality"),
                qualitySource = o.str("quality_source") ?: "unknown",
                ext = o.str("ext") ?: "mp4",
                filename = o.str("filename") ?: "",
                status = TaskStatus.fromWire(o.str("status")),
                progressBytes = o.long("progress_bytes") ?: 0L,
                totalBytes = o.long("total_bytes"),
                bytes = o.long("bytes") ?: 0L,
                sha256 = o.str("sha256"),
                width = o.int("width"),
                height = o.int("height"),
                durationS = o.dbl("duration_s"),
                errorCode = o.str("error_code"),
                errorMessage = o.str("error_message"),
                failureStage = o.str("failure_stage"),
                landing = o.str("landing"),
                createdAt = o.str("created_at") ?: "",
                updatedAt = o.str("updated_at") ?: "",
                attempt = o.int("attempt") ?: 1,
            )
        }
    }
}

/**
 * Task persistence: a JSON array in SharedPreferences.
 *
 * Room/DataStore would both work, but this data is a handful of rows written at
 * low frequency, and `commit()` gives the guarantee that actually matters here
 * ("kill the process, restart, history is still there") without another
 * dependency on a 0.04 MB/s Maven link. The shape is documented and versioned
 * so a later migration to Room is a straight SQL mapping.
 */
class TaskStore(context: Context) {

    private val prefs = context.getSharedPreferences("tasks.v1", Context.MODE_PRIVATE)

    fun load(): List<DownloadTask> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val doc = JsonParser.parse(raw)
            (doc.arr()?.items ?: emptyList()).mapNotNull { (it.obj()?.let(DownloadTask::fromJson)) }
        } catch (e: Exception) {
            // A corrupt store must not brick the app; start clean and keep the
            // bad payload around for diagnosis rather than silently dropping it.
            prefs.edit().putString(KEY_CORRUPT, raw.take(8_000)).apply()
            emptyList()
        }
    }

    fun save(tasks: List<DownloadTask>) {
        val doc = jarr(tasks.map { it.toJson() })
        // commit(), not apply(): a hard kill right after a task finishes is the
        // exact scenario this persistence exists for.
        prefs.edit().putString(KEY, JsonRenderer.render(doc, pretty = false)).commit()
    }

    private companion object {
        const val KEY = "tasks"
        const val KEY_CORRUPT = "tasks_corrupt"
    }
}
