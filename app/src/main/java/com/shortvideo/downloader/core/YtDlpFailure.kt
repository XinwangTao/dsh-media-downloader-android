package com.shortvideo.downloader.core

/**
 * yt-dlp failure classification (P2 provider).
 *
 * Pure functions only: the process outcome goes in, the contract meaning comes
 * out. No process, no network, no clock — that is what lets the six branches be
 * asserted offline instead of hoping the real binary fails the right way.
 *
 * The mapping is not a matter of taste; it is copied from the plugin's
 * `providers/p2.mjs` `classifyYtDlpFailure`, which was measured against 57
 * plugin tests. Any divergence here is a two-implementation bug, so the reasons
 * are written down rather than inferred:
 *
 *  - **missing / init failure -> skipped (code = null).** "yt-dlp is not
 *    available" is not a property of the link. Reporting `INVALID_URL` would be
 *    a lie to the user and would also be TERMINAL, stopping the chain before the
 *    other providers get a chance. `skipped` carries no code at all, so it
 *    structurally cannot be mistaken for a terminal verdict.
 *  - **timeout -> NETWORK_UNREACHABLE, retryable.** The link may be fine; the
 *    network is not. Retrying re-runs the whole transaction.
 *  - **"Unsupported URL" -> skipped (code = null).** yt-dlp simply does not
 *    implement this site; that is a provider capability gap, not a bad link.
 *  - **private / gone -> PRIVATE / NOT_FOUND.** These ARE properties of the link
 *    and are terminal: no other provider will do better.
 *  - **anything else -> EXTRACTION_FAILED.** Explicitly not `INVALID_URL`: the
 *    URL passed pre-flight, so calling it invalid would be false.
 *
 * Ordering matters: the private/gone tests run before the generic non-zero
 * branch, and the timeout test runs before everything (a timeout has no useful
 * stderr).
 */
object YtDlpFailure {

    /** What the process did, independent of how it was started. */
    sealed interface Outcome {
        /** yt-dlp could not even be started (missing binary, init failure). */
        data class Unavailable(val reason: String) : Outcome

        /** Process ran and exited; `stderr` is the tail of what it wrote. */
        data class Exited(val exitCode: Int, val stderr: String) : Outcome

        /** Killed for exceeding the deadline. */
        data class TimedOut(val timeoutMs: Long) : Outcome
    }

    /** Contract meaning of a failure, before it is wrapped in an attempt record. */
    data class Classification(
        val code: ErrorCode?,
        val message: String,
        val hint: String,
        /** True when the provider is simply not applicable (no error code). */
        val skipped: Boolean = false,
    ) {
        init {
            // A skipped outcome must never carry a code: the chain only stops for
            // terminal codes, and "not applicable" is not one.
            require(!skipped || code == null) { "skipped classification must not carry a code" }
        }
    }

    private val UNSUPPORTED = Regex("""unsupported\s+url""", RegexOption.IGNORE_CASE)
    private val PRIVATE = Regex("""\b(private|login required|sign in to confirm|members-only|subscribers only)\b""", RegexOption.IGNORE_CASE)
    private val GONE = Regex("""\b(video unavailable|has been removed|no longer available|does not exist|account has been terminated|404)\b""", RegexOption.IGNORE_CASE)
    private val TIMEOUT_HINT = Regex("""\b(timed? ?out|timeout|ETIMEDOUT)\b""", RegexOption.IGNORE_CASE)

