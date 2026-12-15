package com.shortvideo.downloader.util

import android.content.Context
import com.shortvideo.downloader.R
import com.shortvideo.downloader.core.Asset
import com.shortvideo.downloader.core.ErrorCode
import com.shortvideo.downloader.download.FailureStage

/** Presentation helpers: one place that decides how a byte count or a code reads. */
object Format {

    fun humanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /**
     * How much evidence stands behind this asset's quality. The wording is
     * deliberately explicit: "已实测" only appears when a container probe
     * produced the number, "由 URL 推导" when it came from the path geometry,
     * and unknown stays unknown rather than being filled in from the label.
     */
    fun qualityEvidence(ctx: Context, asset: Asset): String {
        val w = asset.measuredWidth
        val h = asset.measuredHeight
        return when {
            asset.quality == null && !asset.isVideo && asset.ext == "mp3" -> ctx.getString(R.string.quality_audio)
            asset.quality == null && !asset.isVideo && asset.ext != "mp3" -> ctx.getString(R.string.quality_image)
            asset.quality == null -> ctx.getString(R.string.quality_unknown)
            asset.qualitySource == "measured" && w != null && h != null ->
                ctx.getString(R.string.quality_measured, w, h)
            else -> ctx.getString(R.string.quality_derived, asset.quality ?: 0)
        }
    }

    fun size(ctx: Context, asset: Asset): String =
        asset.bytes?.let { humanBytes(it) } ?: ctx.getString(R.string.asset_size_unknown)

    /**
     * Error code -> Chinese. Codes stay machine-readable in the JSON and in
     * logs; only the UI translates. A blank/unknown code must still render
     * something actionable, never an empty string.
     *
     * [stage] is consulted first for codes that several stages share. Today that is
     * only `EXTRACTION_FAILED`: a failed artifact verification and a changed page
     * structure both have to report it, but "站点页面结构变化，解析失败" is simply
     * false when the page parsed and the *download* was incomplete. The code stays
     * contract-legal either way.
     */
    fun errorText(ctx: Context, code: String?, stage: String? = null): String {
        if (code == ErrorCode.EXTRACTION_FAILED.wire && stage == FailureStage.VERIFY) {
            return ctx.getString(R.string.err_VERIFY_FAILED)
        }
        return when (code) {
            ErrorCode.INVALID_URL.wire -> ctx.getString(R.string.err_INVALID_URL)
            ErrorCode.NOT_FOUND.wire -> ctx.getString(R.string.err_NOT_FOUND)
            ErrorCode.PRIVATE.wire -> ctx.getString(R.string.err_PRIVATE)
            ErrorCode.NETWORK_UNREACHABLE.wire -> ctx.getString(R.string.err_NETWORK_UNREACHABLE)
            ErrorCode.RATE_LIMITED.wire -> ctx.getString(R.string.err_RATE_LIMITED)
            ErrorCode.EXTRACTION_FAILED.wire -> ctx.getString(R.string.err_EXTRACTION_FAILED)
            ErrorCode.URL_EXPIRED.wire -> ctx.getString(R.string.err_URL_EXPIRED)
            else -> ctx.getString(R.string.err_UNKNOWN)
        }
    }
}
