package com.shortvideo.downloader.download

import com.shortvideo.downloader.util.Format

/**
 * Renders progress text for the notification and the list row.
 *
 * Extracted from the notification builder so the rule "never print a number we do
 * not know" is a pure function with tests, rather than a string template buried in
 * service code.
 *
 * The bug this replaces: the yt-dlp path reported a hard-coded `total = 10_000`
 * with `done = pct * 100`, so a 50 MB file displayed `45%  4.4 KB/9.8 KB`. The
 * percentage was correct — only the sizes were invented, which is worse than a
 * wrong percentage because the bar appears to advance normally.
 */
object ProgressText {

    /**
     * One progress line.
     *
     * Precedence is deliberate:
     *  1. real byte counts win when a total is known;
     *  2. otherwise a reported fraction is shown alone;
     *  3. otherwise no number at all — just the phase.
     *
     * There is intentionally no `else Format.humanBytes(done)` branch: printing a
     * bare byte count with no denominator invites the reader to treat it as a
     * complete picture, and for a percent-only transport `done` is not a byte count
     * in the first place.
     */
    fun render(
        progressBytes: Long,
        totalBytes: Long?,
        bytesPerSecond: Long,
        percent: Int?,
        phase: String = "",
        queued: Int = 0,
    ): String = buildString {
        when {
            totalBytes != null && totalBytes > 0 -> {
                val pct = ((progressBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                append("$pct%  ${Format.humanBytes(progressBytes)}/${Format.humanBytes(totalBytes)}")
            }
            percent != null -> append("${percent.coerceIn(0, 100)}%")
            // Nothing numeric is known; the phase line below still says what is
            // happening, which is honest and useful.
            else -> Unit
        }
        // A speed is only meaningful alongside a real byte stream.
        if (bytesPerSecond > 0 && totalBytes != null) append("  ${Format.humanBytes(bytesPerSecond)}/s")
        if (phase.isNotEmpty()) {
            if (isNotEmpty()) append("  ")
            append(phase)
        }
        if (queued > 0) {
            if (isNotEmpty()) append("  ")
            append("(+$queued)")
        }
    }

    /** Whether a determinate bar can be drawn at all. */
    fun hasDeterminateBar(totalBytes: Long?, percent: Int?): Boolean =
        (totalBytes != null && totalBytes > 0) || percent != null

    /** 0..100 for a determinate bar; ignored when [hasDeterminateBar] is false. */
    fun barPercent(progressBytes: Long, totalBytes: Long?, percent: Int?): Int = when {
        totalBytes != null && totalBytes > 0 ->
            ((progressBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
        percent != null -> percent.coerceIn(0, 100)
        else -> 0
    }
}