    /**
     * Messages produced when an extractor no longer matches the live site.
     *
     * Every alternative is verified against the script actually shipped in this app
     * (`app/src/main/res/raw/ytdlp`, a Python zipapp whose `yt_dlp/version.py` reads
     * `__version__ = '2022.09.01'`), not against remembered yt-dlp text:
     *
     * | alternative | where it comes from |
     * |---|---|
     * | `unable to extract` | `extractor/common.py:1222` `raise RegexNotFoundError('Unable to extract %s' % _name)`; the device message "Unable to extract uploader id" is that template with `_name='uploader id'` from `extractor/youtube.py:3705` |
     * | `nsig extraction failed` | `extractor/youtube.py:3333` and `:2680` — the signature solver gave up (throttled formats / PhantomJS fallback) |
     * | `please report this issue` | `utils.py:1012 bug_reports_message()`, appended **only when `expected=False`** (`utils.py:1068`), i.e. yt-dlp itself thinks the failure is a bug rather than a content problem |
     * | `confirm you are on the latest version` | same `bug_reports_message()` string |
     *
     * That last row is why this judge is worth having at all: yt-dlp distinguishes
     * "the video is gone" (`expected=True`, so no bug-report tail) from "I broke",
     * and the tail is a machine-visible version of that distinction.
     */
    private val STALE_EXTRACTOR = Regex(
        """(unable to extract|nsig extraction failed|please report this issue|confirm you are on the latest version)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Problems that are never a stale-extractor problem, whatever else the message
     * contains.
     *
     * Checked as a **veto before** [STALE_EXTRACTOR], because `please report this
     * issue` is a generic tail that yt-dlp can append to text which also mentions
     * privacy or the network. Negative signals must outrank positive ones: guessing
     * "stale" for a private video would download 2.5 MB for nothing and, worse,
     * teach the user that a real content problem is a version problem.
     *
     * Samples verified the same way: `This video is private` → `extractor/generic.py:2064`,
     * `Private video` → `extractor/pornhub.py:226`, `Video unavailable` →
     * `extractor/bitchute.py:66`. `Sign in to confirm you're not a bot` does **not**
     * exist in 2022.09.01 (it postdates this snapshot) but is included because a
     * post-update script will emit it, and it must never trigger another update.
     */
    private val NOT_STALE = Regex(
        """(sign in to confirm you'?re not a bot|private video|this video is private|video unavailable|
           has been removed|members-only|subscribers only|connection reset|timed out|timeout|etimedout|
           unsupported\s+url|http error 4\d\d|unable to download webpage)"""
            .trimIndent().replace("\n", ""),
        RegexOption.IGNORE_CASE,
    )

    /**
     * True when a failure looks like the *extractor* is older than the site, which
     * is the only signal that may trigger a script update.
     *
     * **This must never change an error code.** The code answers "what is wrong with
     * this link", and a stale extractor does not make a valid link invalid — it is
     * exactly the `EXTRACTION_FAILED` case. Keeping the two separate is the point:
     * a judge that also reclassifies would silently turn "our tool is old" into "your
     * link is bad", which is the inversion this project keeps having to undo.
     */
    fun looksLikeStaleExtractor(stderr: String?): Boolean {
        if (stderr.isNullOrBlank()) return false
        if (NOT_STALE.containsMatchIn(stderr)) return false
        return STALE_EXTRACTOR.containsMatchIn(stderr)
    }

    /** Last few non-empty stderr lines; enough to explain, short enough to log. */
    fun tail(stderr: String, maxLines: Int = 6, maxChars: Int = 600): String =
        stderr.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .takeLast(maxLines)
            .joinToString(" | ")
            .take(maxChars)

    fun classify(outcome: Outcome): Classification = when (outcome) {
        is Outcome.Unavailable -> Classification(
            code = null,
            message = "yt-dlp 不可用：${outcome.reason}",
            hint = "provider_unavailable",
            skipped = true,
        )

        is Outcome.TimedOut -> Classification(
            code = ErrorCode.NETWORK_UNREACHABLE,
            message = "yt-dlp 在 ${outcome.timeoutMs / 1000}s 内没有返回（超时）",
            hint = "ytdlp_timeout",
        )

        is Outcome.Exited -> classifyExit(outcome.exitCode, outcome.stderr)
    }

    private fun classifyExit(exitCode: Int, stderr: String): Classification {
        val tail = tail(stderr)

        // A timeout can also surface as a non-zero exit with the word in stderr.
        if (TIMEOUT_HINT.containsMatchIn(stderr)) {
            return Classification(
                code = ErrorCode.NETWORK_UNREACHABLE,
                message = "yt-dlp 超时（网络不可达）：$tail",
                hint = "ytdlp_timeout",
            )
        }
        if (UNSUPPORTED.containsMatchIn(stderr)) {
            return Classification(
                code = null,
                message = "yt-dlp 不支持该站点：$tail",
                hint = "ytdlp_unsupported_url",
                skipped = true,
            )
        }
        if (PRIVATE.containsMatchIn(stderr)) {
            return Classification(
                code = ErrorCode.PRIVATE,
                message = "内容为私密/需登录：$tail",
                hint = "ytdlp_private",
            )
        }
        if (GONE.containsMatchIn(stderr)) {
            return Classification(
                code = ErrorCode.NOT_FOUND,
                message = "内容已删除或不可用：$tail",
                hint = "ytdlp_gone",
            )
        }
        return Classification(
            code = ErrorCode.EXTRACTION_FAILED,
            message = "yt-dlp 解析失败 (exit=$exitCode)：$tail",
            hint = "ytdlp_failed",
        )
    }

    /**
     * True when a cookie jar path must never appear in output.
     *
     * The jar is a credential. Callers pass a PATH only; this helper exists so a
     * test can assert the path (let alone its contents) never reaches a message,
     * a log line or a ResolveResult.
     */
    fun redact(text: String, cookiePath: String?): String {
        if (cookiePath.isNullOrEmpty()) return text
        return text.replace(cookiePath, "<cookies>")
    }
}
