package com.shortvideo.downloader.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.shortvideo.downloader.R
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.Selection
import com.shortvideo.downloader.data.DownloadTask
import com.shortvideo.downloader.data.TaskStatus
import com.shortvideo.downloader.databinding.ItemAssetBinding
import com.shortvideo.downloader.databinding.ItemHistoryBinding
import com.shortvideo.downloader.download.DownloadCenter
import com.shortvideo.downloader.download.ProgressText
import com.shortvideo.downloader.util.Format

/**
 * Rendition list. Order comes from the caller (`assetsByQualityDesc`), which
 * sorts by measured quality only — neither the label text nor `is_hd_hint` is
 * allowed to influence it (CONTRACT.md §4.1: the HD label is the smaller file
 * in the sample data).
 */
class AssetAdapter(
    private val context: Context,
    private val onSelect: (Asset) -> Unit,
) : RecyclerView.Adapter<AssetAdapter.VH>() {

    private var items: List<Asset> = emptyList()
    private var selected: Set<String> = emptySet()

    fun submit(list: List<Asset>, selectedLabels: Set<String>) {
        items = list
        selected = selectedLabels
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAssetBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val a = items[position]
        val b = holder.binding
        val isSelected = a.label in selected

        b.assetLabel.text = a.label
        b.assetMeta.text = "${Format.qualityEvidence(context, a)} · ${Format.size(context, a)}"
        b.assetBadges.text = buildString {
            // Only says "资源 2/3" when the post really holds several things, so a
            // normal single-video result keeps its old one-line wording.
            Selection.resourceLabel(a, items)?.let { append(it).append(" · ") }
            append(a.ext)
            append(" · ")
            append(if (a.via == "gateway") "签名网关" else "CDN 直链")
            a.ttlS?.let { append(" · 有效期 ${it}s") }
        }
        b.assetRadio.isChecked = isSelected
        b.assetCard.strokeColor = if (isSelected) {
            MaterialColors.getColor(b.assetCard, androidx.appcompat.R.attr.colorPrimary)
        } else {
            MaterialColors.getColor(b.assetCard, androidx.appcompat.R.attr.colorControlNormal)
        }
        b.assetCard.contentDescription = buildString {
            Selection.resourceLabel(a, items)?.let { append(it).append("，") }
            append("档位 ")
            append(a.label)
            append("，")
            append(Format.qualityEvidence(context, a))
            append("，")
            append(Format.size(context, a))
            if (isSelected) append("，已选中")
        }
        b.assetCard.setOnClickListener { onSelect(a) }
    }

    class VH(val binding: ItemAssetBinding) : RecyclerView.ViewHolder(binding.root)
}

/**
 * Download history: one row per attempt, with the state that matters (status,
 * progress, measured result, landing location) and the two actions a user
 * actually needs (cancel while running, retry after a failure).
 */
class HistoryAdapter(
    private val context: Context,
    private val onCancel: (String) -> Unit,
    private val onRetry: (String) -> Unit,
    private val onRemove: (String) -> Unit,
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    private var items: List<DownloadTask> = emptyList()
    private var active: DownloadCenter.Active? = null

    fun submit(list: List<DownloadTask>, activeDownload: DownloadCenter.Active?) {
        items = list
        active = activeDownload
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = items[position]
        val b = holder.binding
        val isActive = active?.taskId == t.id

        b.taskName.text = t.filename.ifBlank { t.assetLabel }
        b.taskMeta.text = buildString {
            t.width?.let { w -> t.height?.let { h -> append("实测 ${w}x$h · ") } }
            if (t.bytes > 0) append(Format.humanBytes(t.bytes)) else if (t.quality != null) append("${t.quality}p")
            if (t.ext.isNotBlank()) append(" · ${t.ext}")
        }
        b.taskStatus.text = buildString {
            append(
                when (t.status) {
                    TaskStatus.QUEUED -> context.getString(R.string.status_queued)
                    TaskStatus.RUNNING -> context.getString(R.string.status_running)
                    TaskStatus.COMPLETED -> context.getString(R.string.status_completed)
                    TaskStatus.FAILED -> context.getString(R.string.status_failed)
                    TaskStatus.CANCELED -> context.getString(R.string.status_canceled)
                },
            )
            if (t.status == TaskStatus.FAILED) {
                append(" · ")
                append(Format.errorText(context, t.errorCode, t.failureStage))
                t.errorMessage?.takeIf { it.isNotBlank() }?.let { append("（${it.take(80)}）") }
            }
            if (t.status == TaskStatus.COMPLETED && t.landing != null) {
                append(" · ")
                append(context.getString(R.string.task_landing, t.landing))
            }
            if (t.attempt > 1) append(" · 第 ${t.attempt} 次尝试")
        }

        val showProgress = isActive || t.status == TaskStatus.RUNNING || t.status == TaskStatus.QUEUED
        b.taskProgress.visibility = if (showProgress) View.VISIBLE else View.GONE
        if (showProgress) {
            val own = active?.takeIf { it.taskId == t.id }
            val done = own?.progressBytes ?: t.progressBytes
            val total = own?.totalBytes ?: t.totalBytes
            val percent = own?.percent
            // No numbers are printed here, but the bar still has to be honest:
            // a known fraction (yt-dlp) makes it determinate, while an unknown size
            // keeps it indeterminate rather than inventing a denominator.
            if (ProgressText.hasDeterminateBar(total, percent)) {
                b.taskProgress.isIndeterminate = false
                b.taskProgress.setProgressCompat(ProgressText.barPercent(done, total, percent), true)
            } else {
                b.taskProgress.isIndeterminate = true
            }
        }

        b.buttonTaskCancel.visibility = if (t.status == TaskStatus.RUNNING || t.status == TaskStatus.QUEUED) View.VISIBLE else View.GONE
        b.buttonTaskRetry.visibility = if (t.status == TaskStatus.FAILED || t.status == TaskStatus.CANCELED) View.VISIBLE else View.GONE
        b.buttonTaskRemove.visibility = if (t.status != TaskStatus.RUNNING) View.VISIBLE else View.GONE

        b.buttonTaskCancel.setOnClickListener { onCancel(t.id) }
        b.buttonTaskRetry.setOnClickListener { onRetry(t.id) }
        b.buttonTaskRemove.setOnClickListener { onRemove(t.id) }

        holder.itemView.contentDescription = buildString {
            append(t.filename)
            append("，")
            append(b.taskStatus.text)
            if (t.bytes > 0) {
                append("，")
                append(Format.humanBytes(t.bytes))
            }
        }
    }

    class VH(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root)
}
